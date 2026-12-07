package com.yiyu.mergebot.feishu;

import com.lark.oapi.Client;
import com.lark.oapi.service.im.v1.model.GetChatMembersReq;
import com.lark.oapi.service.im.v1.model.GetChatMembersResp;
import com.lark.oapi.service.im.v1.model.GetChatMembersRespBody;
import com.lark.oapi.service.im.v1.model.ListMember;
import com.yiyu.mergebot.config.FeishuProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 多群之后最容易出的事故：拿 A 群的成员名单判断 B 群卡片的操作人。
 * 这组测试钉住「成员缓存按 chat_id 分开」，以及拉取失败时的缓存策略。
 */
class FeishuMessageServiceGroupCacheTest {

    private FeishuMessageService service;

    @BeforeEach
    void setUp() throws Exception {
        Client client = mock(Client.class, RETURNS_DEEP_STUBS);
        when(client.im().chatMembers().get(any(GetChatMembersReq.class)))
                .thenAnswer(invocation -> {
                    GetChatMembersReq req = invocation.getArgument(0);
                    String chatId = req.getChatId();
                    ListMember member = new ListMember();
                    member.setMemberId("ou_" + chatId);
                    member.setName("张三");
                    GetChatMembersRespBody body = new GetChatMembersRespBody();
                    body.setItems(new ListMember[]{member});
                    body.setHasMore(false);
                    GetChatMembersResp resp = new GetChatMembersResp();
                    resp.setCode(0);
                    resp.setData(body);
                    return resp;
                });
        FeishuProperties props = new FeishuProperties();
        props.setChatId("oc_default");
        props.setGroupMemberCacheSeconds(300);
        service = new FeishuMessageService(client, props);
    }

    @Test
    @DisplayName("同一个人在 A 群能点，在 B 群点不了：两群名单互不串")
    void memberCheckIsPerChat() {
        assertTrue(service.isGroupMember("ou_oc_a", "oc_a"));
        assertFalse(service.isGroupMember("ou_oc_a", "oc_b"));
        assertTrue(service.isGroupMember("ou_oc_b", "oc_b"));
    }

    @Test
    @DisplayName("显示名换 open_id 也按群走：同名的人各自换成自己群的 id")
    void nameResolutionIsPerChat() {
        assertEquals(Collections.singletonList("ou_oc_a"), service.openIdsByName("张三", "oc_a"));
        assertEquals(Collections.singletonList("ou_oc_b"), service.openIdsByName("张三", "oc_b"));
    }

    @Test
    @DisplayName("成功过的群拉取失败：沿用旧名单，30 秒宽限期内不每次点击都重拉")
    void failureKeepsOldListForGracePeriod() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Client client = mock(Client.class, RETURNS_DEEP_STUBS);
        when(client.im().chatMembers().get(any(GetChatMembersReq.class)))
                .thenAnswer(invocation -> {
                    if (calls.incrementAndGet() > 1) {
                        throw new IllegalStateException("模拟飞书接口抖动");
                    }
                    GetChatMembersReq req = invocation.getArgument(0);
                    ListMember member = new ListMember();
                    member.setMemberId("ou_" + req.getChatId());
                    member.setName("张三");
                    GetChatMembersRespBody body = new GetChatMembersRespBody();
                    body.setItems(new ListMember[]{member});
                    body.setHasMore(false);
                    GetChatMembersResp resp = new GetChatMembersResp();
                    resp.setCode(0);
                    resp.setData(body);
                    return resp;
                });
        FeishuProperties props = new FeishuProperties();
        props.setChatId("oc_default");
        props.setGroupMemberCacheSeconds(300);
        FeishuMessageService svc = new FeishuMessageService(client, props);

        assertTrue(svc.isGroupMember("ou_oc_a", "oc_a"), "首次拉取成功，名单里有这个人");
        expireCacheFor(svc, "oc_a");   // 确定性地把这条缓存标记成已过期，不依赖毫秒时序

        assertTrue(svc.isGroupMember("ou_oc_a", "oc_a"), "缓存过期后拉取失败，仍用旧名单放行");
        assertTrue(svc.isGroupMember("ou_oc_a", "oc_a"), "宽限期内不该再打接口");
        assertEquals(2, calls.get(), "三次点击只应打两次接口：首次成功 + 过期后那次失败");
    }

    @Test
    @DisplayName("从没成功过的群拉取失败：空名单不能一直用，下次点击立刻重试")
    void failureWithNoCacheRetriesNextClick() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Client client = mock(Client.class, RETURNS_DEEP_STUBS);
        when(client.im().chatMembers().get(any(GetChatMembersReq.class)))
                .thenAnswer(invocation -> {
                    calls.incrementAndGet();
                    throw new IllegalStateException("模拟飞书接口抖动");
                });
        FeishuProperties props = new FeishuProperties();
        props.setChatId("oc_default");
        props.setGroupMemberCacheSeconds(300);
        FeishuMessageService svc = new FeishuMessageService(client, props);

        // 名单里没有这个值会触发 force 刷新；再点一次应当依然去拉，而不是拿空名单挡住
        assertFalse(svc.isGroupMember("ou_newcomer", "oc_a"));
        assertFalse(svc.isGroupMember("ou_newcomer", "oc_a"));
        assertEquals(2, calls.get(), "从没成功过时，每次点击都要重试，不能一直用空名单");
    }

    /** 把 memberCache 里某个群的快照换成"已过期"版本，保留原来的 ids / names。 */
    @SuppressWarnings("unchecked")
    private void expireCacheFor(FeishuMessageService svc, String chatId) throws Exception {
        Field cacheField = FeishuMessageService.class.getDeclaredField("memberCache");
        cacheField.setAccessible(true);
        Map<String, Object> cache = (Map<String, Object>) cacheField.get(svc);
        Object old = cache.get(chatId);

        Class<?> cls = Class.forName("com.yiyu.mergebot.feishu.FeishuMessageService$MemberSnapshot");
        Field idsField = cls.getDeclaredField("ids");
        Field namesField = cls.getDeclaredField("names");
        idsField.setAccessible(true);
        namesField.setAccessible(true);

        Constructor<?> ctor = cls.getDeclaredConstructor(Set.class, Map.class, long.class);
        ctor.setAccessible(true);
        Object expired = ctor.newInstance(idsField.get(old), namesField.get(old),
                System.currentTimeMillis() - 1000L);
        cache.put(chatId, expired);
    }
}
