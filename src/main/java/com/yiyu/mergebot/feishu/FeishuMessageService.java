package com.yiyu.mergebot.feishu;

import com.lark.oapi.Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.lark.oapi.service.contact.v3.model.GetUserReq;
import com.lark.oapi.service.contact.v3.model.GetUserResp;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.lark.oapi.service.im.v1.model.GetChatMembersReq;
import com.lark.oapi.service.im.v1.model.GetChatMembersResp;
import com.lark.oapi.service.im.v1.model.GetChatReq;
import com.lark.oapi.service.im.v1.model.GetChatResp;
import com.lark.oapi.service.im.v1.model.ListChatReq;
import com.lark.oapi.service.im.v1.model.ListChatResp;
import com.lark.oapi.service.im.v1.model.ListMember;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.support.Texts;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 飞书消息发送 + 审批群成员判断。
 */
@Slf4j
@Service
public class FeishuMessageService {

    /** 翻页上限：审批群不会超过这个规模，防止接口异常时死循环 */
    private static final int MAX_MEMBER_PAGES = 5;
    private static final int PAGE_SIZE = 100;

    /** 姓名缓存有效期。姓名不常变，10 分钟足够；到点后重新拉，改名最多 10 分钟生效 */
    private static final int NAME_CACHE_TTL_MINUTES = 10;

    /** 姓名缓存容量上限。审批的人不会超过这个数，纯粹防内存无上限增长 */
    private static final int NAME_CACHE_MAX_SIZE = 500;

    /** 查姓名的重试间隔：失败后先等 500ms，再 1s，再 2s，共 3 次重试机会 */
    private static final long[] NAME_RETRY_DELAY_MS = {500L, 1000L, 2000L};

    /**
     * 拉群成员失败后，成功过的群至少等多久再重试。
     *
     * 为什么需要这个下限：失败时"保留原过期时间"在缓存已经过期的情况下是无效的——
     * 原过期时间本来就是过去时，下次点击还是会重新拉。给它一个短宽限期，
     * 才能让飞书接口抖动时沿用旧名单、不每次点击都翻 5 页。
     */
    private static final long MEMBER_FAILURE_RETRY_MS = 30_000L;

    private final Client client;
    private final FeishuProperties props;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * open_id -> 姓名。
     *
     * ⚠️ **这里没有定时任务，不会"每 10 分钟自动调一次飞书"**。
     * Guava 的 `refreshAfterWrite` 是**读时刷新**：没有后台线程、没有调度器，
     * 只有真正有人点按钮、且这个人距上次取值已超过 10 分钟，才会去飞书拉一次新名字。
     * 没人点击的那些天，一个接口都不会调。
     *
     * 它正好是这个需求要的语义：
     *   - 缓存不足 10 分钟 → 直接用，不打接口；
     *   - 超过 10 分钟后的第一次点击 → 同步拉新名字（所以改名最多 10 分钟生效）；
     *   - **拉取失败时保留旧值并返回旧值**——一次接口抖动不该让卡片上的名字变成"未知用户"；
     *   - 顺带限制容量（最多 500 人），不会因为来的人多而无限涨内存。
     *
     * load 里查不到名字就抛异常、不返回空串：Guava 会把返回值缓存住，
     * 返回空串等于把"这人查不到"也缓存了 10 分钟，权限补好后要等过期才生效。
     */
    private final LoadingCache<String, String> nameCache;

    /**
     * 每个群一份成员快照：按 chat_id 分开缓存。
     *
     * 卡片现在会发到多个群，权限校验和「显示名换 open_id」都必须用**卡片所在群**的名单。
     * 共用一份缓存会串群：拿 A 群的名单判断 B 群卡片的操作人，要么误拒、要么越权。
     */
    private final Map<String, MemberSnapshot> memberCache = new ConcurrentHashMap<>();

    /** 单个群的成员名单快照。构造后只读，替换引用即可，不需要逐字段同步。 */
    private static class MemberSnapshot {
        final Set<String> ids;
        final Map<String, List<String>> names;
        final long expireAt;

        MemberSnapshot(Set<String> ids, Map<String, List<String>> names, long expireAt) {
            this.ids = ids;
            this.names = names;
            this.expireAt = expireAt;
        }
    }

    public FeishuMessageService(Client client, FeishuProperties props) {
        this.client = client;
        this.props = props;
        this.nameCache = CacheBuilder.newBuilder()
                .maximumSize(NAME_CACHE_MAX_SIZE)
                .refreshAfterWrite(NAME_CACHE_TTL_MINUTES, TimeUnit.MINUTES)
                .build(new CacheLoader<String, String>() {
                    @Override
                    public String load(String openId) {
                        String name = fetchUserName(openId);
                        if (!StringUtils.hasText(name)) {
                            // 抛出去 = 这个结论不缓存，下次点击还会再试一次
                            throw new IllegalStateException("查不到姓名 openId=" + openId);
                        }
                        return name;
                    }
                });
    }

    /** 发送交互卡片，返回 message_id */
    public String sendCard(String chatId, String cardJson) {
        try {
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType("chat_id")
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(chatId)
                            .msgType("interactive")
                            .content(cardJson)
                            .build())
                    .build();
            CreateMessageResp resp = client.im().message().create(req);
            if (!resp.success()) {
                throw new IllegalStateException("发卡片失败 code=" + resp.getCode() + " msg=" + resp.getMsg());
            }
            return resp.getData().getMessageId();
        } catch (Exception e) {
            throw new IllegalStateException("发卡片失败: " + e.getMessage(), e);
        }
    }

    /**
     * 发纯文本。
     *
     * 内容必须走 JSON 序列化：原先是手写 {"text":"..."}，只把双引号替换掉，
     * 一旦文本里有换行、反斜杠或制表符，拼出来就是非法 JSON，飞书直接拒收。
     * 令牌提醒那种多行消息必然带换行，所以这里改掉。
     */
    public void sendText(String chatId, String text) {
        try {
            Map<String, String> payload = new HashMap<>();
            payload.put("text", text);
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType("chat_id")
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(chatId)
                            .msgType("text")
                            .content(mapper.writeValueAsString(payload))
                            .build())
                    .build();
            client.im().message().create(req);
        } catch (Exception e) {
            log.error("发文本失败：{}", e.getMessage());
        }
    }

    /**
     * 给**某个人**发一条纯文本（私聊）。
     *
     * 和 {@link #sendText} 只差 receiveIdType：那个往群里发（chat_id），这个往人发（open_id）。
     *
     * 为什么返回成功与否：调用方要据此弹不同的提示。发失败却提示"已复制"，
     * 比干脆不提示更糟——用户会去私聊里找一个根本没有的会话。
     *
     * 失败的常见原因：应用可用范围不包含这个人、或对方从没和机器人建立过会话。
     * 这些都属于"换个方式也能拿到链接"，所以只记 warn 不抛异常。
     */
    public boolean sendTextToUser(String openId, String text) {
        if (!StringUtils.hasText(openId) || !StringUtils.hasText(text)) {
            return false;
        }
        try {
            Map<String, String> payload = new HashMap<>();
            payload.put("text", text);
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType("open_id")
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(openId)
                            .msgType("text")
                            .content(mapper.writeValueAsString(payload))
                            .build())
                    .build();
            CreateMessageResp resp = client.im().message().create(req);
            if (!resp.success()) {
                log.warn("私聊发文本失败 openId={} code={} msg={}", openId, resp.getCode(), resp.getMsg());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("私聊发文本异常 openId={}：{}", openId, e.getMessage());
            return false;
        }
    }

    /**
     * 机器人所在的群列表，用来查 chat_id。
     *
     * **只取第一页 20 个，不翻页**：这个接口只服务于「自检看配置的群在不在」和
     * `/test/chats` 抄群 ID，机器人正常不会在几十个群里。群更多时拿到 hasMore=true，
     * 调用方要在报告和日志里说明「只查了前 20 个」，避免用户误以为后面也验证过了。
     */
    public ListChatResp listChats() throws Exception {
        ListChatResp resp = client.im().chat().list(ListChatReq.newBuilder().pageSize(20).build());
        // 接口失败时 getData() 是 null，直接取 items 会抛空指针，
        // 真实的飞书错误码就被埋掉了。这里主动转成带 code/msg 的异常。
        if (!resp.success() || resp.getData() == null) {
            throw new IllegalStateException("查群列表失败 code=" + resp.getCode()
                    + " msg=" + resp.getMsg()
                    + "（多为缺「获取群组信息」权限，或权限还没随版本发布生效）");
        }
        return resp;
    }

    /**
     * 用 open_id 换人名。查不到返回空字符串，由 {@link #displayName} 兜底成"未知用户（末 6 位）"。
     *
     * 缓存行为全交给 Guava（见 nameCache 的注释）：10 分钟内直接命中；
     * 超过 10 分钟后第一次读会去飞书拉新名字，**拉取失败保留旧名**。
     */
    public String userName(String openId) {
        if (!StringUtils.hasText(openId)) {
            return "";
        }
        try {
            String name = nameCache.get(openId);
            return StringUtils.hasText(name) ? name : "";
        } catch (Exception e) {
            // 首次加载就失败（load 里抛了异常，所以不会缓存）。
            // 具体原因 fetchUserName 已经打过 warn，这里只补一句便于串流程
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.debug("查用户姓名失败，本次不缓存 openId={}：{}", openId, cause.getMessage());
            return "";
        }
    }

    /**
     * 诊断"为什么查不到这个人的姓名"。
     *
     * 直连飞书接口、不走缓存，把原始返回和"该去做什么"一起给出来。
     * 卡片上显示「未知用户」时，用它一次就能分清是权限没开、人不在可用范围，还是参数传错。
     */
    public Map<String, Object> diagnoseUserName(String openId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("openId", openId);
        if (!StringUtils.hasText(openId)) {
            result.put("hint", "openId 是空的，没法查");
            return result;
        }
        try {
            GetUserResp resp = client.contact().user().get(GetUserReq.newBuilder()
                    .userId(openId)
                    .userIdType("open_id")
                    .build());
            result.put("success", resp.success());
            result.put("code", resp.getCode());
            result.put("msg", resp.getMsg());
            if (resp.success() && resp.getData() != null && resp.getData().getUser() != null) {
                result.put("name", resp.getData().getUser().getName());
            }
            result.put("hint", hintOf(resp.getCode(), resp.getMsg()));
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", e.getMessage());
            result.put("hint", "调接口就抛异常了：先看应用凭证（app-id/app-secret）和网络，再看 error 字段");
        }
        return result;
    }

    /** 把飞书错误码翻译成"该去做什么"，省得对着 code 猜 */
    private String hintOf(int code, String msg) {
        switch (code) {
            case 0:
                return "接口正常，能查到姓名";
            case 99991672:
            case 99991663:
                return "应用没开通通讯录读取权限。开发者后台 → 权限管理，开通下面任意一个："
                        + "contact:contact.base:readonly（推荐）、contact:contact.access_as_app、"
                        + "contact:contact.readonly、contact:contact.readonly_as_app，"
                        + "然后创建版本并发布（不发版不生效）。"
                        + "注意不要跟 contact:user.base:readonly 搞混——那是另一条接口的权限，开它没用";
            case 41050:
                return "应用无权访问这个用户。查两处：①权限是否已开通并发布 ②开发者后台 → 应用可用范围是否包含这个人";
            case 40004:
            case 40002:
                return "参数问题：确认传的确实是 open_id（ou_ 开头），不是 user_id";
            default:
                return "未识别的错误码 " + code + "（" + msg + "），拿这个码去飞书开放平台文档搜一下";
        }
    }

    /**
     * 调通讯录接口取姓名，失败按 500ms / 1s / 2s 递增重试。
     *
     * 只对**异常**（网络、超时、服务端 5xx）重试；像权限不足、用户不存在这种业务错误，
     * 重试多少次结果都一样，白等——所以 resp 不成功时直接返回。
     *
     * ⚠️ 最坏情况会阻塞约 3.5 秒（三段间隔之和）。这只发生在"缓存过期 + 接口刚好故障"时，
     * 很少见。如果真遇到回调超时，把 NAME_RETRY_DELAY_MS 最后一项去掉即可。
     */
    private String fetchUserName(String openId) {
        for (int attempt = 0; ; attempt++) {
            try {
                GetUserResp resp = client.contact().user().get(GetUserReq.newBuilder()
                        .userId(openId)
                        .userIdType("open_id")
                        .build());
                if (resp.success() && resp.getData() != null && resp.getData().getUser() != null) {
                    String name = resp.getData().getUser().getName();
                    if (StringUtils.hasText(name)) {
                        return name;
                    }
                }
                log.warn("查用户姓名失败 openId={} code={} msg={}（业务错误，不重试）。{}",
                        openId, resp.getCode(), resp.getMsg(), hintOf(resp.getCode(), resp.getMsg()));
                return "";
            } catch (Exception e) {
                if (attempt >= NAME_RETRY_DELAY_MS.length) {
                    log.warn("查用户姓名异常，重试 {} 次仍失败 openId={}：{}",
                            NAME_RETRY_DELAY_MS.length, openId, e.getMessage());
                    return "";
                }
                long delay = NAME_RETRY_DELAY_MS[attempt];
                log.warn("查用户姓名异常（{}），{}ms 后第 {} 次重试 openId={}",
                        e.getMessage(), delay, attempt + 1, openId);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return "";
                }
            }
        }
    }

    /**
     * 卡片上显示的操作人：**姓名 + open_id 末 6 位**。
     *
     * 为什么带 id 尾巴：群里可能有两个同名的人（同名同事、两个都叫"小王"的外包），
     * 只写姓名分不清是谁点的；写完整 open_id 又太长、也没人看得懂。
     * 末 6 位足够区分，而且和审计日志里的完整 id 能对上。
     */
    public String displayName(String openId) {
        String tail = Texts.tail(openId, 6);
        String name = userName(openId);
        return StringUtils.hasText(name) ? name + "（" + tail + "）" : "未知用户（" + tail + "）";
    }

    /**
     * 用飞书群里的显示名换 open_id 列表，给 @ 人规则用。
     *
     * 为什么不调用「按名字搜索用户」接口：那个接口只能用用户身份调用，
     * 机器人只有应用身份；而群成员列表本来就带 name，拉一次就能用，复用同一份缓存。
     *
     * 群里有两个同名的人时返回两个 id，由调用方全部 @——漏 @ 一个人比多 @ 一个人更容易误事。
     *
     * @param chatId 卡片要发到的群，由调用方按项目路径算出来；空值才回落到默认审批群。
     *               不提供「只传名字」的重载：那种写法会静默用默认群，
     *               配在前端群的人就永远换不到 open_id。
     */
    public List<String> openIdsByName(String name, String chatId) {
        String key = name == null ? "" : name.trim();
        if (key.isEmpty()) {
            return Collections.emptyList();
        }
        String target = StringUtils.hasText(chatId) ? chatId : props.getChatId();
        if (!StringUtils.hasText(target)) {
            return Collections.emptyList();
        }
        MemberSnapshot snapshot = memberCache.get(target);
        if (snapshot == null || System.currentTimeMillis() > snapshot.expireAt) {
            refreshMembers(target);
            snapshot = memberCache.get(target);
        }
        List<String> hit = snapshot == null ? null : snapshot.names.get(key);
        if (hit == null) {
            // 名单里没有这个名字：可能是刚进群的人，强制刷一次再判
            refreshMembers(target, true);
            snapshot = memberCache.get(target);
            hit = snapshot == null ? null : snapshot.names.get(key);
        }
        return hit == null ? Collections.emptyList() : hit;
    }

    /**
     * 判断某个用户是不是审批群的成员。
     *
     * 实现说明：飞书有个"判断用户是否在群里"的接口，但那个接口只带 chat_id，
     * 用应用身份调用时判断的是**机器人自己**在不在群里，判断不了任意用户。
     * 所以这里改成拉群成员列表在本地比对。
     *
     * 缓存策略（三句话）：
     *  1. 整批成员缓存 group-member-cache-seconds 秒，命中就不用打接口；
     *  2. 缓存里没找到时，强制刷一次再判断——刚被拉进群的人不用等缓存过期；
     *  3. 接口失败保留上一份缓存（一次网络抖动不该让所有人点不动），
     *     如果从来没有成功拿到过，就一律判为"不是成员"（宁可点不动，不可越权）。
     *
     * 注意：**一次点击最多拉一次名单**。缓存过期会先拉一次，拉完如果这人还不在里面，
     * 不再走强制刷新——否则同一次点击会连拉两遍（每遍最多 5 页）。
     *
     * @param chatId 目标群的 chat_id，由调用方按项目路径算出来；空值才回落到默认审批群。
     *               放行规则不变：白名单 或 该群成员，两者取或。
     *               不提供「只传 openId」的重载：那种写法会静默用默认群，多群下必然判错。
     */
    public boolean isGroupMember(String openId, String chatId) {
        String target = StringUtils.hasText(chatId) ? chatId : props.getChatId();
        if (!StringUtils.hasText(target) || !StringUtils.hasText(openId)) {
            return false;
        }
        MemberSnapshot snapshot = memberCache.get(target);
        // 记下"本次是否因为过期而拉过"，用来避免下面重复拉取
        boolean refreshed = snapshot == null || System.currentTimeMillis() > snapshot.expireAt;
        if (refreshed) {
            refreshMembers(target);
            snapshot = memberCache.get(target);
        }
        if (snapshot != null && snapshot.ids.contains(openId)) {
            return true;
        }
        // 没命中：可能是刚进群的人，绕过缓存再查一次；本次已经拉过就不重复了
        if (!refreshed) {
            refreshMembers(target, true);
            snapshot = memberCache.get(target);
        }
        return snapshot != null && snapshot.ids.contains(openId);
    }

    private synchronized void refreshMembers(String chatId) {
        refreshMembers(chatId, false);
    }

    /**
     * @param force true 表示不管缓存有没有过期都重新拉
     *
     * 为什么整个方法加锁、连网络调用也包在里面：
     * 两个人同时点的时候，宁可让后一个等几秒拿到**最新名单**，也不要让它拿旧名单误判
     * （误判的后果是"明明在群里却提示没权限"，比慢几秒难解释得多）。
     * 点击频率一天几十次，这点阻塞不构成问题。
     */
    private synchronized void refreshMembers(String chatId, boolean force) {
        long now = System.currentTimeMillis();
        MemberSnapshot cached = memberCache.get(chatId);
        if (!force && cached != null && now < cached.expireAt) {
            // 并发进来时，前一个线程刚刷过，直接用
            return;
        }
        // 这里**刻意不加频率限制**（曾经加过一个"60 秒内最多刷一次"，已经去掉）：
        //   - 权限校验是第一道，不在名单的人到这一步就返回了，不会查姓名、不会动云效；
        //   - 一次点击最多触发一次全量拉取，几十秒才可能有一次，对接口毫无压力；
        //   - 退群的人最多在缓存有效期（300 秒）内还能点，这个可以接受。
        // 加限流换不来什么，反而会让"刚进群的人第一次点击"被上一次刷新挡住而误拒。
        Set<String> ids = new HashSet<>();
        Map<String, List<String>> names = new HashMap<>();
        String pageToken = null;
        try {
            for (int page = 0; page < MAX_MEMBER_PAGES; page++) {
                GetChatMembersReq.Builder builder = GetChatMembersReq.newBuilder()
                        .chatId(chatId)
                        .memberIdType("open_id")
                        .pageSize(PAGE_SIZE);
                if (StringUtils.hasText(pageToken)) {
                    builder.pageToken(pageToken);
                }
                GetChatMembersResp resp = client.im().chatMembers().get(builder.build());
                if (!resp.success() || resp.getData() == null) {
                    throw new IllegalStateException("code=" + resp.getCode() + " msg=" + resp.getMsg());
                }
                ListMember[] items = resp.getData().getItems();
                if (items != null) {
                    for (ListMember item : items) {
                        if (item == null || !StringUtils.hasText(item.getMemberId())) {
                            continue;
                        }
                        ids.add(item.getMemberId());
                        String name = item.getName();
                        if (StringUtils.hasText(name)) {
                            List<String> sameName = names.get(name.trim());
                            if (sameName == null) {
                                sameName = new ArrayList<>();
                                names.put(name.trim(), sameName);
                            }
                            // 同名的人都记下来，配置里写一个名字时全部 @
                            sameName.add(item.getMemberId());
                        }
                    }
                }
                if (!Boolean.TRUE.equals(resp.getData().getHasMore())) {
                    break;
                }
                pageToken = resp.getData().getPageToken();
                if (!StringUtils.hasText(pageToken)) {
                    break;
                }
            }
            int ttl = props.getGroupMemberCacheSeconds();
            // 值也包成不可变：openIdsByName 会把列表直接给调用方，避免有人误改缓存
            Map<String, List<String>> frozenNames = new HashMap<>();
            for (Map.Entry<String, List<String>> e : names.entrySet()) {
                frozenNames.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
            }
            memberCache.put(chatId, new MemberSnapshot(
                    Collections.unmodifiableSet(ids),
                    Collections.unmodifiableMap(frozenNames),
                    now + Math.max(ttl, 0) * 1000L));
            log.info("群成员已刷新，共 {} 人，缓存 {} 秒 chatId={}", ids.size(), ttl, chatId);
        } catch (Exception e) {
            // 成功过的群：保留旧名单继续用，不因为一次接口抖动就把过期时间清零、导致每次点击重拉 5 页。
            // 从没成功过的群：旧名单是空的，给 now 让下次点击立刻重试，不能拿空名单一直拒人。
            // 注意不能直接沿用 cached.expireAt：本次往往正是因为它过期才来刷新的，那个时刻已经过去，
            // 沿用等于没改。所以取"原过期时间"和"现在起宽限 30 秒"里更晚的那个。
            int oldSize = cached == null ? 0 : cached.ids.size();
            log.warn("拉群成员列表失败，沿用上次结果（{} 人）chatId={}: {}", oldSize, chatId, e.getMessage());
            Set<String> oldIds = cached == null ? Collections.emptySet() : cached.ids;
            Map<String, List<String>> oldNames = cached == null ? Collections.emptyMap() : cached.names;
            long nextRetry = cached == null ? now
                    : Math.max(cached.expireAt, now + MEMBER_FAILURE_RETRY_MS);
            memberCache.put(chatId, new MemberSnapshot(oldIds, oldNames, nextRetry));
        }
    }

    /**
     * 自检专用：一次拿到群名、成员总人数、一个可用的真人 open_id。
     *
     * 和 {@link #isGroupMember} 的区别是**不碰成员缓存**。那个缓存存 300 秒，
     * 自检如果读缓存，"缓存里恰好有"就会变成假通过——而自检的全部意义
     * 就是"此刻飞书那边到底怎么答"。所以这里每次直连。
     *
     * 两个阶段各留一组错误码：群访问不了和"群能访问但拉不到成员"是两回事，
     * 后者覆盖前者会让排查方向跑偏。
     */
    public ChatProbe chatProfile(String chatId) {
        ChatProbe probe = new ChatProbe();
        if (!StringUtils.hasText(chatId)) {
            probe.setChatErrorMsg("chat-id 是空的");
            return probe;
        }
        try {
            GetChatResp chat = client.im().chat().get(GetChatReq.newBuilder().chatId(chatId).build());
            if (chat.success() && chat.getData() != null) {
                probe.setChatOk(true);
                probe.setChatName(chat.getData().getName());
            } else {
                probe.setChatErrorCode(chat.getCode());
                probe.setChatErrorMsg(chat.getMsg());
                return probe;
            }
        } catch (Exception e) {
            probe.setChatErrorMsg("调用异常：" + e.getMessage());
            return probe;
        }
        // 群能访问才继续拉成员：不在群的时候拉成员必然也失败，多调一次只是多等一次
        try {
            GetChatMembersResp resp = client.im().chatMembers().get(GetChatMembersReq.newBuilder()
                    .chatId(chatId)
                    .memberIdType("open_id")
                    .pageSize(50)
                    .build());
            if (resp.success() && resp.getData() != null) {
                probe.setMembersOk(true);
                probe.setMemberTotal(resp.getData().getMemberTotal());
                probe.setSampleOpenId(firstHuman(resp.getData().getItems()));
            } else {
                probe.setMembersErrorCode(resp.getCode());
                probe.setMembersErrorMsg(resp.getMsg());
            }
        } catch (Exception e) {
            probe.setMembersErrorMsg("调用异常：" + e.getMessage());
        }
        return probe;
    }

    /** 群里第一个"有名字、且是 open_id 类型"的成员，用来试通讯录接口 */
    private String firstHuman(ListMember[] members) {
        if (members == null) {
            return null;
        }
        for (ListMember m : members) {
            if (m != null
                    && StringUtils.hasText(m.getMemberId())
                    && "open_id".equals(m.getMemberIdType())
                    && StringUtils.hasText(m.getName())) {
                return m.getMemberId();
            }
        }
        return null;
    }

    public String defaultChatId() {
        return props.getChatId();
    }

    /**
     * 群探测结果，供自检使用。
     */
    @Data
    public static class ChatProbe {
        private boolean chatOk;
        private String chatName;
        private int chatErrorCode;
        private String chatErrorMsg;
        private boolean membersOk;
        /** 群成员总人数，飞书没返回时是 null */
        private Integer memberTotal;
        /** 用来试通讯录接口的样本成员；群里只有机器人时为 null */
        private String sampleOpenId;
        private int membersErrorCode;
        private String membersErrorMsg;
    }
}
