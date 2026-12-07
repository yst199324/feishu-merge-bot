package com.yiyu.mergebot.feishu;

import com.yiyu.mergebot.config.FeishuProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 根据仓库完整路径算出这张卡片要 @ 谁。
 *
 * 只负责生成飞书卡片的 at 标签，不碰权限校验、不碰云效调用：
 * 前缀没配上就按配置 @所有人，配上就 @ 规则里的人。多个规则同时命中时取并集并去重，
 * 所以「一个人配在多个前缀里」不会让同一个人被 @ 两次。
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
     * @param repoPath 仓库完整路径，形如 1998java/user_center
     * @return 卡片富文本可以直接用的 at 标签串；不需要 @ 人时返回空串
     */
    public String atTags(String repoPath) {
        List<FeishuProperties.MentionRule> rules = props.getMentionRules();
        Set<String> ids = new LinkedHashSet<>();
        boolean matched = false;

        if (rules != null) {
            String path = trim(repoPath);
            for (FeishuProperties.MentionRule rule : rules) {
                if (rule == null) {
                    continue;
                }
                String prefix = normalizePrefix(rule.getPrefix());
                if (prefix.isEmpty() || !matched(path, prefix)) {
                    continue;
                }
                matched = true;
                List<String> people = rule.getPeople();
                if (people == null) {
                    continue;
                }
                for (String person : people) {
                    ids.addAll(resolveIds(person));
                }
            }
        }

        if (!matched) {
            if (props.isMentionFallbackAll()) {
                log.debug("仓库 {} 未命中任何 @ 规则，本次 @所有人", repoPath);
                return "<at id=all></at>";
            }
            return "";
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
    private List<String> resolveIds(String person) {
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
        List<String> found = messageService.openIdsByName(value);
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
