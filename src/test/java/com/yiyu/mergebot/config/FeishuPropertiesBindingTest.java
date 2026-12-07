package com.yiyu.mergebot.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 配置模板里的 mention-rules 必须真的能绑定到 FeishuProperties。
 *
 * 这组键带斜杠、带短横线（"1998-web/"），只靠肉眼看 yml 看不出 Spring 会不会解析歪；
 * 一旦绑不上，线上表现就是「规则配了等于没配，所有仓库都 @所有人」，很难从日志反推。
 */
class FeishuPropertiesBindingTest {

    @Test
    @DisplayName("application.yml 里的前缀规则能绑定成 Map<前缀, 人名列表>")
    void bindsMentionRulesFromTemplate() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application.yml", new ClassPathResource("application.yml"));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));

        FeishuProperties props = binder.bind("feishu", Bindable.of(FeishuProperties.class)).get();

        assertEquals(2, props.getMentionRules().size());
        assertEquals("1998-web/", props.getMentionRules().get(0).getPrefix(),
                "前缀里的斜杠必须原样保留，不能被 Spring 当成属性名分隔符吃掉");
        assertEquals(Arrays.asList("XXX"), props.getMentionRules().get(0).getPeople());
        assertEquals("1998java/", props.getMentionRules().get(1).getPrefix());
        assertEquals(Arrays.asList("YYY", "ZZ"), props.getMentionRules().get(1).getPeople());
        assertEquals("oc_这里填前端群会话ID", props.getMentionRules().get(0).getChatId(),
                "chat-id 必须能绑定，否则群路由静默失效、所有卡片还发默认群");
        assertEquals("oc_这里填后端群会话ID", props.getMentionRules().get(1).getChatId());
    }
}
