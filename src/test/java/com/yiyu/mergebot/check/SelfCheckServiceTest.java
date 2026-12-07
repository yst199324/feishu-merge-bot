package com.yiyu.mergebot.check;

import com.lark.oapi.service.im.v1.model.ListChat;
import com.lark.oapi.service.im.v1.model.ListChatResp;
import com.lark.oapi.service.im.v1.model.ListChatRespBody;
import com.yiyu.mergebot.check.SelfCheckReport.Level;
import com.yiyu.mergebot.check.SelfCheckReport.Result;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.config.PollProperties;
import com.yiyu.mergebot.config.YunxiaoProperties;
import com.yiyu.mergebot.feishu.CardFactory;
import com.yiyu.mergebot.feishu.ChatProbe;
import com.yiyu.mergebot.feishu.FeishuMessageService;
import com.yiyu.mergebot.feishu.FeishuSender;
import com.yiyu.mergebot.feishu.FeishuWsRunner;
import com.yiyu.mergebot.feishu.UserNameDiagnosis;
import com.yiyu.mergebot.support.WebhookDebugStore;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import com.yiyu.mergebot.yunxiao.YunxiaoException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.File;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 自检接口的测试。
 *
 * 守的是两件事：
 *  1. **报错要指对方向**。401（令牌过期）和 403（权限缺项）在云效那边都是"调不通"，
 *     但人要去改的地方完全不同；230002 和 99991672 在飞书那边也是。翻译错了，
 *     自检就只是把错误码换了个地方显示。
 *  2. **自检自己不能把服务搞挂**。所有外部调用都失败时，仍然要返回一份完整报告。
 */
class SelfCheckServiceTest {

    private static final String CHAT_ID = "oc_test_chat";
    private static final String TOKEN = "pt_1234567890abcdef";

    private YunxiaoClient yunxiao;
    private YunxiaoProperties yunxiaoProps;
    private FeishuProperties feishuProps;
    private PollProperties pollProps;
    private FeishuMessageService messageService;
    private FeishuSender sender;
    private FeishuWsRunner wsRunner;
    private WebhookDebugStore debugStore;
    private SelfCheckService service;

    @BeforeEach
    void setUp() throws Exception {
        yunxiao = mock(YunxiaoClient.class);
        messageService = mock(FeishuMessageService.class);
        sender = mock(FeishuSender.class);
        when(sender.sendCard(anyString(), anyString())).thenReturn("om_selfcheck");
        wsRunner = mock(FeishuWsRunner.class);
        debugStore = new WebhookDebugStore();

        yunxiaoProps = new YunxiaoProperties();
        yunxiaoProps.setToken(TOKEN);
        yunxiaoProps.setOrgId("1234567890abcdef12345678");
        yunxiaoProps.setWebhookToken("mrb-test");

        feishuProps = new FeishuProperties();
        feishuProps.setAppId("cli_test");
        feishuProps.setAppSecret("secret_test");
        feishuProps.setChatId(CHAT_ID);
        feishuProps.setAllowGroupMembers(true);

        pollProps = new PollProperties();

        // 默认全部正常，各用例只改自己关心的那一项
        when(yunxiao.listRepositories(anyString())).thenReturn(Collections.emptyList());
        when(messageService.listChats()).thenReturn(listChatResp(CHAT_ID));
        when(messageService.chatProfile(CHAT_ID)).thenReturn(healthyProbe(null));
        when(wsRunner.isConnected()).thenReturn(true);

        service = newService(false, "18123");
    }

    /** 四个检查组各自独立，测试里照生产的方式拼起来，只暴露会影响结论的两个参数 */
    private SelfCheckService newService(boolean internalEndpointEnabled, String port) {
        return new SelfCheckService(
                new ConfigCheck(yunxiaoProps, feishuProps, pollProps, internalEndpointEnabled),
                new YunxiaoCheck(yunxiao, yunxiaoProps, pollProps),
                new FeishuCheck(messageService, sender, wsRunner, feishuProps, new CardFactory()),
                new RuntimeCheck(port, "", debugStore));
    }

    @Test
    @DisplayName("配置齐全时没有需要修的项")
    void allGood() {
        SelfCheckReport report = service.run(false);

        assertEquals(0, report.getCounts().getFail(), "不该有 FAIL：" + service.render(report));
        assertEquals(4, report.getGroups().size());
        assertNotNull(report.getSummary());
    }

    @Test
    @DisplayName("app-secret 还是占位值时，明确说缺哪一项")
    void missingSecret() {
        feishuProps.setAppSecret("在这里粘贴 App Secret");

        SelfCheckReport report = service.run(false);

        Result item = find(report, "必填配置项");
        assertEquals(Level.FAIL, item.getLevel());
        assertTrue(item.getDetail().contains("app-secret"), item.getDetail());
        assertTrue(item.getFix().contains("application.yml"), item.getFix());
    }

    @Test
    @DisplayName("云效 401 指到「令牌过期」，不是权限")
    void yunxiao401() {
        // 自检现在按异常带的 HTTP 状态码判定（不再去 message 里找 "HTTP 401"），
        // 所以这里要造一个真的 401：类别 AUTH + 状态码 401
        when(yunxiao.listRepositories(anyString()))
                .thenThrow(new YunxiaoException(YunxiaoException.Kind.AUTH, 401,
                        "云效接口失败 HTTP 401，{\"error\":\"invalid token\"}", null));

        Result item = find(service.run(false), "令牌有效、能读代码库");

        assertEquals(Level.FAIL, item.getLevel());
        assertTrue(item.getDetail().contains("401"), item.getDetail());
        assertTrue(item.getFix().contains("7 天"), item.getFix());
        assertFalse(item.getFix().contains("代码仓库"), "401 不该让人去改权限");
    }

    @Test
    @DisplayName("云效 403 指到「令牌缺权限」，不是令牌过期")
    void yunxiao403() {
        when(yunxiao.listRepositories(anyString()))
                .thenThrow(new YunxiaoException(YunxiaoException.Kind.AUTH, 403,
                        "云效接口失败 HTTP 403，Current token has no permission", null));

        Result item = find(service.run(false), "令牌有效、能读代码库");

        assertEquals(Level.FAIL, item.getLevel());
        assertTrue(item.getFix().contains("代码仓库"), item.getFix());
        assertFalse(item.getFix().contains("7 天"), "403 不该让人去重新生成令牌");
    }

    @Test
    @DisplayName("机器人不在群里（230002）让人去群设置加机器人")
    void botNotInChat() {
        ChatProbe probe = new ChatProbe();
        probe.setChatOk(false);
        probe.setChatErrorCode(230002);
        probe.setChatErrorMsg("Bot/User can NOT be out of the chat");
        when(messageService.chatProfile(CHAT_ID)).thenReturn(probe);

        Result item = find(service.run(false), "审批群可访问");

        assertEquals(Level.FAIL, item.getLevel());
        assertTrue(item.getDetail().contains("230002"), item.getDetail());
        assertTrue(item.getFix().contains("群机器人"), item.getFix());
    }

    @Test
    @DisplayName("群访问不了时，后面两项标跳过而不是全红")
    void skipWhenChatFails() {
        ChatProbe probe = new ChatProbe();
        probe.setChatOk(false);
        probe.setChatErrorCode(230002);
        when(messageService.chatProfile(CHAT_ID)).thenReturn(probe);

        SelfCheckReport report = service.run(false);

        assertEquals(Level.SKIP, find(report, "能查群成员").getLevel());
        assertEquals(Level.SKIP, find(report, "能换出人名").getLevel());
        assertEquals(Level.SKIP, find(report, "能发消息").getLevel());
    }

    @Test
    @DisplayName("群里只有机器人时，通讯录那项跳过，不报错")
    void noHumanMember() {
        when(messageService.chatProfile(CHAT_ID)).thenReturn(healthyProbe(null));

        assertEquals(Level.SKIP, find(service.run(false), "能换出人名").getLevel());
    }

    @Test
    @DisplayName("群里有真人时自动拿去验通讯录，不需要调用方传 openId")
    void useMemberToProbeContact() {
        when(messageService.chatProfile(CHAT_ID)).thenReturn(healthyProbe("ou_sample"));
        UserNameDiagnosis diagnosis = new UserNameDiagnosis();
        diagnosis.setOpenId("ou_sample");
        diagnosis.setSuccess(true);
        diagnosis.setName("张三");
        when(messageService.diagnoseUserName("ou_sample")).thenReturn(diagnosis);

        Result item = find(service.run(false), "能换出人名");

        assertEquals(Level.PASS, item.getLevel());
        assertTrue(item.getDetail().contains("张三"), item.getDetail());
        verify(messageService).diagnoseUserName("ou_sample");
    }

    @Test
    @DisplayName("默认发卡片；card=false 时一张都不发")
    void sendCardSwitch() {
        service.run(true);
        verify(sender, times(1)).sendCard(eq(CHAT_ID), anyString());

        service.run(false);
        // 仍然是 1 次，第二次没发
        verify(sender, times(1)).sendCard(eq(CHAT_ID), anyString());
    }

    @Test
    @DisplayName("外部接口全挂时，自检仍然返回完整报告，不抛异常")
    void everythingBroken() throws Exception {
        when(yunxiao.listRepositories(anyString())).thenThrow(new RuntimeException("网络不通"));
        when(messageService.listChats()).thenThrow(new IllegalStateException("code=10014 msg=bad secret"));
        when(messageService.chatProfile(CHAT_ID)).thenThrow(new RuntimeException("也挂了"));
        when(wsRunner.isConnected()).thenReturn(false);

        SelfCheckReport report = service.run(false);

        assertEquals(4, report.getGroups().size());
        assertTrue(report.getCounts().getFail() > 0);
        assertTrue(service.render(report).contains("最先要修"));
    }

    @Test
    @DisplayName("报告里不出现完整令牌")
    void noSecretInReport() {
        String text = service.render(service.run(false));

        assertFalse(text.contains(TOKEN), "令牌不该被原样打印");
        verify(sender, never()).sendCard(anyString(), anyString());
    }

    @Test
    @DisplayName("纯文本报告包含分组名和四项统计")
    void renderText() {
        String text = service.render(service.run(false));

        assertTrue(text.contains("【一、配置文件】"), text);
        assertTrue(text.contains("【四、运行环境】"), text);
        assertTrue(text.contains("共 "), text);
    }

    @Test
    @DisplayName("照抄配置模板不改，必须报「缺哪一项」，不能显示配置已就绪")
    void templatePlaceholders() {
        // 这六个值就是从 deploy/application.yml.example 原样复制过来的。
        // 之前只认 "在这里" 和 "xxxx"，这六个全被判成"已填"，
        // 于是第一项说配置齐全、第六项说令牌过期，自相矛盾。
        yunxiaoProps.setToken("pt_你的令牌");
        yunxiaoProps.setOrgId("你的组织ID");
        yunxiaoProps.setWebhookToken("自己定一个随机字符串");
        feishuProps.setAppId("cli_你的应用ID");
        feishuProps.setAppSecret("你的 App Secret");
        feishuProps.setChatId("oc_审批群ID");

        SelfCheckReport report = service.run(false);

        Result required = find(report, "必填配置项");
        assertEquals(Level.FAIL, required.getLevel(), required.getDetail());
        assertTrue(required.getDetail().contains("云效令牌"), required.getDetail());
        assertTrue(required.getDetail().contains("审批群 chat-id"), required.getDetail());
        // 组织 ID 同样不能显示通过
        assertNotEquals(Level.PASS, find(report, "云效组织 ID").getLevel());
        // 触发方式也不该说"Webhook 就绪"
        assertEquals(Level.FAIL, find(report, "触发方式").getLevel());
    }

    @Test
    @DisplayName("没有必须修的项时不能说「最先要修」，否则等于每天发一份假待办")
    void noFakeTodo() {
        SelfCheckReport report = service.run(false);
        String text = service.render(report);

        // 默认场景下写权限、最近一次推送都是「待确认」，但没有任何 FAIL
        assertEquals(0, report.getCounts().getFail());
        assertFalse(text.contains("最先要修"), text);
        assertTrue(text.contains("没有必须修的项"), text);
    }

    @Test
    @DisplayName("自检卡走 CardFactory，和业务卡是同一套 2.0 结构")
    void selfCheckCardUsesCardFactory() {
        ArgumentCaptor<String> card = ArgumentCaptor.forClass(String.class);

        service.run(true);

        verify(sender).sendCard(eq(CHAT_ID), card.capture());
        String json = card.getValue();
        // 1.0 结构是顶层 elements，2.0 是 body.elements。这里必须是后者，
        // 否则飞书收紧 1.0 时会出现"业务卡正常、自检卡发不出去"
        assertTrue(json.contains("\"body\""), json);
        assertTrue(json.contains("自检"), json);
    }

    @Test
    @DisplayName("java -jar 启动时按 classpath 认出自己的 jar，不靠执行目录")
    void jarFromClasspathWhenLaunchedByJar() throws Exception {
        // start.sh 是 java -jar merge-bot.jar，此时 classpath 恰好只有这一项
        File jar = File.createTempFile("merge-bot", ".jar");
        jar.deleteOnExit();

        assertEquals(jar.getAbsoluteFile(),
                RuntimeCheck.jarFromClasspath(jar.getAbsolutePath()));
    }

    @Test
    @DisplayName("IDE / java -cp 启动时 classpath 里混着依赖，不能瞎认一个 jar")
    void jarFromClasspathIgnoresMixedClasspath() throws Exception {
        File jar = File.createTempFile("merge-bot", ".jar");
        jar.deleteOnExit();
        String sep = File.pathSeparator;

        // 依赖 jar + 自己的 jar：认错就会把依赖所在目录当成部署目录
        assertNull(RuntimeCheck.jarFromClasspath(jar.getAbsolutePath() + sep + "/tmp/dep.jar"));
        // 纯 class 目录（IDE 常态）
        assertNull(RuntimeCheck.jarFromClasspath(
                "/work/target/classes" + sep + jar.getAbsolutePath()));
        // 空的
        assertNull(RuntimeCheck.jarFromClasspath(""));
        assertNull(RuntimeCheck.jarFromClasspath(null));
    }

    @Test
    @DisplayName("内部入口关着：只给警告并写清怎么打开，不能报失败——默认形态下关着是对的")
    void internalEndpointOffIsWarning() {
        Result item = find(service.run(false), "内部入口开关");

        assertEquals(Level.WARN, item.getLevel(), "默认形态下关着是对的，报失败会天天误报");
        assertTrue(item.getDetail().contains("INTERNAL_ENDPOINT=true"), item.getDetail());
        // 手册按编号说话（"看第 21 项"），插到中间会让已有编号全部错位
        assertEquals("21", item.getNo(), "这一项必须留在最后，编号 21");
    }

    @Test
    @DisplayName("多群：默认群和规则群都单独检查，标题带上来源，不会只看默认群")
    void checksEveryConfiguredChat() throws Exception {
        FeishuProperties.MentionRule rule = new FeishuProperties.MentionRule();
        rule.setPrefix("1998java/");
        rule.setChatId("oc_java");
        feishuProps.setMentionRules(Collections.singletonList(rule));

        when(messageService.chatProfile("oc_java")).thenReturn(healthyProbe(null));
        when(messageService.listChats()).thenReturn(listChatResp(CHAT_ID, "oc_java"));

        SelfCheckReport report = service.run(false);

        assertNotNull(find(report, "审批群可访问 · 默认群"));
        assertNotNull(find(report, "审批群可访问 · 1998java/"));
        assertTrue(find(report, "应用凭证、能列群").getDetail().contains("2 个群都在"),
                find(report, "应用凭证、能列群").getDetail());
    }

    @Test
    @DisplayName("规则群机器人没进群：必须报出来，不能因为默认群正常就全绿")
    void badRuleChatIsReported() throws Exception {
        FeishuProperties.MentionRule rule = new FeishuProperties.MentionRule();
        rule.setPrefix("1998-web/");
        rule.setChatId("oc_web_typo");
        feishuProps.setMentionRules(Collections.singletonList(rule));

        ChatProbe bad = new ChatProbe();
        bad.setChatOk(false);
        bad.setChatErrorCode(230002);
        bad.setChatErrorMsg("Bot/User can NOT be out of the chat");
        when(messageService.chatProfile("oc_web_typo")).thenReturn(bad);
        // 列群列表里也没有这个群：两头都要能看出来
        when(messageService.listChats()).thenReturn(listChatResp(CHAT_ID));

        SelfCheckReport report = service.run(false);

        Result item = find(report, "审批群可访问 · 1998-web/");
        assertEquals(Level.FAIL, item.getLevel());
        assertTrue(item.getDetail().contains("230002"), item.getDetail());
        assertTrue(find(report, "应用凭证、能列群").getDetail().contains("1998-web/"),
                find(report, "应用凭证、能列群").getDetail());
    }

    @Test
    @DisplayName("群超过第一页时：报告写清只查了前 N 个，不把「没查到」当成配错")
    void chatListTruncatedIsExplained() throws Exception {
        FeishuProperties.MentionRule rule = new FeishuProperties.MentionRule();
        rule.setPrefix("1998-web/");
        rule.setChatId("oc_web");
        feishuProps.setMentionRules(Collections.singletonList(rule));

        when(messageService.chatProfile("oc_web")).thenReturn(healthyProbe(null));
        when(messageService.listChats()).thenReturn(listChatRespWithMore(CHAT_ID));

        SelfCheckReport report = service.run(false);

        Result chats = find(report, "应用凭证、能列群");
        assertTrue(chats.getDetail().contains("只查了前 1 个"), chats.getDetail());
        assertTrue(chats.getDetail().contains("可能在未检查的那部分里"), chats.getDetail());
    }

    @Test
    @DisplayName("内部入口开着：通过")
    void internalEndpointOnIsPass() {
        SelfCheckService enabled = newService(true, "18601");

        assertEquals(Level.PASS, find(enabled.run(false), "内部入口开关").getLevel());
    }

    // ---------------------------------------------------------------- 工具

    private ChatProbe healthyProbe(String sampleOpenId) {
        ChatProbe probe = new ChatProbe();
        probe.setChatOk(true);
        probe.setChatName("审批群");
        probe.setMembersOk(true);
        probe.setMemberTotal(3);
        probe.setSampleOpenId(sampleOpenId);
        return probe;
    }

    private ListChatResp listChatResp(String... chatIds) {
        ListChat[] chats = new ListChat[chatIds.length];
        for (int i = 0; i < chatIds.length; i++) {
            ListChat chat = new ListChat();
            chat.setChatId(chatIds[i]);
            chat.setName("群" + i);
            chats[i] = chat;
        }
        ListChatRespBody body = new ListChatRespBody();
        body.setItems(chats);
        ListChatResp resp = new ListChatResp();
        resp.setData(body);
        return resp;
    }

    /** 机器人所在群超过一页：hasMore=true，后面的群不在这一页里 */
    private ListChatResp listChatRespWithMore(String... chatIds) {
        ListChatResp resp = listChatResp(chatIds);
        resp.getData().setHasMore(true);
        resp.getData().setPageToken("next-page");
        return resp;
    }

    private Result find(SelfCheckReport report, String title) {
        return report.getGroups().stream()
                .flatMap(g -> g.getItems().stream())
                .filter(r -> title.equals(r.getTitle()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("报告里没有这一项：" + title));
    }

    private Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
