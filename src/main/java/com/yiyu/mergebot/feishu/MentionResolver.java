package com.yiyu.mergebot.feishu;

import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.config.FeishuProperties.MentionRule;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 根据仓库完整路径算出这张卡片要 @ 谁、发到哪个群。
 *
 * 只负责卡片展示和投递目标的推导，不碰权限校验、不碰云效调用：
 * 前缀没配上、或配上但没配人，就只发一张不带 @ 的普通卡片；配上就 @ 规则里的人。
 * 多个规则同时命中时取并集并去重，所以「一个人配在多个前缀里」不会让同一个人被 @ 两次。
 */
@Slf4j
@Component
public class MentionResolver {

    private final FeishuProperties props;
    private final FeishuMessageService messageService;

    /** 单元测试用：没有群成员服务时，配置里只能写 open_id */
    public MentionResolver(FeishuProperties props) {
        this(props, null);
    }

    @Autowired
    public MentionResolver(FeishuProperties props, FeishuMessageService messageService) {
        this.props = props;
        this.messageService = messageService;
    }

    /**
     * 这张卡片发到哪个群。
     *
     * 取「第一条命中且配了 chat-id 的规则」，没有就回落到默认审批群。
     * 顺序即优先级：把更具体的规则写在前面，避免被宽前缀抢先。
     */
    public String chatIdFor(String repoPath) {
        for (MentionRule rule : matchedRules(repoPath)) {
            String chatId = trim(rule.getChatId());
            if (!chatId.isEmpty()) {
                return chatId;
            }
        }
        return props.getChatId();
    }

    /**
     * 按路径前缀命中的全部规则，顺序与配置一致。
     *
     * 抽出来给群路由和 @ 人共用，保证「决定发哪个群」和「决定 @ 谁」用的是同一套匹配口径。
     */
    public List<MentionRule> matchedRules(String repoPath) {
        List<MentionRule> matched = new ArrayList<>();
        List<MentionRule> rules = props.getMentionRules();
        if (rules == null) {
            return matched;
        }
        String path = trim(repoPath);
        for (MentionRule rule : rules) {
            if (rule == null) {
                continue;
            }
            String prefix = normalizePrefix(rule.getPrefix());
            if (!prefix.isEmpty() && matched(path, prefix)) {
                matched.add(rule);
            }
        }
        return matched;
    }

    /**
     * @param repoPath 仓库完整路径，形如 1998java/user_center
     * @return 卡片富文本可以直接用的 at 标签串；不需要 @ 人时返回空串
     *
     * 不传群时按**项目路由结果**解析显示名，不回落到默认群：
     * 能算出项目就应该用项目对应的群，否则配在前端群的人会换不到 open_id、@ 直接消失。
     */
    public String atTags(String repoPath) {
        return atTags(repoPath, chatIdFor(repoPath));
    }

    /**
     * @param chatId 卡片将发到的群。传了就用这个群的成员名单解析配置里的显示名，
     *               不传才用默认审批群（自检、演示卡走这条）。
     */
    public String atTags(String repoPath, String chatId) {
        List<MentionRule> matched = matchedRules(repoPath);
        Set<String> ids = new LinkedHashSet<>();
        for (MentionRule rule : matched) {
            List<String> people = rule.getPeople();
            if (people == null) {
                continue;
            }
            for (String person : people) {
                ids.addAll(resolveIds(person, chatId));
            }
        }

        // 没命中任何规则、或命中的规则里没配人（含名字解析不到），一律返回空串，
        // 卡片照常发，只是不 @ 任何人。不再自动 @所有人：
        // 群里限制「仅管理员可 @所有人」时那种卡片会直接发不出去，而且会误扰全体成员。
        if (ids.isEmpty()) {
            log.debug("仓库 {} 没有可 @ 的人，本次发普通卡片", repoPath);
        }
        return join(ids);
    }

    /**
     * 配置项既可以是 open_id（ou_ 开头），也可以是飞书群里的显示名。
     *
     * 卡片 @ 人只认 open_id，名字要在发卡时换成 open_id：
     * 飞书「按名字搜索用户」接口只能用用户身份调用，机器人没有用户身份，
     * 所以走群成员列表（拉权限时已经在用同一份缓存），不额外要权限、不多调接口。
     *
     * 群里同名的人返回多个 id，全部 @——不替用户猜该 @ 哪一个。
     */
    private List<String> resolveIds(String person, String chatId) {
        String value = trim(person);
        if (value.isEmpty()) {
            return Collections.emptyList();
        }
        if ("all".equalsIgnoreCase(value) || value.startsWith("ou_")) {
            return Collections.singletonList(value);
        }
        if (messageService == null) {
            return Collections.emptyList();
        }
        List<String> found = messageService.openIdsByName(value, chatId);
        if (found == null || found.isEmpty()) {
            log.warn("规则里写的成员名「{}」在群里找不到对应的 open_id，本次跳过 @", value);
            return Collections.emptyList();
        }
        return found;
    }

    /** 规则里写 "1998-web/" 或 "1998-web" 都行，统一去掉尾部斜杠再比 */
    private String normalizePrefix(String prefix) {
        String p = trim(prefix);
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    /**
     * 按「完整路径前缀」匹配，不是字符串包含：
     * 1998java 命中 1998java/user_center，但不命中 1998java-old/user_center。
     */
    private boolean matched(String path, String prefix) {
        if (path.isEmpty()) {
            return false;
        }
        // Locale.ROOT：避免土耳其语环境下 I 被转成无点的 ı，导致大写前缀匹配不上
        String lowerPath = path.toLowerCase(Locale.ROOT);
        String lowerPrefix = prefix.toLowerCase(Locale.ROOT);
        return lowerPath.equals(lowerPrefix) || lowerPath.startsWith(lowerPrefix + "/");
    }

    private String join(Set<String> ids) {
        if (ids.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            if ("all".equalsIgnoreCase(id)) {
                sb.append("<at id=all></at>");
            } else {
                sb.append("<at id=\"").append(id).append("\"></at>");
            }
        }
        return sb.toString();
    }

    private String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
