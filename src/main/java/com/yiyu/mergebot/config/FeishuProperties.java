package com.yiyu.mergebot.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 飞书侧配置。
 */
@Data
@ConfigurationProperties(prefix = "feishu")
public class FeishuProperties {

    /** 应用 App ID，形如 cli_xxx */
    private String appId;

    /** 应用 App Secret */
    private String appSecret;

    /** 接收审批卡片的群 chat_id，形如 oc_xxx */
    private String chatId;

    /**
     * 允许点按钮的人的 open_id 白名单，形如 ou_xxx。
     * 空列表本身不会放行任何人，需要配合 allowGroupMembers 才有放行来源。
     */
    private List<String> allowedOpenIds = new ArrayList<>();

    /**
     * 除了白名单之外，是否允许"本群成员"也能点按钮。
     *
     * 打开后就不需要维护名单了：谁进群谁就能点，谁退群自动失效（最迟一个缓存周期）。
     * 代价是每次判断要调一次飞书接口，并且应用必须有"查看群成员 / 获取群组信息"权限。
     *
     * 为什么这个设计比"白名单全量维护"划算：
     * 卡片是可以被转发的，所以校验"你在不在这个群"，比校验"你有没有拿到这张卡"更贴近真实意图。
     *
     * 默认 true。接口调不通时一律判为"不是成员"，是拒绝而不是放行，
     * 所以就算权限没配好，也只会点不动，不会造成越权。
     */
    private boolean allowGroupMembers = true;

    /**
     * 群成员名单的缓存秒数。
     *
     * 实现是**整批缓存全量成员名单**，不是按人缓存"是/不是成员"的结论：
     *   - 名单里有的人直接放行，不用再打接口；
     *   - 名单里没有的人会强制刷新一次再判断，所以刚被拉进群的人不用等缓存过期；
     *   - 拉名单失败时沿用上一份，只有从来没成功拿到过才判为"不是成员"。
     *
     * 退群的人最迟一个缓存周期后就点不动了（期限到了会重新拉一次）。
     * 填 0 表示每次判断都重新拉。
     */
    private int groupMemberCacheSeconds = 300;

    /**
     * 待审批卡片的 @ 人规则。
     *
     * 为什么按前缀、不按仓库 ID：仓库几十上百个，逐个配一遍等于给自己造了一张迟早过期的表。
     * 按代码组前缀配只需要几条，新仓库自动继承，人员变动也只改这一处。
     *
     * 为什么用列表而不是 Map：Spring 绑定 Map 的键时会把键里的斜杠去掉，
     * 「1998java/user_center」会变成「1998javauser_center」，规则静默失效。
     * 写成列表后前缀是普通值，斜杠能原样保留。
     */
    private List<MentionRule> mentionRules = new ArrayList<>();

    /**
     * 有没有任何可用的目标群：默认审批群，或任意一条规则里配了 chat-id。
     *
     * 轮询的启动判断用它。只看默认群的话，「按项目分群、不设默认群」的部署会让轮询整个不跑，
     * 但那些配了规则群的仓库本来是能正常发的。
     */
    public boolean hasAnyChatTarget() {
        if (chatId != null && !chatId.trim().isEmpty()) {
            return true;
        }
        if (mentionRules == null) {
            return false;
        }
        for (MentionRule rule : mentionRules) {
            if (rule != null && rule.getChatId() != null && !rule.getChatId().trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 一条 @ 人规则：仓库完整路径以 prefix 开头时，@ people 里的这些人。
     *
     * 一个 prefix 可以配多个人；同一个人也可以出现在多条规则里，生成 at 标签时会自动去重。
     * 匹配的是仓库完整路径（形如 1998java/user_center），不是字符串包含：
     * 配 "1998java/" 只命中 1998java 组下的仓库，不会误伤 1998java-old 这种同名前缀。
     */
    @Data
    public static class MentionRule {
        /** 仓库完整路径前缀，如 "1998java/" 或 "1998java/user_center" */
        private String prefix;

        /**
         * 要 @ 的人：飞书群里的显示名，或 ou_ 开头的 open_id。
         *
         * 留空表示这条规则只决定卡片发到哪个群，不 @ 任何人（卡片照常发）。
         * 只有显式写 "all" 才会 @所有人。
         */
        private List<String> people = new ArrayList<>();

        /**
         * 命中这条规则时，卡片发到哪个群（oc_ 开头的会话 ID）。
         *
         * 不填就继续找下一条命中的规则；都不填才回落到 feishu.chat-id。
         * 多条规则同时命中时，**第一条配了 chat-id 的规则**决定投递群，
         * 所以规则顺序就是群路由的优先级。
         */
        private String chatId;
    }
}
