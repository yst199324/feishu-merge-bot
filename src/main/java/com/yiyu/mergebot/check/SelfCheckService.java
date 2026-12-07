package com.yiyu.mergebot.check;

import com.yiyu.mergebot.check.SelfCheckReport.Group;
import com.yiyu.mergebot.check.SelfCheckReport.Level;
import com.yiyu.mergebot.check.SelfCheckReport.Result;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.config.PollProperties;
import com.yiyu.mergebot.config.YunxiaoProperties;
import com.yiyu.mergebot.feishu.CardFactory;
import com.yiyu.mergebot.feishu.FeishuMessageService;
import com.yiyu.mergebot.feishu.FeishuWsRunner;
import com.yiyu.mergebot.support.WebhookDebugStore;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static com.yiyu.mergebot.check.SelfCheckReport.Result.fail;

/**
 * 一键自检：配置填好、服务起来之后，把所有依赖一次全查一遍。
 *
 * 设计上守三条，都是为了不让自检本身变成新的坑：
 *
 *  1. **只读，不改任何东西**。除了可关闭的"发一张卡片"，全部是查询接口。
 *     自检可以反复跑，跑十次的结果应该一样。
 *
 *  2. **不复用业务缓存**。群成员在业务里缓存 300 秒、姓名缓存 10 分钟，
 *     如果自检读缓存，"缓存里恰好有"会变成假通过。这里全部直连飞书/云效。
 *
 *  3. **测不了的就说测不了，不给假绿**。写权限、公网可达这两项无法无损验证，
 *     一律标"待确认"并写清人工怎么验，而不是硬凑一个通过。
 *
 * 每项都带"怎么修"，写的是界面点击路径，不是错误码。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "mergebot.test-endpoints", havingValue = "true")
public class SelfCheckService {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 四组检查各自独立成类，这里只负责编排和汇总 */
    private final ConfigCheck configCheck;
    private final YunxiaoCheck yunxiaoCheck;
    private final FeishuCheck feishuCheck;
    private final RuntimeCheck runtimeCheck;

    public SelfCheckService(YunxiaoClient yunxiao,
                            YunxiaoProperties yunxiaoProps,
                            FeishuProperties feishuProps,
                            PollProperties pollProps,
                            FeishuMessageService messageService,
                            FeishuWsRunner wsRunner,
                            WebhookDebugStore debugStore,
                            CardFactory cardFactory,
                            @Value("${mergebot.internal-endpoint-enabled:false}") boolean internalEndpointEnabled,
                            @Value("${server.port:8080}") String serverPort,
                            @Value("${server.address:}") String serverAddress) {
        this.configCheck = new ConfigCheck(yunxiaoProps, feishuProps, pollProps, internalEndpointEnabled);
        this.yunxiaoCheck = new YunxiaoCheck(yunxiao, yunxiaoProps, pollProps);
        this.feishuCheck = new FeishuCheck(messageService, wsRunner, feishuProps, cardFactory);
        this.runtimeCheck = new RuntimeCheck(serverPort, serverAddress, debugStore);
    }

    /**
     * 跑一遍全部检查。
     *
     * @param sendCard 是否真发一张卡片到群里。这是唯一有副作用的检查，
     *                 也是唯一能证明「有发消息权限」的方式（那个权限没有只读接口可验）
     */
    public SelfCheckReport run(boolean sendCard) {
        long start = System.currentTimeMillis();
        SelfCheckReport report = new SelfCheckReport();
        report.setTime(LocalDateTime.now().format(FMT));

        // 每组单独兜底：自检的价值在于"把问题指出来"，
        // 如果某一组自己写崩了（空指针之类），不能让整个接口 500 —— 那样
        // 用户连"其它几组是好的"都看不到。崩掉的那组会变成一条 FAIL，
        // 说明这是自检自己的 bug，不是配置问题。
        report.getGroups().add(safeGroup("一、配置文件", configCheck::check));
        report.getGroups().add(safeGroup("二、云效接口", yunxiaoCheck::check));
        report.getGroups().add(safeGroup("三、飞书", () -> feishuCheck.check(sendCard)));
        Group runtime = safeGroup("四、运行环境", runtimeCheck::check);
        // 内部入口开关归"配置"话题，但历史编号固定在第 21 项（最后），
        // 所以放在第四组末尾——挪到中间会让手册里"看第几项"的说法全部错位
        runtime.getItems().add(configCheck.internalEndpointResult());
        report.getGroups().add(runtime);

        renumber(report);
        report.summarize();
        log.info("自检完成，{}，耗时 {} ms", report.getSummary(), System.currentTimeMillis() - start);

        // 有必须修的项时单独打一条 warn：验收的人不一定会打开这个接口，
        // 但部署完一定会看日志。这条能让人在日志里就发现"某个关键配置没填对"
        Result headline = report.firstToFix();
        if (headline != null) {
            log.warn("自检有 {} 项必须修，最先要修的是 #{} {} —— {}",
                    report.getCounts().get("fail"), headline.getNo(), headline.getTitle(),
                    headline.getDetail());
        }
        return report;
    }

    private Group safeGroup(String name, Supplier<List<Result>> supplier) {
        try {
            return new Group(name, supplier.get());
        } catch (Exception e) {
            log.warn("自检分组[{}]执行出错", name, e);
            List<Result> one = new ArrayList<>();
            one.add(fail("这一组检查本身出错了", e.toString(),
                    "这是自检程序的 bug，不是你的配置问题。把服务日志里的这段异常发出来"));
            return new Group(name, one);
        }
    }


    // ================================================================ 渲染

    /** 纯文本版，给人在浏览器里直接看 */
    public String render(SelfCheckReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("======== 合并审批机器人 · 自检 ========\n");
        sb.append(report.getTime()).append("    ").append(report.getSummary()).append("\n");
        sb.append("======================================\n\n");

        Result first = report.firstToFix();
        if (first != null) {
            sb.append("最先要修：").append(first.getNo()).append(" ")
                    .append(first.getTitle()).append("\n\n");
        } else if (report.getCounts().getOrDefault("warn", 0) > 0) {
            sb.append("没有必须修的项。标「待确认」的看一眼说明即可，不影响使用。\n\n");
        } else {
            sb.append("全部通过。\n\n");
        }

        for (Group g : report.getGroups()) {
            sb.append("【").append(g.getName()).append("】\n");
            for (Result r : g.getItems()) {
                sb.append("[").append(levelZh(r.getLevel())).append("] ")
                        .append(r.getNo()).append(" ").append(r.getTitle()).append("\n");
                if (StringUtils.hasText(r.getDetail())) {
                    sb.append("         详情：").append(r.getDetail()).append("\n");
                }
                if (StringUtils.hasText(r.getFix())) {
                    sb.append("         怎么修：").append(r.getFix()).append("\n");
                }
            }
            sb.append("\n");
        }

        sb.append("--------------------------------------------------\n");
        sb.append("两点说明：\n");
        sb.append(" · 「合并 / 关闭」写权限没法自动验证，只有真合一次才知道。\n");
        sb.append(" · 公网能不能访问不在这里测：服务从自己机器访问自己的公网地址会走内网，\n");
        sb.append("   防火墙没放行也照样通，测了等于没测。真要验：手机切 4G 打开\n");
        sb.append("   http://公网IP:端口/webhook/yunxiao ，返回 405 就是通的。\n");
        return sb.toString();
    }


    private void renumber(SelfCheckReport report) {
        int n = 1;
        for (Group g : report.getGroups()) {
            for (Result r : g.getItems()) {
                r.setNo(String.format("%02d", n++));
            }
        }
    }

    /** 中文说法统一由 {@link Level#getLabel()} 提供，不再在这一层另写一套 switch */
    private static String levelZh(Level l) {
        return l.getLabel();
    }

}
