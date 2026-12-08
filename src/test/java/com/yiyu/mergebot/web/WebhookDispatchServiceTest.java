package com.yiyu.mergebot.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.feishu.CardFactory;
import com.yiyu.mergebot.feishu.FeishuSender;
import com.yiyu.mergebot.support.IdempotentStore;
import com.yiyu.mergebot.yunxiao.MrView;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import com.yiyu.mergebot.yunxiao.YunxiaoException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 处理结论的判定测试。
 *
 * 守的是"该不该重试"这一条判断：判错一次，代价是"消息白等两小时三十八分后进死信"，
 * 或者反过来"把一份永远不可能成功的报文重投六次"。而这套判断不能靠异常类别去猜——
 * 发飞书卡片失败抛的是 IllegalStateException，根本不在云效异常分类里。
 */
class WebhookDispatchServiceTest {

    private static final String DELIVERY = "83fd7702-a9d1-46ca-9c05-058bcb084b89";

    private YunxiaoClient client;
    private FeishuSender sender;
    private IdempotentStore idempotent;
    private WebhookDispatchService service;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        FeishuProperties feishuProps = new FeishuProperties();
        feishuProps.setChatId("oc_test");

        client = mock(YunxiaoClient.class);
        when(client.getRepositoryName(anyString())).thenReturn("");
        when(client.getChangeRequest(anyString(), anyString())).thenReturn(view("TO_BE_MERGED"));
        when(client.commitsFor(anyString(), anyString(), anyString())).thenReturn(Collections.emptyList());
        when(client.webUrlFor(anyString(), anyString(), any(MrView.class))).thenReturn("");

        CardFactory cardFactory = mock(CardFactory.class);
        when(cardFactory.approvalCard(anyString(), anyString(), anyString(), any(MrView.class),
                any(), anyString(), anyBoolean(), org.mockito.ArgumentMatchers.nullable(String.class)))
                .thenReturn("{}");

        sender = mock(FeishuSender.class);
        when(sender.sendCard(anyString(), anyString())).thenReturn("om_test");

        idempotent = new IdempotentStore();
        service = new WebhookDispatchService(feishuProps, client, cardFactory, sender, idempotent);
        ReflectionTestUtils.setField(service, "usePayloadCommit", true);
    }

    @Test
    @DisplayName("发飞书卡片失败要判成可重试——它抛的是 IllegalStateException，不属于云效异常分类")
    void sendCardFailureIsRetryable() {
        when(sender.sendCard(anyString(), anyString()))
                .thenThrow(new IllegalStateException("发卡片失败: 飞书接口超时"));

        DispatchResult result = service.dispatch(payload("open"), DELIVERY);

        // 按异常类别猜的话它落到"其他"，可能被误判成永久失败直接进死信，
        // 而实际情况是重试一次就好了
        assertEquals(DispatchResult.Outcome.RETRYABLE, result.getOutcome());
    }

    @Test
    @DisplayName("云效令牌失效（401）判成永久失败——令牌不会自己变好，白重试六次没意义")
    void authFailureIsPermanent() {
        when(client.getChangeRequest(anyString(), anyString()))
                .thenThrow(new YunxiaoException(YunxiaoException.Kind.AUTH, 401,
                        "云效接口失败 HTTP 401，invalid token", null));

        DispatchResult result = service.dispatch(payload("open"), DELIVERY);

        assertEquals(DispatchResult.Outcome.PERMANENT_FAIL, result.getOutcome());
    }

    @Test
    @DisplayName("云效连不上判成可重试——过一会儿再试往往就好了")
    void serviceUnavailableIsRetryable() {
        when(client.getChangeRequest(anyString(), anyString()))
                .thenThrow(new YunxiaoException(YunxiaoException.Kind.SERVICE_UNAVAILABLE,
                        "云效接口调用失败（网络或超时）：Connection refused", null));

        DispatchResult result = service.dispatch(payload("open"), DELIVERY);

        assertEquals(DispatchResult.Outcome.RETRYABLE, result.getOutcome());
    }

    @Test
    @DisplayName("详情里状态为空时必须照常发卡——否则字段一变就静默全停，比多发一张废卡难查十倍")
    void blankStatusStillSendsCard() throws Exception {
        when(client.getChangeRequest(anyString(), anyString())).thenReturn(view(null));

        DispatchResult result = service.dispatch(payload("open"), DELIVERY);

        verify(sender).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.DONE, result.getOutcome());
    }

    @Test
    @DisplayName("已终结（已合并/已关闭）不发卡：积压回放时不该刷一屏废卡")
    void finishedSkipped() throws Exception {
        when(client.getChangeRequest(anyString(), anyString())).thenReturn(view("MERGED"));

        DispatchResult result = service.dispatch(payload("open"), DELIVERY);

        verify(sender, never()).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.DONE, result.getOutcome());
        assertTrue(result.getNote().contains("已终结"), result.getNote());
    }

    @Test
    @DisplayName("同一条投递上一次还在处理中（没 markDone）：判 IN_FLIGHT，不能再当「已完成」糊过去")
    void concurrentRedeliveryIsInFlight() {
        // 占住那个键 = 模拟"第一次处理还在跑、还没 markDone"。
        // 这不是异常情况：云效/上游等不及重推时就是这样撞上的
        assertEquals(IdempotentStore.Claim.FIRST,
                idempotent.claim(WebhookDispatchService.dedupKeyOf(DELIVERY),
                        IdempotentStore.DEFAULT_TTL_MILLIS));

        DispatchResult result = service.dispatch(payload("open"), DELIVERY);

        assertEquals(DispatchResult.Outcome.IN_FLIGHT, result.getOutcome());
        // 关键：不能因为它被判"这次没做事"就当成已完成——上游据此删文件，消息就丢了
        verify(sender, never()).sendCard(anyString(), anyString());
    }

    @Test
    @DisplayName("第一次处理完并 markDone 后重投：判 DONE（IGNORED，文案仍是「已经发过卡片」）")
    void redeliveryAfterSuccessIsIgnored() {
        DispatchResult first = service.dispatch(payload("open"), DELIVERY);
        assertEquals(DispatchResult.Outcome.DONE, first.getOutcome());

        DispatchResult second = service.dispatch(payload("open"), DELIVERY);

        assertEquals(DispatchResult.Outcome.IGNORED, second.getOutcome());
        // 文案不能改：/test/last-webhook 和监听服务的日志都靠它认"去重命中"
        assertTrue(second.getNote().contains("已经发过卡片"), second.getNote());
        verify(sender, times(1)).sendCard(anyString(), anyString());
    }

    @Test
    @DisplayName("「状态不是待合并，跳过」也算处理完成：重投要判 DONE，不能一直判处理中")
    void skippedByStatusCountsAsDone() throws Exception {
        when(client.getChangeRequest(anyString(), anyString())).thenReturn(view("MERGED"));

        assertEquals(DispatchResult.Outcome.DONE,
                service.dispatch(payload("open"), DELIVERY).getOutcome());
        // 这一条守的是 markDone 的位置：如果只把"真发了卡"标完成，
        // 这种跳过会永远停在处理中，同一条投递每次重投都要占一次云效调用
        assertEquals(DispatchResult.Outcome.IGNORED,
                service.dispatch(payload("open"), DELIVERY).getOutcome());
    }

    @Test
    @DisplayName("8 个重投同时打进来：只有 1 个真正处理，其余全是 IN_FLIGHT/IGNORED，绝不发两张卡")
    void concurrentRedeliveriesOnlyOneProcesses() throws Exception {
        // 监听服务读超时 120 秒、最坏处理 85 秒，所以"重投撞上还在处理的第一次"是真实场景。
        // 这条守的是：撞上时必须一直答 IN_FLIGHT（内部入口→503→不删文件），
        // 而不是因为它"这次没做事"就答成已完成。
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<DispatchResult> results = Collections.synchronizedList(new ArrayList<DispatchResult>());
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Thread(() -> {
                try {
                    start.await();
                    results.add(service.dispatch(payload("open"), DELIVERY));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            workers[i].start();
        }
        start.countDown();
        for (Thread t : workers) {
            t.join();
        }

        verify(sender, times(1)).sendCard(anyString(), anyString());
        assertEquals(threads, results.size());
        int done = 0;
        for (DispatchResult r : results) {
            if (r.getOutcome() == DispatchResult.Outcome.DONE) {
                done++;
            }
            assertTrue(r.getOutcome() == DispatchResult.Outcome.DONE
                            || r.getOutcome() == DispatchResult.Outcome.IGNORED
                            || r.getOutcome() == DispatchResult.Outcome.IN_FLIGHT,
                    "不该出现其它结论：" + r.getOutcome());
        }
        assertEquals(1, done, "只能有一个线程真正处理，其余必须判成处理中或已完成");
    }

    @Test
    @DisplayName("解冲突后推代码（update）：状态已变成待合并，就该发卡——原来这个动作被入口过滤，卡片永远出不来")
    void updateSendsCardWhenMergeable() throws Exception {
        when(client.getChangeRequest(anyString(), anyString())).thenReturn(view("TO_BE_MERGED"));

        DispatchResult result = service.dispatch(payload("update"), "dlv-update-1");

        verify(sender, times(1)).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.DONE, result.getOutcome());
    }

    @Test
    @DisplayName("审核中但无冲突：要发卡——云效没强制评审，飞书上点合并能直接合，别被流程状态挡住")
    void underReviewWithoutConflictSendsCard() throws Exception {
        when(client.getChangeRequest(anyString(), anyString()))
                .thenReturn(view("UNDER_REVIEW", "NO_CONFLICT"));

        DispatchResult result = service.dispatch(payload("update"), "dlv-ur-1");

        verify(sender, times(1)).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.DONE, result.getOutcome());
    }

    @Test
    @DisplayName("还有代码冲突：不发卡，等提交人解决——发了也是点不动的卡")
    void conflictSkipped() throws Exception {
        when(client.getChangeRequest(anyString(), anyString()))
                .thenReturn(view("UNDER_REVIEW", "HAS_CONFLICT"));

        DispatchResult result = service.dispatch(payload("update"), "dlv-cf-1");

        verify(sender, never()).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.DONE, result.getOutcome());
        assertTrue(result.getNote().contains("冲突"), result.getNote());
    }

    @Test
    @DisplayName("冲突跳过不占「已发过」名额：解冲突后再推 update 必须能发出来")
    void conflictSkipDoesNotConsumeSlot() throws Exception {
        when(client.getChangeRequest(anyString(), anyString()))
                .thenReturn(view("UNDER_REVIEW", "HAS_CONFLICT"));
        service.dispatch(payload("update"), "dlv-cf-2");
        verify(sender, never()).sendCard(anyString(), anyString());

        // 冲突解决，同一条请求再推一次（投递编号不同，请求还是那一条）
        when(client.getChangeRequest(anyString(), anyString()))
                .thenReturn(view("UNDER_REVIEW", "NO_CONFLICT"));
        service.dispatch(payload("update"), "dlv-cf-3");

        verify(sender, times(1)).sendCard(anyString(), anyString());
    }

    @Test
    @DisplayName("同一条请求被推多次 update：只发一张卡，不会因为反复推代码而刷屏")
    void repeatedUpdatesSendOnlyOnce() {
        service.dispatch(payload("update"), "dlv-dup-1");
        DispatchResult second = service.dispatch(payload("update"), "dlv-dup-2");

        verify(sender, times(1)).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.IGNORED, second.getOutcome());
        assertTrue(second.getNote().contains("已经发过卡片"), second.getNote());
    }

    @Test
    @DisplayName("关闭后重新打开（reopen）：清掉发卡记录，能重新发一张——否则这条请求群里永远看不到")
    void reopenSendsAgainAfterClose() {
        service.dispatch(payload("open"), "dlv-re-1");
        verify(sender, times(1)).sendCard(anyString(), anyString());

        DispatchResult reopened = service.dispatch(payload("reopen"), "dlv-re-2");

        verify(sender, times(2)).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.DONE, reopened.getOutcome());
    }

    @Test
    @DisplayName("发卡失败要撤掉「已发过」名额：下次推过来还能补发，不能永久卡死")
    void sendFailureReleasesCardSlot() {
        when(sender.sendCard(anyString(), anyString()))
                .thenThrow(new IllegalStateException("发卡片失败: 飞书接口超时"))
                .thenReturn("om_ok");

        DispatchResult first = service.dispatch(payload("update"), "dlv-fail-1");
        assertEquals(DispatchResult.Outcome.RETRYABLE, first.getOutcome());

        DispatchResult second = service.dispatch(payload("update"), "dlv-fail-2");
        assertEquals(DispatchResult.Outcome.DONE, second.getOutcome());
        verify(sender, times(2)).sendCard(anyString(), anyString());
    }

    @Test
    @DisplayName("reopen 投递被重推：不能把刚写好的发卡记录清掉，否则后面一条 update 会再发一张")
    void repeatedReopenDoesNotResend() {
        service.dispatch(payload("open"), "dlv-ro-1");
        service.dispatch(payload("reopen"), "dlv-ro-2");
        // 云效把同一条 reopen 投递又推了一次：应当在投递去重那步就挡住，
        // 不能因为"又要重开"把 cardKey 再清一遍
        service.dispatch(payload("reopen"), "dlv-ro-2");

        verify(sender, times(2)).sendCard(anyString(), anyString());

        DispatchResult after = service.dispatch(payload("update"), "dlv-ro-3");
        assertEquals(DispatchResult.Outcome.IGNORED, after.getOutcome());
        verify(sender, times(2)).sendCard(anyString(), anyString());
    }

    @Test
    @DisplayName("去重命中后要把投递标完成：同一条投递重推时不再白查一次云效详情")
    void ignoredDeliveryIsMarkedDone() {
        service.dispatch(payload("open"), "dlv-ig-1");
        // 这条 update 会命中"已经发过卡片"，返回 IGNORED
        service.dispatch(payload("update"), "dlv-ig-2");

        // 同一条 update 投递重推：应该停在投递去重，不再调详情接口
        DispatchResult again = service.dispatch(payload("update"), "dlv-ig-2");
        assertEquals(DispatchResult.Outcome.IGNORED, again.getOutcome());
        verify(client, times(2)).getChangeRequest(anyString(), anyString());
    }

    @Test
    @DisplayName("开发中的请求不发卡：提交人还没打算让人合，发了只是打扰")
    void underDevelopmentSkipped() throws Exception {
        when(client.getChangeRequest(anyString(), anyString()))
                .thenReturn(view("UNDER_DEV", "NO_CONFLICT"));

        DispatchResult result = service.dispatch(payload("open"), "dlv-dev-1");

        verify(sender, never()).sendCard(anyString(), anyString());
        assertEquals(DispatchResult.Outcome.DONE, result.getOutcome());
        assertTrue(result.getNote().contains("开发中"), result.getNote());
    }

    @Test
    @DisplayName("开发中不占名额：取消开发中后再推一次，要能发出来")
    void underDevelopmentSkipDoesNotConsumeSlot() throws Exception {
        when(client.getChangeRequest(anyString(), anyString()))
                .thenReturn(view("UNDER_DEV", "NO_CONFLICT"));
        service.dispatch(payload("update"), "dlv-dev-2");
        verify(sender, never()).sendCard(anyString(), anyString());

        when(client.getChangeRequest(anyString(), anyString()))
                .thenReturn(view("UNDER_REVIEW", "NO_CONFLICT"));
        service.dispatch(payload("update"), "dlv-dev-3");

        verify(sender, times(1)).sendCard(anyString(), anyString());
    }

    /** 只保留判断要用到的字段，跟真实报文结构一致（新版：local_id + target_project_id） */
    private String payload(String action) {
        return "{"
                + "\"object_kind\":\"merge_request\","
                + "\"object_attributes\":{"
                + "\"action\":\"" + action + "\","
                + "\"local_id\":52,"
                + "\"target_project_id\":5425059,"
                + "\"last_commit\":{\"id\":\"a000a78ae678de0f8337c2bd66e13b46818b01e4\","
                + "\"message\":\"机构查询我的课程，过滤家教课程\",\"author\":{\"name\":\"zlx\"}},"
                + "\"url\":\"https://codeup.aliyun.com/607f9fbe/1998java/store-web-new/change/52\""
                + "},"
                + "\"repository\":{\"name\":\"store-web-new\"}"
                + "}";
    }

    /**
     * 造一个详情视图。
     *
     * @param status 传 null 表示云效返回里压根没有状态字段（字段改名那种事故）
     */
    private MrView view(String status) throws Exception {
        return view(status, null);
    }

    /** @param conflictCheckStatus NO_CONFLICT / HAS_CONFLICT / CHECKING / FAILED；null 表示字段缺失 */
    private MrView view(String status, String conflictCheckStatus) throws Exception {
        StringBuilder json = new StringBuilder(
                "{\"title\":\"测试\",\"sourceBranch\":\"dev\",\"targetBranch\":\"test\"");
        if (status != null) {
            json.append(",\"status\":\"").append(status).append("\"");
        }
        if (conflictCheckStatus != null) {
            json.append(",\"conflictCheckStatus\":\"").append(conflictCheckStatus).append("\"");
        }
        json.append("}");
        return MrView.of(mapper.readTree(json.toString()));
    }
}
