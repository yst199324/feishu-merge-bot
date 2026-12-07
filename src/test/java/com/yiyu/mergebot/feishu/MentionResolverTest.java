package com.yiyu.mergebot.feishu;

import com.yiyu.mergebot.config.FeishuProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 按项目路径前缀决定卡片 @ 谁。
 *
 * 这组测试钉住两件容易改坏的事：
 *  1. 是「完整路径前缀」匹配，不是字符串包含——1998java 不能误伤 1998java-old；
 *  2. 多规则命中取并集且同一个人只 @ 一次，否则一个人会在群里收到两条提醒。
 */
class MentionResolverTest {

    private FeishuProperties props() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998-web/", "ou_web_lead", "ou_shared");
        addRule(props, "1998java/", "ou_java_lead", " ou_shared ");
        props.setMentionFallbackAll(true);
        return props;
    }

    private void addRule(FeishuProperties props, String prefix, String... people) {
        FeishuProperties.MentionRule rule = new FeishuProperties.MentionRule();
        rule.setPrefix(prefix);
        rule.setPeople(Arrays.asList(people));
        props.getMentionRules().add(rule);
    }

    @Test
    @DisplayName("命中前缀：生成卡片专用的 at 标签，一个人只出现一次")
    void matchedPrefix() {
        String tags = new MentionResolver(props()).atTags("1998java/user_center");

        assertEquals("<at id=\"ou_java_lead\"></at> <at id=\"ou_shared\"></at>", tags);
    }

    @Test
    @DisplayName("规则带不带尾部斜杠都一样，大小写也不敏感")
    void prefixNormalized() {
        FeishuProperties props = props();
        props.getMentionRules().clear();
        addRule(props, "1998-WEB", "ou_web_lead");

        assertEquals("<at id=\"ou_web_lead\"></at>",
                new MentionResolver(props).atTags("1998-web/pcWeb"));
    }

    @Test
    @DisplayName("完整路径前缀，不误伤名字很像的另一个代码组")
    void doesNotMatchSimilarPrefix() {
        String tags = new MentionResolver(props()).atTags("1998java-old/user_center");

        assertEquals("<at id=all></at>", tags, "没命中就应该走 @所有人，不能拿 1998java 的规则硬套");
    }

    @Test
    @DisplayName("多条规则同时命中时合并两组人，顺序稳定、去重")
    void unionOfRules() {
        FeishuProperties props = props();
        addRule(props, "1998java/user_center", "ou_owner");

        String tags = new MentionResolver(props).atTags("1998java/user_center");

        assertTrue(tags.contains("ou_java_lead"));
        assertTrue(tags.contains("ou_shared"));
        assertTrue(tags.contains("ou_owner"));
        assertEquals(1, count(tags, "ou_shared"), "同一个人不能被 @ 两次");
    }

    @Test
    @DisplayName("未命中且打开开关时 @所有人；关掉开关则什么都不 @")
    void fallbackAll() {
        assertTrue(new MentionResolver(props()).atTags("other-group/demo").contains("<at id=all></at>"));

        FeishuProperties noFallback = props();
        noFallback.setMentionFallbackAll(false);
        assertEquals("", new MentionResolver(noFallback).atTags("other-group/demo"));
    }

    @Test
    @DisplayName("配置里写 all 也按 @所有人 生成，不套引号")
    void allInRule() {
        FeishuProperties props = props();
        props.getMentionRules().clear();
        addRule(props, "1998java/", "all");

        assertEquals("<at id=all></at>", new MentionResolver(props).atTags("1998java/user_center"));
    }

    @Test
    @DisplayName("空规则配置不报错，按未命中处理")
    void emptyRules() {
        FeishuProperties props = new FeishuProperties();
        props.setMentionFallbackAll(false);

        assertEquals("", new MentionResolver(props).atTags("1998java/user_center"));
        assertFalse(new MentionResolver(props()).atTags(null).isEmpty(), "空路径算未命中，走 @所有人");
    }

    @Test
    @DisplayName("配置里写飞书显示名也能 @ 到人：运行时按群成员名单换成 open_id")
    void displayNameResolvedToOpenId() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "张三");
        props.setMentionFallbackAll(false);
        FeishuMessageService service = Mockito.mock(FeishuMessageService.class);
        Mockito.when(service.openIdsByName("张三")).thenReturn(Collections.singletonList("ou_zhangsan"));

        assertEquals("<at id=\"ou_zhangsan\"></at>",
                new MentionResolver(props, service).atTags("1998java/user_center"));
    }

    @Test
    @DisplayName("群里有人重名时两个都 @，不替用户猜该提醒哪一个")
    void duplicateNamesAllMentioned() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "张三");
        props.setMentionFallbackAll(false);
        FeishuMessageService service = Mockito.mock(FeishuMessageService.class);
        Mockito.when(service.openIdsByName("张三"))
                .thenReturn(Arrays.asList("ou_zhangsan_1", "ou_zhangsan_2"));

        String tags = new MentionResolver(props, service).atTags("1998java/user_center");

        assertTrue(tags.contains("ou_zhangsan_1"));
        assertTrue(tags.contains("ou_zhangsan_2"));
    }

    @Test
    @DisplayName("群里找不到这个名字就跳过，不 @ 错人，也不影响别的规则")
    void unknownDisplayNameSkipped() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "查无此人");
        props.setMentionFallbackAll(false);
        FeishuMessageService service = Mockito.mock(FeishuMessageService.class);

        assertEquals("", new MentionResolver(props, service).atTags("1998java/user_center"));
    }

    private int count(String text, String part) {
        int n = 0;
        int from = 0;
        while ((from = text.indexOf(part, from)) >= 0) {
            n++;
            from += part.length();
        }
        return n;
    }
}
