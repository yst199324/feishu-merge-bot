package com.yiyu.mergebot.feishu;

import com.yiyu.mergebot.config.FeishuProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 按项目路径前缀决定卡片 @ 谁、发到哪个群。
 *
 * 这组测试钉住几件容易改坏的事：
 *  1. 是「完整路径前缀」匹配，不是字符串包含——1998java 不能误伤 1998java-old；
 *  2. 多规则命中取并集且同一个人只 @ 一次，否则一个人会在群里收到两条提醒；
 *  3. 没命中、或命中但没配人时必须是普通卡片，不能自作主张 @所有人。
 */
class MentionResolverTest {

    private FeishuProperties props() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998-web/", "ou_web_lead", "ou_shared");
        addRule(props, "1998java/", "ou_java_lead", " ou_shared ");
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

        assertEquals("", tags, "没命中就发普通卡片，不能 @所有人，也不能拿 1998java 的规则硬套");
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
    @DisplayName("没命中任何前缀：只发普通卡片，不再 @所有人")
    void unmatchedPrefixSendsPlainCard() {
        assertEquals("", new MentionResolver(props()).atTags("other-group/demo"));
    }

    @Test
    @DisplayName("命中前缀但没配成员（或只配了群）：只发普通卡片")
    void matchedWithoutPeopleSendsPlainCard() {
        FeishuProperties props = new FeishuProperties();
        FeishuProperties.MentionRule rule = new FeishuProperties.MentionRule();
        rule.setPrefix("1998-web/");
        rule.setChatId("oc_web");
        props.getMentionRules().add(rule);

        assertEquals("", new MentionResolver(props).atTags("1998-web/pcWeb"));
        assertEquals("oc_web", new MentionResolver(props).chatIdFor("1998-web/pcWeb"),
                "没配 people 不能影响这条规则的群路由");
    }

    @Test
    @DisplayName("配置里显式写 all 才 @所有人，不套引号")
    void allInRule() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "all");

        assertEquals("<at id=all></at>", new MentionResolver(props).atTags("1998java/user_center"));
    }

    @Test
    @DisplayName("空规则配置不报错，一律是普通卡片")
    void emptyRules() {
        assertEquals("", new MentionResolver(new FeishuProperties()).atTags("1998java/user_center"));
        assertEquals("", new MentionResolver(props()).atTags(null), "空路径算未命中，发普通卡片");
    }

    @Test
    @DisplayName("配置里写飞书显示名也能 @ 到人：运行时按群成员名单换成 open_id")
    void displayNameResolvedToOpenId() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "张三");
        FeishuMessageService service = Mockito.mock(FeishuMessageService.class);
        Mockito.when(service.openIdsByName("张三", null))
                .thenReturn(Collections.singletonList("ou_zhangsan"));

        assertEquals("<at id=\"ou_zhangsan\"></at>",
                new MentionResolver(props, service).atTags("1998java/user_center"));
    }

    @Test
    @DisplayName("群里有人重名时两个都 @，不替用户猜该提醒哪一个")
    void duplicateNamesAllMentioned() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "张三");
        FeishuMessageService service = Mockito.mock(FeishuMessageService.class);
        Mockito.when(service.openIdsByName("张三", null))
                .thenReturn(Arrays.asList("ou_zhangsan_1", "ou_zhangsan_2"));

        String tags = new MentionResolver(props, service).atTags("1998java/user_center");

        assertTrue(tags.contains("ou_zhangsan_1"));
        assertTrue(tags.contains("ou_zhangsan_2"));
    }

    @Test
    @DisplayName("群里找不到这个名字就跳过，卡片照常发，也不影响别的规则")
    void unknownDisplayNameSkipped() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "查无此人");
        FeishuMessageService service = Mockito.mock(FeishuMessageService.class);

        assertEquals("", new MentionResolver(props, service).atTags("1998java/user_center"));
    }

    @Test
    @DisplayName("群路由：命中的规则用规则里的 chat-id，没命中用默认审批群")
    void chatRouting() {
        FeishuProperties props = props();
        props.setChatId("oc_default");
        props.getMentionRules().get(0).setChatId("oc_web");
        props.getMentionRules().get(1).setChatId("oc_java");
        MentionResolver resolver = new MentionResolver(props);

        assertEquals("oc_web", resolver.chatIdFor("1998-web/pcWeb"));
        assertEquals("oc_java", resolver.chatIdFor("1998java/user_center"));
        assertEquals("oc_default", resolver.chatIdFor("other-group/demo"));
    }

    @Test
    @DisplayName("群路由：多条规则命中时第一条配了 chat-id 的赢，没配的继续往后找")
    void chatRoutingFirstConfiguredWins() {
        FeishuProperties props = new FeishuProperties();
        props.setChatId("oc_default");
        addRule(props, "1998java", "ou_a");           // 命中但没配 chat-id
        FeishuProperties.MentionRule specific = new FeishuProperties.MentionRule();
        specific.setPrefix("1998java/user_center");
        specific.setChatId("oc_specific");
        props.getMentionRules().add(specific);
        MentionResolver resolver = new MentionResolver(props);

        assertEquals("oc_specific", resolver.chatIdFor("1998java/user_center"),
                "前一条没配 chat-id 时应该继续用后一条，而不是直接回落默认群");
        props.getMentionRules().get(0).setChatId("oc_broad");
        assertEquals("oc_broad", resolver.chatIdFor("1998java/user_center"),
                "两条都配了就按配置顺序，第一条优先");
    }

    @Test
    @DisplayName("按目标群解析显示名：同一个名字在不同群里换成各自的 open_id")
    void displayNameResolvedInTargetChat() {
        FeishuProperties props = new FeishuProperties();
        addRule(props, "1998java/", "张三");
        FeishuMessageService service = Mockito.mock(FeishuMessageService.class);
        Mockito.when(service.openIdsByName("张三", "oc_java"))
                .thenReturn(Collections.singletonList("ou_java_zhangsan"));
        Mockito.when(service.openIdsByName("张三", "oc_web"))
                .thenReturn(Collections.singletonList("ou_web_zhangsan"));

        assertEquals("<at id=\"ou_java_zhangsan\"></at>",
                new MentionResolver(props, service).atTags("1998java/user_center", "oc_java"));
        assertEquals("<at id=\"ou_web_zhangsan\"></at>",
                new MentionResolver(props, service).atTags("1998java/user_center", "oc_web"));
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
