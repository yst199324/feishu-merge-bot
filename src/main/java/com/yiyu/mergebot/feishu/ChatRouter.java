package com.yiyu.mergebot.feishu;

import com.yiyu.mergebot.config.FeishuProperties;
import org.springframework.stereotype.Component;

/**
 * 按仓库路径决定审批卡片发到哪个群。
 *
 * 规则直接复用 {@link MentionResolver#chatIdFor(String)}：命中的第一条配了 chat-id 的前缀规则
 * 决定目标群，没配或没命中就用 feishu.chat-id 默认群。
 *
 * 单独拆成组件是为了三个发卡入口（Webhook、轮询、流水线）共用同一套路由，
 * 避免各写一份判断、以后改一处漏两处。
 */
@Component
public class ChatRouter {

    private final FeishuProperties props;
    private final MentionResolver mentionResolver;

    public ChatRouter(FeishuProperties props, MentionResolver mentionResolver) {
        this.props = props;
        this.mentionResolver = mentionResolver;
    }

    /**
     * @param repoPath 仓库完整路径，形如 1998java/user_center
     * @return 目标群 chat_id，永远非空（除非配置本身没填 chat-id）
     */
    public String chatIdFor(String repoPath) {
        if (mentionResolver != null) {
            String routed = mentionResolver.chatIdFor(repoPath);
            if (routed != null && !routed.trim().isEmpty()) {
                return routed.trim();
            }
        }
        return props.getChatId();
    }
}
