package com.yiyu.mergebot.check;

import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.config.PollProperties;
import com.yiyu.mergebot.config.YunxiaoProperties;
import com.yiyu.mergebot.feishu.CardFactory;
import com.yiyu.mergebot.feishu.FeishuMessageService;
import com.yiyu.mergebot.feishu.FeishuSender;
import com.yiyu.mergebot.feishu.FeishuWsRunner;
import com.yiyu.mergebot.support.WebhookDebugStore;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 只回答一件事：四个检查组能不能被 Spring 装配起来。
 *
 * 它们是包级私有类，靠 {@code @Component} 注册，构造器参数上有 {@code @Value}。
 * 这类问题（扫描不到、占位符解析不了、条件注解写错）用 {@code new} 写单元测试
 * 永远发现不了，只会在服务启动时炸。所以单独用最小上下文把装配链路跑一遍。
 */
class SelfCheckWiringTest {

    private ApplicationContextRunner runner(String testEndpoints) {
        return new ApplicationContextRunner()
                .withPropertyValues(
                        "mergebot.test-endpoints=" + testEndpoints,
                        "mergebot.internal-endpoint-enabled=false",
                        "server.port=18080",
                        "server.address=")
                // @Value 占位符要有解析器，否则 server.port 会原样注入 "${server.port:8080}"
                .withBean(PropertySourcesPlaceholderConfigurer.class)
                .withBean(YunxiaoProperties.class)
                .withBean(FeishuProperties.class)
                .withBean(PollProperties.class)
                .withBean(WebhookDebugStore.class)
                // FeishuSender 在 feishu 包，不在本测试的扫描范围，手动提供
                .withBean(FeishuSender.class, () -> mock(FeishuSender.class))
                .withBean(YunxiaoClient.class, () -> mock(YunxiaoClient.class))
                .withBean(FeishuMessageService.class, () -> mock(FeishuMessageService.class))
                .withBean(FeishuWsRunner.class, () -> mock(FeishuWsRunner.class))
                .withBean(CardFactory.class, CardFactory::new)
                // 走真实的包扫描，和生产启动同一条路径：
                // 只把类塞给 withUserConfiguration 验证不到"扫描器认不认包级私有类"
                .withUserConfiguration(CheckPackageScan.class);
    }

    @Configuration(proxyBeanMethods = false)
    @ComponentScan(basePackages = "com.yiyu.mergebot.check")
    static class CheckPackageScan {
    }

    @Test
    @DisplayName("开关打开：四个检查组各自成 Bean，自检服务只靠它们就能装配")
    void wiresWhenEnabled() {
        runner("true").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(ConfigCheck.class);
            assertThat(ctx).hasSingleBean(YunxiaoCheck.class);
            assertThat(ctx).hasSingleBean(FeishuCheck.class);
            assertThat(ctx).hasSingleBean(RuntimeCheck.class);
            assertThat(ctx).hasSingleBean(SelfCheckService.class);
        });
    }

    @Test
    @DisplayName("开关关闭：整组自检组件都不注册，不会留下半套 Bean")
    void absentWhenDisabled() {
        runner("false").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(SelfCheckService.class);
            assertThat(ctx).doesNotHaveBean(ConfigCheck.class);
            assertThat(ctx).doesNotHaveBean(RuntimeCheck.class);
        });
    }
}
