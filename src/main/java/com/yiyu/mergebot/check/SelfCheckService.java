package com.yiyu.mergebot.check;

import com.lark.oapi.service.im.v1.model.ListChat;
import com.lark.oapi.service.im.v1.model.ListChatResp;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.config.FeishuProperties.MentionRule;
import com.yiyu.mergebot.config.PollProperties;
import com.yiyu.mergebot.config.YunxiaoProperties;
import com.yiyu.mergebot.feishu.CardFactory;
import com.yiyu.mergebot.feishu.FeishuMessageService;
import com.yiyu.mergebot.feishu.FeishuMessageService.ChatProbe;
import com.yiyu.mergebot.feishu.FeishuWsRunner;
import com.yiyu.mergebot.support.Texts;
import com.yiyu.mergebot.support.WebhookDebugStore;
import com.yiyu.mergebot.yunxiao.RepoItem;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import com.yiyu.mergebot.yunxiao.YunxiaoException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.File;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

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

    /** 飞书：应用缺权限 */
    private static final int FEISHU_NO_PERMISSION = 99991672;
    /** 飞书：机器人（或用户）不在这个群里 */
    private static final int FEISHU_NOT_IN_CHAT = 230002;

    /** 仓库编号最多验证这么多个，防止配了二十个仓库时自检跑成几分钟 */
    private static final int MAX_REPO_PROBE = 5;

    private final YunxiaoClient yunxiao;
    private final YunxiaoProperties yunxiaoProps;
    private final FeishuProperties feishuProps;
    private final PollProperties pollProps;
    private final FeishuMessageService messageService;
    private final FeishuWsRunner wsRunner;
    private final WebhookDebugStore debugStore;
    private final CardFactory cardFactory;

    private final String serverPort;
    private final String serverAddress;
    /** 内部入口开关的当前值。只报事实，见 21 项的注释 */
    private final boolean internalEndpointEnabled;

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
        this.yunxiao = yunxiao;
        this.yunxiaoProps = yunxiaoProps;
        this.feishuProps = feishuProps;
        this.pollProps = pollProps;
        this.messageService = messageService;
        this.wsRunner = wsRunner;
        this.debugStore = debugStore;
        this.cardFactory = cardFactory;
        this.internalEndpointEnabled = internalEndpointEnabled;
        this.serverPort = serverPort;
        this.serverAddress = serverAddress;
    }

    /**
     * 跑一遍全部检查。
     *
     * @param sendCard 是否真发一张卡片到群里。这是唯一有副作用的检查，
     *                 也是唯一能证明「有发消息权限」的方式（那个权限没有只读接口可验）
     */
    public Report run(boolean sendCard) {
        long start = System.currentTimeMillis();
        Report report = new Report();
        report.time = LocalDateTime.now().format(FMT);

        // 每组单独兜底：自检的价值在于"把问题指出来"，
        // 如果某一组自己写崩了（空指针之类），不能让整个接口 500 —— 那样
        // 用户连"其它几组是好的"都看不到。崩掉的那组会变成一条 FAIL，
        // 说明这是自检自己的 bug，不是配置问题。
        report.groups.add(safeGroup("一、配置文件", this::checkConfig));
        report.groups.add(safeGroup("二、云效接口", this::checkYunxiao));
        report.groups.add(safeGroup("三、飞书", () -> checkFeishu(sendCard)));
        report.groups.add(safeGroup("四、运行环境", this::checkRuntime));

        renumber(report);
        report.summarize();
        log.info("自检完成，{}，耗时 {} ms", report.summary, System.currentTimeMillis() - start);

        // 有必须修的项时单独打一条 warn：验收的人不一定会打开这个接口，
        // 但部署完一定会看日志。这条能让人在日志里就发现"某个关键配置没填对"
        Result headline = report.firstToFix();
        if (headline != null) {
            log.warn("自检有 {} 项必须修，最先要修的是 #{} {} —— {}",
                    report.getCounts().get("fail"), headline.no, headline.title, headline.detail);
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

    // ================================================================ 一、配置

    private List<Result> checkConfig() {
        List<Result> items = new ArrayList<>();
        items.add(requiredConfigResult());
        items.add(triggerModeResult());
        items.add(pollConfigResult());
        items.add(clickPermissionResult());
        items.add(orgIdResult());
        return items;
    }

    /** 01 四个必填项。缺一项服务本来就起不来，但配置可能来自 jar 同级的另一份文件 */
    private Result requiredConfigResult() {
        Map<String, String> required = new LinkedHashMap<>();
        required.put("云效令牌", yunxiaoProps.getToken());
        required.put("飞书 app-id", feishuProps.getAppId());
        required.put("飞书 app-secret", feishuProps.getAppSecret());
        required.put("审批群 chat-id", feishuProps.getChatId());

        StringBuilder detail = new StringBuilder();
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> e : required.entrySet()) {
            boolean ok = filled(e.getValue());
            detail.append(e.getKey()).append(ok ? " ✓" : " ✗").append("  ");
            if (!ok) {
                missing.add(e.getKey());
            }
        }
        if (missing.isEmpty()) {
            return pass("必填配置项", detail.toString().trim());
        }
        return fail("必填配置项", detail.toString().trim() + "；缺：" + String.join("、", missing),
                "在 application.yml 里补齐上面标 ✗ 的项。服务器上改的是 jar 同级那份"
                        + "（start.sh 用的就是它），改源码里的 application.yml 不生效。"
                        + "注意模板里的「你的应用ID」这类中文占位值不算填过");
    }

    /** 02 触发方式：Webhook 和轮询至少开一条，同时开要提醒会重复发卡 */
    private Result triggerModeResult() {
        boolean webhookReady = filled(yunxiaoProps.getWebhookToken());
        boolean pollOn = pollProps.isEnabled();
        if (webhookReady && pollOn) {
            return warn("触发方式", "Webhook 和轮询同时开着。同一个合并请求会收到两张卡片 —— "
                            + "两条链路各有一套去重规则，互相不认",
                    "长期只留一条：有公网就关轮询（mergebot.poll.enabled: false），"
                            + "没公网就清空 yunxiao.webhook-token");
        }
        if (webhookReady) {
            return pass("触发方式", "云效 Webhook（需要公网能访问到本服务）");
        }
        if (pollOn) {
            return pass("触发方式", "轮询（不用公网，延迟约 "
                    + (pollProps.getIntervalMs() / 1000) + " 秒）");
        }
        return fail("触发方式", "一个都没开：服务在跑，但永远不会发卡片",
                "二选一：① 有公网 → 填 yunxiao.webhook-token，并把同一个值填进云效"
                        + "代码库 → 设置 → WebHooks；② 没公网 → 把 mergebot.poll.enabled 改成 true");
    }

    /** 03 轮询配置是否自相矛盾 */
    private Result pollConfigResult() {
        if (!pollProps.isEnabled()) {
            return skip("轮询配置", "轮询没开，走 Webhook，这项不用管");
        }
        if (pollProps.getRepoIds() == null || pollProps.getRepoIds().isEmpty()) {
            return fail("轮询配置", "轮询开着，但 mergebot.poll.repo-ids 是空的，扫不到任何仓库",
                    "填仓库编号（不是仓库名）。拿法：打开云效任意合并请求，地址里 "
                            + "/repositories/{这串数字}/changeRequests/ 中间那段");
        }
        return pass("轮询配置", "盯 " + pollProps.getRepoIds().size() + " 个仓库："
                + String.join(", ", pollProps.getRepoIds()));
    }

    /** 04 谁能点按钮：白名单和群成员两条通道至少留一条 */
    private Result clickPermissionResult() {
        int whitelist = feishuProps.getAllowedOpenIds() == null ? 0 : feishuProps.getAllowedOpenIds().size();
        if (whitelist > 0 && !feishuProps.isAllowGroupMembers()) {
            return pass("谁能点按钮", "只认白名单里的 " + whitelist + " 个人");
        }
        if (whitelist > 0) {
            return pass("谁能点按钮", "白名单 " + whitelist + " 人 + 审批群所有人");
        }
        if (feishuProps.isAllowGroupMembers()) {
            return pass("谁能点按钮", "审批群里所有人都能点（推荐，加减人自动生效）");
        }
        return fail("谁能点按钮", "白名单为空，且 allow-group-members 被关掉了 —— "
                        + "任何人点按钮都会提示「没有合并权限」",
                "两种改法选一个：① feishu.allow-group-members 改成 true（推荐）；"
                        + "② 把要放行的人写进 feishu.allowed-open-ids（ou_ 开头）");
    }

    /** 05 组织 ID */
    private Result orgIdResult() {
        if (filled(yunxiaoProps.getOrgId())) {
            return pass("云效组织 ID", yunxiaoProps.getOrgId());
        }
        return warn("云效组织 ID", "没填，接口会走 Region 版路径",
                "如果你用的是 codeup.aliyun.com 的组织，必须填。从云效地址栏第一段拿，"
                        + "形如 1234567890abcdef12345678 这样一串十六进制");
    }

    /**
     * 「内部入口开关」这一项（排在全部检查的最后，也就是第 21 项）。
     *
     * 开 = 通过；关 = **警告**而不是失败（设计文档 14.8 的定案）。
     *
     * 为什么只报当前值、不猜部署形态：合并项目根本无从知道监听服务有没有部署，
     * 更不知道它是不是在同一台机器上。说"关着就是错的"会在"只部署合并项目"
     * 这个默认形态下天天误报，那样这份报告很快没人看。
     * 真正能确定"形态二 + 忘了打开开关"的是监听服务那一侧（启动探测 + /health），
     * 这里只负责让人上线验收时看见这个开关的实际状态。
     */
    private Result internalEndpointResult() {
        if (internalEndpointEnabled) {
            return pass("内部入口开关", "已开启，监听服务可以转发过来（/internal/yunxiao 已注册）");
        }
        return warn("内部入口开关",
                "当前关闭。只部署合并项目时正常；若已部署监听服务，请在 .env 设 INTERNAL_ENDPOINT=true 并重启",
                "关着时 /internal/yunxiao 不注册，监听服务转发过来会拿到 404、消息直接进死信。"
                        + "要切到「两个都部署」的形态：先停服务，在 .env 里加 INTERNAL_ENDPOINT=true"
                        + " 并把 SERVER_PORT 改成 18601，再启动");
    }

    // ================================================================ 二、云效

    private List<Result> checkYunxiao() {
        List<Result> items = new ArrayList<>();
        if (!filled(yunxiaoProps.getToken())) {
            items.add(skip("云效接口", "令牌都没填，这几项没法测。先补 yunxiao.token"));
            return items;
        }

        // 01 令牌 + 读代码库权限，一次调用同时验证两件事
        boolean canReadRepo = false;
        try {
            List<RepoItem> repos = yunxiao.listRepositories("");
            canReadRepo = true;
            items.add(pass("令牌有效、能读代码库", "看到 " + repos.size() + " 个代码库"));
        } catch (YunxiaoException e) {
            items.add(tokenFailure(e));
        } catch (Exception e) {
            items.add(fail("令牌有效、能读代码库", e.getMessage(),
                    "先确认服务器能访问 " + yunxiaoProps.getDomain() + "（防火墙、DNS）"));
        }

        // 02 读合并请求权限。没有配置仓库时跳过，不硬凑一个结论
        LinkedHashSet<String> repoIds = configuredRepoIds();
        if (!canReadRepo) {
            items.add(skip("能读合并请求", "上一步没通过，不再重复等超时"));
        } else if (repoIds.isEmpty()) {
            items.add(skip("能读合并请求", "没配仓库编号（走 Webhook 时确实不用配）。"
                    + "想验证的话，随便填一个到 mergebot.poll.repo-ids 再跑一次"));
        } else {
            String repoId = repoIds.iterator().next();
            try {
                int n = yunxiao.listOpenChangeRequests(repoId).size();
                items.add(pass("能读合并请求", "仓库 " + repoId + " 当前有 " + n + " 个待合并请求"));
            } catch (Exception e) {
                // 这里吞掉所有异常，不只 YunxiaoException：漏出去一个空指针，
                // 整组会被 safeGroup 换成一条"这组出错了"，后面的仓库校验和写权限
                // 两项就直接从报告里消失，人被指向一个不存在的 bug
                items.add(repoFailure("能读合并请求", repoId, e));
            }
        }

        // 03 配置里的每个仓库编号是否真实存在
        if (repoIds.isEmpty()) {
            items.add(skip("仓库编号有效", "没配仓库编号，跳过"));
        } else if (!canReadRepo) {
            items.add(skip("仓库编号有效", "上一步没通过，跳过"));
        } else {
            items.add(checkRepoIds(repoIds));
        }

        // 04 写权限：确实没法自动验，明说
        items.add(warn("合并 / 关闭的写权限", "这个没法自动验证 —— 只有真合一次才知道，"
                        + "我不会为了凑一个「全通过」去动你的仓库",
                "找个测试仓库、随便开一个合并请求，在飞书卡片上点一次「合并」。"
                        + "报 403 说明令牌少了「合并请求 读+写」里的写权限，"
                        + "去云效 → 头像 → 个人设置 → 个人访问令牌 → 编辑该令牌补上（令牌值不变，不用重启）"));

        return items;
    }

    /**
     * 把云效失败翻译成"该去改什么"。
     *
     * 判定依据是异常带来的 HTTP 状态码，**不再去 message 里找 "HTTP 401"**：
     * 字符串匹配要求云效的错误文案一个字都不能变，而且别处（卡片操作那一路）
     * 已经改成看状态码了，留两套标准迟早分叉——到时候自检说"令牌好的"、
     * 点按钮却提示"令牌失效"，人只能两边都不信。
     */
    private Result tokenFailure(YunxiaoException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        int status = e.getHttpStatus();
        if (status == HttpStatus.UNAUTHORIZED.value()) {
            return fail("令牌有效、能读代码库", "401：令牌无效或已过期",
                    "云效个人访问令牌默认 7 天过期。去云效 → 右上角头像 → 个人设置 → "
                            + "个人访问令牌，看这条是不是已过期，重新生成后填进 yunxiao.token 并重启");
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return fail("令牌有效、能读代码库", "403：令牌有效，但少了代码仓库的读权限",
                    "去云效 → 头像 → 个人设置 → 个人访问令牌 → 编辑这条令牌，勾上"
                            + "「代码管理 → 代码仓库 → 只读」和「代码管理 → 合并请求 → 读+写」。"
                            + "令牌值不变，改完立即生效，不用重启");
        }
        if (status == HttpStatus.NOT_FOUND.value()) {
            return fail("令牌有效、能读代码库", "404：接口地址不对",
                    "检查 yunxiao.domain 是不是 https://openapi-rdc.aliyuncs.com，"
                            + "以及 org-id 是否填了组织 ID（中心版必须带）");
        }
        // 不是 HTTP 层失败（网络不通、返回内容解析不了）或状态码没带上来：原样展示
        return fail("令牌有效、能读代码库", msg,
                "先确认服务器能访问 " + yunxiaoProps.getDomain() + "（防火墙、DNS、代理）");
    }

    private Result checkRepoIds(LinkedHashSet<String> repoIds) {
        StringBuilder ok = new StringBuilder();
        List<String> bad = new ArrayList<>();
        int n = 0;
        String networkDown = null;

        for (String id : repoIds) {
            if (n++ >= MAX_REPO_PROBE) {
                break;
            }
            try {
                ok.append(id).append("=").append(yunxiao.probeRepository(id)).append("  ");
            } catch (Exception e) {
                if (isNetworkFailure(e)) {
                    // 第一个仓库就超时，说明是整体网络不通。接着探剩下几个只会再各等
                    // 20 秒（读超时），把浏览器一路拖到网关超时（Nginx 默认 60 秒），
                    // 用户看到的是 504 而不是这份报告 —— 那等于自检自己废掉了。
                    networkDown = e.getMessage();
                    break;
                }
                bad.add(id + "（" + shortReason(e) + "）");
            }
        }

        if (networkDown != null) {
            return fail("仓库编号有效", "网络不通，没法验证：" + networkDown,
                    "先确认服务器能访问 " + yunxiaoProps.getDomain()
                            + "（防火墙、DNS、代理）。和上面「令牌」那项一起看");
        }
        if (bad.isEmpty()) {
            return pass("仓库编号有效", ok.toString().trim()
                    + (repoIds.size() > MAX_REPO_PROBE ? "（只验了前 " + MAX_REPO_PROBE + " 个）" : ""));
        }
        return fail("仓库编号有效", "查不到的：" + String.join("、", bad)
                        + (ok.length() > 0 ? "；正常的：" + ok.toString().trim() : ""),
                "编号写错或者令牌没有这个仓库的权限。拿正确编号：调 /test/repos?name=仓库名，"
                        + "返回里的 repoId 就是。注意新版云效页面的地址栏已经不带仓库编号了");
    }

    /**
     * 连不上、超时、DNS 失败归这一类；带 HTTP 状态码的是业务失败，不该短路。
     *
     * 看的是异常的类别，不再去 message 里找"网络或超时"四个字——
     * 那句话是 YunxiaoClient 自己拼的，谁改了措辞这里就静默失效。
     */
    private boolean isNetworkFailure(Throwable e) {
        return e instanceof YunxiaoException && ((YunxiaoException) e).isServiceUnavailable();
    }

    private Result repoFailure(String title, String repoId, Throwable e) {
        int status = httpStatusOf(e);
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (status == HttpStatus.NOT_FOUND.value()) {
            return fail(title, "仓库 " + repoId + " 不存在，或者令牌看不到它",
                    "用 /test/repos?name=仓库名 反查正确编号");
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return fail(title, "仓库 " + repoId + " 没权限",
                    "去云效个人访问令牌里补「合并请求 读+写」权限");
        }
        return fail(title, "仓库 " + repoId + "：" + msg, "按提示内容排查网络或令牌");
    }

    /**
     * 取异常带的 HTTP 状态码；不是云效异常、或失败不在 HTTP 层（网络不通、返回内容解析不了）时返回 0。
     *
     * 自检里判断 401/403/404 一律走这里，不再各方法自己 contains 一遍。
     */
    private int httpStatusOf(Throwable e) {
        return e instanceof YunxiaoException ? ((YunxiaoException) e).getHttpStatus() : 0;
    }

    // ================================================================ 三、飞书

    /**
     * 编排四段：凭证 → 每个群的访问与成员 → 长连接 → 发消息。
     *
     * 群不再只查默认群：配置里出现的每个 chat-id 都要单独验证。
     * 多群之后最容易出的问题就是「默认群好好的，前端群 ID 抄错或机器人没拉进去」，
     * 只查默认群的话自检会全绿，问题要等真发卡时才暴露。
     */
    private List<Result> checkFeishu(boolean sendCard) {
        List<Result> items = new ArrayList<>();
        List<ChatTarget> targets = configuredChatTargets();

        boolean credentialOk = checkCredential(items, targets);

        Map<String, Boolean> chatOkById = new LinkedHashMap<>();
        for (ChatTarget target : targets) {
            chatOkById.put(target.chatId, checkChatAndMembers(items, target, credentialOk));
        }
        if (targets.isEmpty()) {
            addGroupSkips(items, "没配任何群：feishu.chat-id 和 mention-rules 的 chat-id 都是空的");
        }

        checkWs(items);
        checkSendCard(items, targets, chatOkById, sendCard);

        return items;
    }

    /**
     * 配置里出现过的所有群，按「默认群优先、规则按配置顺序」去重。
     *
     * 同一个 chat-id 可能被多条规则引用，只查一次；标签里把来源都列出来，
     * 出问题时能直接看出是哪条规则写错了。
     */
    private List<ChatTarget> configuredChatTargets() {
        Map<String, List<String>> sources = new LinkedHashMap<>();
        if (filled(feishuProps.getChatId())) {
            sources.computeIfAbsent(feishuProps.getChatId().trim(), k -> new ArrayList<>()).add("默认群");
        }
        if (feishuProps.getMentionRules() != null) {
            for (MentionRule rule : feishuProps.getMentionRules()) {
                if (rule == null || !filled(rule.getChatId())) {
                    continue;
                }
                String prefix = filled(rule.getPrefix()) ? rule.getPrefix().trim() : "未写前缀";
                sources.computeIfAbsent(rule.getChatId().trim(), k -> new ArrayList<>()).add(prefix);
            }
        }

        List<ChatTarget> targets = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : sources.entrySet()) {
            targets.add(new ChatTarget(e.getKey(), String.join("、", e.getValue())));
        }
        // 只有一个群时不加后缀，报告和以前完全一样
        boolean showLabel = targets.size() > 1;
        for (ChatTarget target : targets) {
            target.showLabel = showLabel;
        }
        return targets;
    }

    /** 自检里的一个待查群：chat_id + 它在配置里的来源，用来在报告标题里区分 */
    private static class ChatTarget {
        final String chatId;
        final String label;
        boolean showLabel;

        ChatTarget(String chatId, String label) {
            this.chatId = chatId;
            this.label = label;
        }

        /** 多群时给标题加「 · 来源」，单群时保持原标题 */
        String title(String base) {
            return showLabel ? base + " · " + label : base;
        }
    }

    /**
     * 01 应用凭证 + 列群。这一步同时证明 app-id/app-secret 和「获取群组信息」权限。
     *
     * @param chatId 配置的审批群，用来在群列表里确认它到底在不在
     * @return 凭证与列群是否都通过；后面的群检查全部依赖它
     */
    private boolean checkCredential(List<Result> items, List<ChatTarget> targets) {
        try {
            ListChatResp resp = messageService.listChats();
            if (resp == null || resp.getData() == null) {
                // 接口返回空 data 时直接取 items 会空指针，NPE 会伪装成"凭证错误"，
                // 把真正的原因（往往是没有权限）藏起来
                items.add(fail("应用凭证、能列群",
                        "接口返回是空的（code=" + (resp == null ? "无响应" : resp.getCode()) + "）",
                        "先确认 app-id / app-secret，再看有没有「获取群组信息」权限"));
                return false;
            }
            ListChat[] chats = resp.getData().getItems();
            int n = chats == null ? 0 : chats.length;
            Set<String> present = new HashSet<>();
            if (chats != null) {
                for (ListChat c : chats) {
                    if (c != null && filled(c.getChatId())) {
                        present.add(c.getChatId());
                    }
                }
            }
            // 只取了第一页：群多时必须说清楚"后面没查"，否则「配置的群不在列表里」
            // 会被当成 chat-id 写错，白排查一轮
            boolean hasMore = Boolean.TRUE.equals(resp.getData().getHasMore());
            if (hasMore) {
                log.warn("机器人所在群超过 {} 个，自检只检查第一页这 {} 个，其余群不检查", n, n);
            }
            List<String> missing = new ArrayList<>();
            for (ChatTarget target : targets) {
                if (!present.contains(target.chatId)) {
                    missing.add(target.label);
                }
            }
            items.add(pass("应用凭证、能列群", chatsDetail(n, hasMore, targets, missing)));
            return true;
        } catch (Exception e) {
            items.add(feishuCredentialFailure(e.getMessage()));
            return false;
        }
    }

    /**
     * 列群这一步的结论文案：重点说清「配置的群有几个不在这份列表里」。
     *
     * hasMore=true 时列表只到第一页，所以"没找到"不能下死结论——
     * 那个群完全可能在没查的那部分里。
     */
    private String chatsDetail(int chatCount, boolean hasMore, List<ChatTarget> targets,
                               List<String> missing) {
        String scope = hasMore ? "（只查了前 " + chatCount + " 个，其余群未检查）" : "";
        if (targets.isEmpty()) {
            return "机器人所在群 " + chatCount + " 个" + scope + "，但一个配置群都没填";
        }
        if (missing.isEmpty()) {
            return "机器人所在群 " + chatCount + " 个" + scope + "，配置的 " + targets.size() + " 个群都在";
        }
        String hint = hasMore ? "（这些群可能在未检查的那部分里，可去 /test/chats 核对）" : "";
        return "机器人所在群 " + chatCount + " 个" + scope + "，列表里没有："
                + String.join("；", missing) + hint;
    }

    /**
     * 02~04 群可访问、能查群成员、能换出人名。
     *
     * 三段写在一起，是因为后两段都依赖"群能访问"：拆成三个独立方法反而要在三处
     * 重复判同一个前置条件，读的时候还得来回跳。
     *
     * @return 群是否可访问
     */
    private boolean checkChatAndMembers(List<Result> items, ChatTarget target, boolean credentialOk) {
        if (!credentialOk) {
            addGroupSkips(items, "上一步凭证没通过，跳过");
            return false;
        }

        ChatProbe probe = messageService.chatProfile(target.chatId);
        items.add(chatAccessResult(target, probe));
        addMembersAndContact(items, target, probe);
        return probe.isChatOk();
    }

    /** 群这一组没法测时的三连跳过，保证报告里编号不空档 */
    private void addGroupSkips(List<Result> items, String why) {
        items.add(skip("审批群可访问", why));
        items.add(skip("能查群成员", why));
        items.add(skip("能换出人名", why));
    }

    private Result chatAccessResult(ChatTarget target, ChatProbe probe) {
        String title = target.title("审批群可访问");
        if (probe.isChatOk()) {
            // 群名不是关键信息，飞书没返回时给个占位，别输出「群「null」」
            String name = StringUtils.hasText(probe.getChatName()) ? probe.getChatName() : "（群名未返回）";
            return pass(title, "群「" + name + "」可访问，机器人在群里");
        }
        if (probe.getChatErrorCode() == FEISHU_NOT_IN_CHAT) {
            return fail(title, "230002：机器人不在这个群里",
                    "打开那个群 → 右上角设置 → 群机器人 → 添加机器人 → 选你这个应用。"
                            + "加完立即生效，不用重启");
        }
        if (probe.getChatErrorCode() == FEISHU_NO_PERMISSION) {
            return fail(title, "99991672：缺「获取群组信息」权限",
                    permissionFix("获取群组信息", "im:chat:readonly"));
        }
        if (probe.getChatErrorCode() > 0) {
            return fail(title,
                    "code=" + probe.getChatErrorCode() + " msg=" + probe.getChatErrorMsg(),
                    "chat-id 写错的可能性最大。拿正确值：/test/chats 看机器人所在的群列表");
        }
        return fail(title, probe.getChatErrorMsg(),
                "先确认服务器能不能访问 open.feishu.cn");
    }

    private void addMembersAndContact(List<Result> items, ChatTarget target, ChatProbe probe) {
        String membersTitle = target.title("能查群成员");
        String contactTitle = target.title("能换出人名");
        if (!probe.isChatOk()) {
            items.add(skip(membersTitle, "上一项没通过，跳过"));
            items.add(skip(contactTitle, "上一项没通过，跳过"));
            return;
        }
        if (!probe.isMembersOk()) {
            items.add(membersFailure(membersTitle, probe));
            items.add(skip(contactTitle, "上一项没通过，跳过"));
            return;
        }
        items.add(pass(membersTitle, "群成员 "
                + (probe.getMemberTotal() == null ? "?" : probe.getMemberTotal()) + " 人"));
        if (probe.getSampleOpenId() == null) {
            items.add(skip(contactTitle, "群里没取到真人成员（可能只有机器人），没法试。"
                    + "往群里拉一个人再跑一次"));
        } else {
            items.add(checkContact(contactTitle, probe.getSampleOpenId()));
        }
    }

    private Result membersFailure(String title, ChatProbe probe) {
        if (probe.getMembersErrorCode() == FEISHU_NO_PERMISSION) {
            return fail(title, "99991672：缺「查看群成员」权限",
                    permissionFix("查看群成员", "im:chat.members:read"));
        }
        return fail(title,
                "code=" + probe.getMembersErrorCode() + " msg=" + probe.getMembersErrorMsg(),
                "多半还是权限问题，按上面的路径开「查看群成员」");
    }

    /** 05 长连接：只影响按钮，不影响发卡片，但用户感知最强 */
    private void checkWs(List<Result> items) {
        if (wsRunner.isConnected()) {
            items.add(pass("长连接（按钮回调）", "已建立，点卡片按钮会有反应"));
        } else {
            items.add(fail("长连接（按钮回调）", "没建立。卡片能发出去，但点「合并」不会有任何反应",
                    "① 刚启动的话等 5~10 秒再刷新本页；② 还没好就看日志搜「飞书长连接」，"
                            + "若报 1000040350 说明同一应用被多个进程连着（上限 50 条），"
                            + "ps -ef | grep java 查残留进程"));
        }
    }

    /** 06 发消息权限：唯一的验证方式是真发一条。只发第一个群，避免多群时刷屏 */
    private void checkSendCard(List<Result> items, List<ChatTarget> targets,
                               Map<String, Boolean> chatOkById, boolean sendCard) {
        if (!sendCard) {
            items.add(skip("能发消息", "本次没发卡片（地址栏加 ?card=true 才发）"));
            return;
        }
        if (targets.isEmpty()) {
            items.add(skip("能发消息", "没配任何群，没地方发"));
            return;
        }
        ChatTarget target = targets.get(0);
        if (!Boolean.TRUE.equals(chatOkById.get(target.chatId))) {
            items.add(skip("能发消息", "群都访问不到，先修上面那项"));
            return;
        }
        try {
            String messageId = messageService.sendCard(target.chatId, selfCheckCard());
            items.add(pass("能发消息",
                    "已发一张到「" + target.label + "」，去群里看一眼。messageId=" + messageId));
        } catch (Exception e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (msg.contains(String.valueOf(FEISHU_NOT_IN_CHAT))) {
                items.add(fail("能发消息", "230002：机器人不在群里",
                        "群设置 → 群机器人 → 添加机器人"));
            } else if (msg.contains(String.valueOf(FEISHU_NO_PERMISSION))) {
                items.add(fail("能发消息", "99991672：缺发消息权限",
                        permissionFix("以机器人身份发消息", "im:message:send_as_bot")));
            } else {
                items.add(fail("能发消息", msg,
                        "权限刚加的话，必须去「版本管理与发布」创建版本并发布，不发版等于没加"));
            }
        }
    }

    private Result feishuCredentialFailure(String raw) {
        String msg = raw == null ? "" : raw;
        if (msg.contains("10014")) {
            return fail("应用凭证、能列群", "10014：app-secret 不对",
                    "开发者后台 → 你的应用 → 凭证与基础信息 → 重新复制 App Secret");
        }
        if (msg.contains("10003")) {
            return fail("应用凭证、能列群", "10003：app-id 或参数不对",
                    "检查 feishu.app-id 是不是 cli_ 开头、有没有多复制空格");
        }
        if (msg.contains(String.valueOf(FEISHU_NO_PERMISSION))) {
            return fail("应用凭证、能列群", "凭证有效，但缺「获取群组信息」权限，列不出群",
                    permissionFix("获取群组信息", "im:chat:readonly"));
        }
        return fail("应用凭证、能列群", msg,
                "先确认服务器能访问 open.feishu.cn，再看 app-id / app-secret 是否填错");
    }

    private Result checkContact(String title, String openId) {
        try {
            Map<String, Object> r = messageService.diagnoseUserName(openId);
            if (Boolean.TRUE.equals(r.get("success"))) {
                Object name = r.get("name");
                return pass(title, "卡片上的操作人会显示真名（示例：" + name + "）");
            }
            Object code = r.get("code");
            if (code != null && String.valueOf(code).contains(String.valueOf(FEISHU_NO_PERMISSION))) {
                return warn(title, "99991672：缺通讯录权限，卡片上操作人会显示"
                                + "「未知用户（末 6 位）」。不影响合并，只是看不出是谁点的",
                        permissionFix("获取通讯录基本信息", "contact:contact.base:readonly"));
            }
            return warn(title, "code=" + code + " msg=" + r.get("msg"),
                    "见返回里的 hint。常见是这个人不在应用可用范围，"
                            + "去开发者后台 → 版本管理与发布 → 可用范围 里把他加上");
        } catch (Exception e) {
            return warn(title, e.getMessage(), "看网络能否访问 open.feishu.cn");
        }
    }

    // ================================================================ 四、运行环境

    private List<Result> checkRuntime() {
        List<Result> items = new ArrayList<>();

        // 01 监听地址。只听 127.0.0.1 时，云效从公网打不进来
        String addr = StringUtils.hasText(serverAddress) ? serverAddress : "0.0.0.0";
        if ("127.0.0.1".equals(serverAddress) || "localhost".equals(serverAddress)) {
            items.add(warn("服务监听地址", addr + ":" + serverPort
                            + "，只有本机能连。云效从公网打不进来（配了 Nginx 反代就是这样，正常）",
                    "如果没配 Nginx 反代而云效又打不进来，把 server.address 那行注释掉，重启"));
        } else {
            items.add(pass("服务监听地址", addr + ":" + serverPort + "（所有网卡）"));
        }

        // 02 JDK
        items.add(pass("运行环境", "Java " + System.getProperty("java.version")
                + " · " + System.getProperty("java.home")));

        // 03 用的是哪份配置文件。这是运维最容易搞混的一处：
        //    start.sh 用 --spring.config.additional-location 指向 jar 同级，
        //    所以改源码里的 yml 不生效。
        //    这里不能用当前工作目录判断 —— 脚本并没有 cd 到安装目录，
        //    从别处执行 start.sh 时工作目录是执行处，结论会正好反过来。
        items.add(configSourceResult());

        // 04 有没有真的收到过云效推送。没收到过，说明云效那边或网络还没通
        items.add(checkLastWebhook());

        // 05 排错接口本身的安全提醒。能跑到这里就说明开关一定是开的
        //    （本类只在 mergebot.test-endpoints=true 时才被创建），不用再判断
        items.add(warn("排错接口开关", "mergebot.test-endpoints 开着，/test/* 谁都能调（包括发消息）",
                "验收完改成 false 并重启。调的时候只用服务器本机 127.0.0.1，"
                        + "别用公网地址，免得把群 ID 和仓库列表暴露在外面"));

        // 21 内部入口开关。放在最后，是为了不打乱前面各项的编号——
        // 手册和群里的说法都是"看第几项"，插在中间会让那些说法全部错位
        items.add(internalEndpointResult());

        return items;
    }

    private Result configSourceResult() {
        File location = codeLocation();
        // 部署时 location 就是 .../merge-bot.jar，父目录 = start.sh 里的 APP_HOME；
        // IDE 里是 target/classes，那里也有一份 application.yml，但那是构建产物，
        // 两种情况的说法必须分开，否则 IDE 里会被告知"start.sh 加载的就是这份"
        boolean deployed = location.isFile();
        File home = deployed ? location.getParentFile() : location;
        File beside = new File(home, "application.yml");

        if (deployed) {
            if (beside.isFile()) {
                return pass("配置文件来源", "用的是 " + beside.getAbsolutePath()
                        + "（和 jar 同级，start.sh 加载的就是这份）");
            }
            return fail("配置文件来源", home.getAbsolutePath() + " 下没有 application.yml，"
                            + "现在用的是打包进 jar 的那份，改外面的配置不会生效",
                    "把 application.yml 放到 " + home.getAbsolutePath() + "，和 jar 同级，再重启");
        }
        if (beside.isFile()) {
            return pass("配置文件来源", "IDE 里跑，用的是 " + beside.getAbsolutePath()
                    + "（打包部署后要改的是 jar 同级那份）");
        }
        return pass("配置文件来源", "IDE 里跑，用的是 src/main/resources/application.yml");
    }

    /**
     * 本类是从哪加载的：部署时是 jar 文件，IDE 里是 target/classes 目录。
     *
     * **优先看 java.class.path**。start.sh 用的是 `java -jar merge-bot.jar`，这时这个属性
     * 就是 jar 的完整路径，不受执行目录影响。
     *
     * 不能直接拿 CodeSource 转 File：Spring Boot 可执行 jar 里的类装在
     * `jar!/BOOT-INF/classes!/` 这个嵌套位置上，CodeSource 拿到的是 jar: 协议地址，
     * `new File(URI)` 会抛 `IllegalArgumentException: URI is not hierarchical`
     * （实测过），异常被下面接住后静默退回 user.dir —— 又回到"结论随执行目录漂移"，
     * 等于这次修复没生效，而且日志里看不出来。
     */
    private File codeLocation() {
        File fromClasspath = jarFromClasspath(System.getProperty("java.class.path", ""));
        if (fromClasspath != null) {
            return fromClasspath;
        }
        try {
            return new File(SelfCheckService.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            log.debug("取自身加载位置失败，退回当前工作目录", e);
            return new File(System.getProperty("user.dir", "."));
        }
    }

    /**
     * 从 classpath 里认出"我们自己这个 jar"。
     *
     * 只有 classpath 恰好只有一项、且那一项是 jar 时才认 —— `java -jar x.jar` 就是这个形态。
     * IDE 或 `java -cp a:b:c` 启动时，classpath 里混着一堆依赖 jar，随便挑一个会把
     * 依赖所在的目录当成部署目录，结论错得更离谱。认不准就返回 null，让调用方走 CodeSource。
     */
    static File jarFromClasspath(String classpath) {
        if (!StringUtils.hasText(classpath)) {
            return null;
        }
        String[] entries = classpath.split(File.pathSeparator);
        if (entries.length != 1 || !entries[0].endsWith(".jar")) {
            return null;
        }
        File jar = new File(entries[0]);
        // 转绝对路径：启动脚本用的是绝对路径，但手敲 `java -jar merge-bot.jar` 时
        // classpath 里就是相对名，不转的话后面取父目录会取到 null
        return jar.isFile() ? jar.getAbsoluteFile() : null;
    }

    private Result checkLastWebhook() {
        Map<String, Object> latest = debugStore.latest();
        if (latest.isEmpty()) {
            return warn("最近一次 Webhook", "服务启动以来还没收到过任何推送",
                    "走 Webhook 的话：① 云效 Webhook 的 URL 用公网地址，不能填 127.0.0.1；"
                            + "② 服务器端口要放行（安全组 + 本机防火墙）；"
                            + "③ 去云效投递记录点「测试」或「重试」，再看这个接口");
        }
        String time = String.valueOf(latest.get("收到时间"));
        String note = String.valueOf(latest.get("处理结果"));
        boolean tokenOk = Boolean.TRUE.equals(latest.get("token 是否匹配"));
        if (!tokenOk) {
            return fail("最近一次 Webhook", time + " 收到一条，但 Secret Token 不匹配",
                    "云效 Webhook 里填的 Secret Token 必须和 yunxiao.webhook-token 完全一致"
                            + "（前后空格也算不一致）");
        }
        if (note.startsWith("成功")) {
            return pass("最近一次 Webhook", time + " 收到并发送成功");
        }
        if (note.startsWith("忽略")) {
            return warn("最近一次 Webhook", time + " 收到了，但被忽略：" + note,
                    "通常是云效勾错了触发事件（只勾「合并请求事件」），"
                            + "或者云效点的是「测试」按钮（那是推送事件，被忽略才是对的）");
        }
        return fail("最近一次 Webhook", time + " 处理失败：" + note,
                "看返回里的原因；报文结构对不上时用 /test/last-webhook 看原文");
    }

    // ================================================================ 渲染

    /** 纯文本版，给人在浏览器里直接看 */
    public String render(Report report) {
        StringBuilder sb = new StringBuilder();
        sb.append("======== 合并审批机器人 · 自检 ========\n");
        sb.append(report.time).append("    ").append(report.summary).append("\n");
        sb.append("======================================\n\n");

        Result first = report.firstToFix();
        if (first != null) {
            sb.append("最先要修：").append(first.no).append(" ").append(first.title).append("\n\n");
        } else if (report.getCounts().getOrDefault("warn", 0) > 0) {
            sb.append("没有必须修的项。标「待确认」的看一眼说明即可，不影响使用。\n\n");
        } else {
            sb.append("全部通过。\n\n");
        }

        for (Group g : report.groups) {
            sb.append("【").append(g.name).append("】\n");
            for (Result r : g.items) {
                sb.append("[").append(levelZh(r.level)).append("] ")
                        .append(r.no).append(" ").append(r.title).append("\n");
                if (StringUtils.hasText(r.detail)) {
                    sb.append("         详情：").append(r.detail).append("\n");
                }
                if (StringUtils.hasText(r.fix)) {
                    sb.append("         怎么修：").append(r.fix).append("\n");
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

    // ================================================================ 工具

    private LinkedHashSet<String> configuredRepoIds() {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (pollProps.getRepoIds() != null) {
            ids.addAll(pollProps.getRepoIds());
        }
        if (yunxiaoProps.getRepos() != null) {
            ids.addAll(yunxiaoProps.getRepos().values());
        }
        ids.removeIf(s -> !StringUtils.hasText(s));
        return ids;
    }

    /**
     * 空值，或还是模板里的占位值。
     *
     * 判断规则本身放在 {@link Texts#isPlaceholder(String)}，和启动校验共用一份：
     * 真实凭据只可能是英文字母、数字、下划线和横线（cli_xxx / pt_xxx / oc_xxx / 十六进制
     * 组织 ID），出现中文就一定是从模板抄下来没改的「你的应用ID」「自己定一个随机字符串」。
     *
     * 这个规则以前在自检和启动校验里各写一套，自检修了、启动校验没修，
     * 结果照抄模板能启动、接口全调不通。合并到工具类就是为了不再有第二次。
     */
    private boolean filled(String v) {
        return !Texts.isPlaceholder(v);
    }

    /**
     * 每个仓库一行短结论。一眼能看出"是不存在、没权限，还是别的原因"。
     *
     * 和别处一样看状态码，不看 message 里有没有 "HTTP 404"。
     */
    private String shortReason(Throwable e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (!StringUtils.hasText(msg)) {
            return "查不到";
        }
        int status = httpStatusOf(e);
        if (status == HttpStatus.NOT_FOUND.value()) {
            return "不存在或没权限";
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return "没权限";
        }
        return msg.length() > 40 ? msg.substring(0, 40) + "…" : msg;
    }

    private String permissionFix(String cnName, String scope) {
        return "飞书开放平台 open.feishu.cn → 你的应用 → 权限管理 → 搜索「" + cnName
                + "」→ 开通（标识是 " + scope + "）；然后**必须**去"
                + "「版本管理与发布」创建版本并发布，不发版等于没加";
    }

    /** 自检发出的那张卡。刻意做得短，看到就说明「在群 + 能发消息」两件事都成了 */
    private String selfCheckCard() {
        String time = LocalDateTime.now().format(FMT);
        return cardFactory.noticeCard("合并审批机器人 · 自检",
                Arrays.asList(
                        "能看到这张卡片，说明 **机器人已经在群里**，并且 **有发消息权限**。",
                        "其余检查结果（云效令牌、群成员、按钮回调）看 /test/doctor 的返回。"),
                "由自检接口自动发出 · " + time + " · 可以忽略");
    }

    private void renumber(Report report) {
        int n = 1;
        for (Group g : report.groups) {
            for (Result r : g.items) {
                r.no = String.format("%02d", n++);
            }
        }
    }

    private static Result pass(String title, String detail) {
        return new Result(Level.PASS, title, detail, null);
    }

    private static Result warn(String title, String detail, String fix) {
        return new Result(Level.WARN, title, detail, fix);
    }

    private static Result fail(String title, String detail, String fix) {
        return new Result(Level.FAIL, title, detail, fix);
    }

    private static Result skip(String title, String detail) {
        return new Result(Level.SKIP, title, detail, null);
    }

    private static String levelZh(Level l) {
        switch (l) {
            case PASS:
                return "通过";
            case WARN:
                return "待确认";
            case FAIL:
                return "需要修";
            default:
                return "跳过";
        }
    }

    // ================================================================ 数据

    public enum Level {
        /** 验证通过 */
        PASS,
        /** 验不了，或者缺了不影响主流程 */
        WARN,
        /** 不改就用不了 */
        FAIL,
        /** 依赖的前一项没通过，这项没测 */
        SKIP
    }

    public static class Result {
        private String no;
        private final Level level;
        private final String title;
        private final String detail;
        private final String fix;

        Result(Level level, String title, String detail, String fix) {
            this.level = level;
            this.title = title;
            this.detail = detail;
            this.fix = fix;
        }

        public String getNo() {
            return no;
        }

        public Level getLevel() {
            return level;
        }

        public String getTitle() {
            return title;
        }

        public String getDetail() {
            return detail;
        }

        public String getFix() {
            return fix;
        }
    }

    public static class Group {
        private final String name;
        private final List<Result> items;

        Group(String name, List<Result> items) {
            this.name = name;
            this.items = items;
        }

        public String getName() {
            return name;
        }

        public List<Result> getItems() {
            return items;
        }
    }

    public static class Report {
        private String time;
        private String summary;
        private Map<String, Integer> counts = new LinkedHashMap<>();
        private List<Group> groups = new ArrayList<>();

        void summarize() {
            int pass = 0;
            int warn = 0;
            int fail = 0;
            int skip = 0;
            for (Group g : groups) {
                for (Result r : g.items) {
                    switch (r.level) {
                        case PASS:
                            pass++;
                            break;
                        case WARN:
                            warn++;
                            break;
                        case FAIL:
                            fail++;
                            break;
                        default:
                            skip++;
                            break;
                    }
                }
            }
            counts.put("total", pass + warn + fail + skip);
            counts.put("pass", pass);
            counts.put("warn", warn);
            counts.put("fail", fail);
            counts.put("skip", skip);
            summary = "共 " + counts.get("total") + " 项：通过 " + pass
                    + " · 待确认 " + warn + " · 需要修 " + fail + " · 跳过 " + skip;
            if (fail == 0 && warn > 0) {
                summary += "（没有必须修的项，待确认的看一眼说明即可）";
            }
        }

        /**
         * 第一个必须修的项，没有就返回 null。
         *
         * **只认 FAIL**。以前没有 FAIL 时会退而返回第一个「待确认」，而写权限那一项
         * 永远是待确认 —— 结果每次自检都打印"最先要修：合并 / 关闭的写权限"，
         * 让用户去修一件根本不需要修、也修不了的事。跑三次之后整份报告就没人看了。
         */
        Result firstToFix() {
            for (Group g : groups) {
                for (Result r : g.items) {
                    if (r.level == Level.FAIL) {
                        return r;
                    }
                }
            }
            return null;
        }

        public String getTime() {
            return time;
        }

        public String getSummary() {
            return summary;
        }

        public Map<String, Integer> getCounts() {
            return counts;
        }

        public List<Group> getGroups() {
            return groups;
        }
    }
}
