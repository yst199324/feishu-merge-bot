package com.yiyu.mergebot.check;

import com.yiyu.mergebot.check.SelfCheckReport.Result;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.config.PollProperties;
import com.yiyu.mergebot.config.YunxiaoProperties;
import com.yiyu.mergebot.support.Texts;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.yiyu.mergebot.check.SelfCheckReport.Result.fail;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.pass;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.skip;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.warn;

/**
 * 第一组：配置文件本身对不对。
 *
 * 只读配置，不碰任何外部接口——所以这一组永远能跑出结果，
 * 后面几组失败时至少能先确认"是不是配置根本没填"。
 *
 * 原来这五个检查方法混在 1000 多行的 SelfCheckService 里，和云效、飞书、
 * 运行环境的东西放在一起，改一项要在四个领域之间跳。
 */
@Component
@ConditionalOnProperty(name = "mergebot.test-endpoints", havingValue = "true")
class ConfigCheck {

    private final YunxiaoProperties yunxiaoProps;
    private final FeishuProperties feishuProps;
    private final PollProperties pollProps;
    private final boolean internalEndpointEnabled;

    ConfigCheck(YunxiaoProperties yunxiaoProps, FeishuProperties feishuProps,
                PollProperties pollProps,
                @Value("${mergebot.internal-endpoint-enabled:false}") boolean internalEndpointEnabled) {
        this.yunxiaoProps = yunxiaoProps;
        this.feishuProps = feishuProps;
        this.pollProps = pollProps;
        this.internalEndpointEnabled = internalEndpointEnabled;
    }

    List<Result> check() {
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
    Result internalEndpointResult() {
        if (internalEndpointEnabled) {
            return pass("内部入口开关", "已开启，监听服务可以转发过来（/internal/yunxiao 已注册）");
        }
        return warn("内部入口开关",
                "当前关闭。只部署合并项目时正常；若已部署监听服务，请在 .env 设 INTERNAL_ENDPOINT=true 并重启",
                "关着时 /internal/yunxiao 不注册，监听服务转发过来会拿到 404、消息直接进死信。"
                        + "要切到「两个都部署」的形态：先停服务，在 .env 里加 INTERNAL_ENDPOINT=true"
                        + " 并把 SERVER_PORT 改成 18601，再启动");
    }

    /** 空值，或还是模板里的占位值。规则和启动校验共用 {@link Texts#isPlaceholder} */
    private boolean filled(String value) {
        return !Texts.isPlaceholder(value);
    }
}
