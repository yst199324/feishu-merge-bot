package com.yiyu.mergebot.check;

import com.lark.oapi.service.im.v1.model.ListChat;
import com.lark.oapi.service.im.v1.model.ListChatResp;
import com.yiyu.mergebot.check.SelfCheckReport.Result;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.config.FeishuProperties.MentionRule;
import com.yiyu.mergebot.feishu.CardFactory;
import com.yiyu.mergebot.feishu.ChatProbe;
import com.yiyu.mergebot.feishu.FeishuMessageService;
import com.yiyu.mergebot.feishu.FeishuSender;
import com.yiyu.mergebot.feishu.FeishuWsRunner;
import com.yiyu.mergebot.feishu.UserNameDiagnosis;
import com.yiyu.mergebot.support.Texts;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.yiyu.mergebot.check.SelfCheckReport.Result.fail;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.pass;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.skip;
import static com.yiyu.mergebot.check.SelfCheckReport.Result.warn;

/**
 * 第三组：飞书侧——应用凭证、每个配置群的访问与成员、长连接、发消息。
 *
 * 群不再只查默认群：配置里出现的每个 chat-id 都要单独验证。
 * 多群之后最容易出的问题就是「默认群好好的，前端群 ID 抄错或机器人没拉进去」，
 * 只查默认群的话自检会全绿，问题要等真发卡时才暴露。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "mergebot.test-endpoints", havingValue = "true")
class FeishuCheck {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 飞书：应用缺权限 */
    private static final int FEISHU_NO_PERMISSION = 99991672;
    /** 飞书：机器人（或用户）不在这个群里 */
    private static final int FEISHU_NOT_IN_CHAT = 230002;

    private final FeishuMessageService messageService;
    private final FeishuSender sender;
    private final FeishuWsRunner wsRunner;
    private final FeishuProperties feishuProps;
    private final CardFactory cardFactory;

    FeishuCheck(FeishuMessageService messageService, FeishuSender sender, FeishuWsRunner wsRunner,
                FeishuProperties feishuProps, CardFactory cardFactory) {
        this.messageService = messageService;
        this.sender = sender;
        this.wsRunner = wsRunner;
        this.feishuProps = feishuProps;
        this.cardFactory = cardFactory;
    }

    List<Result> check(boolean sendCard) {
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
            String messageId = sender.sendCard(target.chatId, selfCheckCard());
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
            UserNameDiagnosis diagnosis = messageService.diagnoseUserName(openId);
            if (Boolean.TRUE.equals(diagnosis.getSuccess())) {
                return pass(title, "卡片上的操作人会显示真名（示例：" + diagnosis.getName() + "）");
            }
            Integer code = diagnosis.getCode();
            if (code != null && String.valueOf(code).contains(String.valueOf(FEISHU_NO_PERMISSION))) {
                return warn(title, "99991672：缺通讯录权限，卡片上操作人会显示"
                                + "「未知用户（末 6 位）」。不影响合并，只是看不出是谁点的",
                        permissionFix("获取通讯录基本信息", "contact:contact.base:readonly"));
            }
            return warn(title, "code=" + code + " msg=" + diagnosis.getMsg(),
                    "见返回里的 hint。常见是这个人不在应用可用范围，"
                            + "去开发者后台 → 版本管理与发布 → 可用范围 里把他加上");
        } catch (Exception e) {
            return warn(title, e.getMessage(), "看网络能否访问 open.feishu.cn");
        }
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

    private boolean filled(String value) {
        return !Texts.isPlaceholder(value);
    }
}
