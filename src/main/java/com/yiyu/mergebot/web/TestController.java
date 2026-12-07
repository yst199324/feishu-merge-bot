package com.yiyu.mergebot.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.service.im.v1.model.ListChat;
import com.lark.oapi.service.im.v1.model.ListChatResp;
import com.yiyu.mergebot.check.SelfCheckReport;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.feishu.CardFactory;
import com.yiyu.mergebot.feishu.ChatRouter;
import com.yiyu.mergebot.feishu.FeishuMessageService;
import com.yiyu.mergebot.feishu.FeishuSender;
import com.yiyu.mergebot.poll.MergeRequestPoller;
import com.yiyu.mergebot.poll.SentCardRecord;
import com.yiyu.mergebot.support.WebhookDebugInfo;
import com.yiyu.mergebot.web.vo.ApiResult;
import com.yiyu.mergebot.web.vo.ChatListVO;
import com.yiyu.mergebot.web.vo.ChatSummaryVO;
import com.yiyu.mergebot.web.vo.LastWebhookVO;
import com.yiyu.mergebot.web.vo.MrListVO;
import com.yiyu.mergebot.web.vo.MrRawVO;
import com.yiyu.mergebot.web.vo.MrSummaryVO;
import com.yiyu.mergebot.web.vo.RepoListVO;
import com.yiyu.mergebot.web.vo.RepoSummaryVO;
import com.yiyu.mergebot.web.vo.ScanResultVO;
import com.yiyu.mergebot.web.vo.SelfCheckReportVO;
import com.yiyu.mergebot.web.vo.TestCardResultVO;
import com.yiyu.mergebot.web.vo.WhoAmIResultVO;
import com.yiyu.mergebot.yunxiao.CommitItem;
import com.yiyu.mergebot.yunxiao.MrItem;
import com.yiyu.mergebot.yunxiao.MrView;
import com.yiyu.mergebot.yunxiao.RepoItem;
import com.yiyu.mergebot.yunxiao.RepoMatcher;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 排错用的几个小接口。
 *
 * **只在 mergebot.test-endpoints=true 时才会被加载。** 默认是 false（不加载），
 * 所以部署到公网后即使 Nginx 没挡住，这几个接口也不存在 —— 这个默认值是刻意的：
 * 漏配 .env 的时候要「安全」，而不是「敞开」。
 * 本地调试：在 .env 里写 TEST_ENDPOINTS=true，别改 yml（那份会被整份覆盖冲掉）。
 *
 * 典型用法：
 *  1. 启动服务，控制台看到"已连接飞书长连接"；
 *  2. 浏览器打开 http://localhost:18123/test/chats 找到群 chat_id，填进 application.yml；
 *  3. 打开 http://localhost:18123/test/card 发一张测试卡片；
 *  4. 在飞书里点"合并"，看服务端日志有没有打出"收到卡片回调"。
 *     有日志 = 长连接和回调都通了，剩下就是云效参数的问题。
 *
 * 端口按部署实际值 18123 写；本地改了 server.port 就换成自己的。
 */
@Slf4j
@RestController
@RequestMapping("/test")
@ConditionalOnProperty(name = "mergebot.test-endpoints", havingValue = "true")
public class TestController {

    private final FeishuMessageService messageService;
    private final FeishuSender sender;
    private final FeishuProperties feishuProps;
    private final CardFactory cardFactory;
    private final YunxiaoClient yunxiao;
    private final ObjectProvider<MergeRequestPoller> poller;
    private final com.yiyu.mergebot.support.WebhookDebugStore webhookDebug;
    private final com.yiyu.mergebot.check.SelfCheckService selfCheck;
    private final ChatRouter chatRouter;
    private final ObjectMapper mapper = new ObjectMapper();

    public TestController(FeishuMessageService messageService,
                          FeishuSender sender,
                          FeishuProperties feishuProps,
                          CardFactory cardFactory,
                          YunxiaoClient yunxiao,
                          ObjectProvider<MergeRequestPoller> poller,
                          com.yiyu.mergebot.support.WebhookDebugStore webhookDebug,
                          com.yiyu.mergebot.check.SelfCheckService selfCheck,
                          ChatRouter chatRouter) {
        this.messageService = messageService;
        this.sender = sender;
        this.feishuProps = feishuProps;
        this.cardFactory = cardFactory;
        this.yunxiao = yunxiao;
        this.poller = poller;
        this.webhookDebug = webhookDebug;
        this.selfCheck = selfCheck;
        this.chatRouter = chatRouter;
    }

    /**
     * 一键自检：把云效令牌、飞书权限、机器人在不在群、按钮回调、Webhook 是否来过
     * 全部查一遍，按「通过 / 待确认 / 需要修 / 跳过」列出来，每项都写清怎么修。
     *
     * 用法（浏览器直接打开就行，不用传任何参数）：
     *   http://127.0.0.1:18123/test/doctor
     *
     * 两个可选参数：
     *   ?card=false   不发测试卡片（默认会发一张到群里）
     *   ?format=json  给脚本用，默认是纯文本
     *
     * 检测全部只读，唯一副作用就是那张自检卡。可以反复跑。
     */
    @GetMapping(value = "/doctor", params = "!format=json")
    public ResponseEntity<String> doctorText(@RequestParam(defaultValue = "true") boolean card) {
        // 字符集必须显式写死：Spring 对 String 默认用 ISO-8859-1，
        // 不指定的话浏览器里中文会变成一片问号
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .body(selfCheck.render(selfCheck.run(card)));
    }

    /**
     * 同一路径的 JSON 形态。拆成两个方法而不是在方法体里 if/else 返回 Object：
     * 一个 URL 两种媒体类型，用 params 条件分开，两边出参各自明确，
     * 免得整个接口被一个 {@code ResponseEntity<Object>} 糊住。
     */
    @GetMapping(value = "/doctor", params = "format=json")
    public ResponseEntity<ApiResult<SelfCheckReportVO>> doctorJson(
            @RequestParam(defaultValue = "true") boolean card) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(ApiResult.ok(SelfCheckReportVO.from(selfCheck.run(card))));
    }

    /**
     * 看最近一次云效 Webhook 到底推了什么过来。
     *
     * 为什么需要：Webhook 那条路最坑的失败是"云效显示推送成功、但没发卡片"——
     * 因为接口无论解析成功还是失败都返回 200（云效要求快速响应）。
     * 这时云效的投递记录是绿的，日志里也只有一条 warn。
     * 这个接口把「收到的原文 + token 是否匹配 + 处理结果」摊开，
     * 一眼就能看出是报文结构变了、还是被动作过滤掉了。
     *
     * 典型结果：
     *   处理结果 = "忽略：不是合并请求事件"  → 云效那边勾错了触发事件
     *   处理结果 = "忽略：action=update"     → 只是推了新提交，本来就不该发卡
     *   处理结果 = "失败：取不到 repoId..."  → 报文结构和代码里的字段映射对不上
     *   处理结果 = "成功：已发卡片..."        → 全通了，没收到就是群或机器人问题
     *   处理结果 = "来源校验失败"            → Secret Token 和 yml 里的不一致
     */
    @GetMapping("/last-webhook")
    public ApiResult<LastWebhookVO> lastWebhook() {
        WebhookDebugInfo info = webhookDebug.latest();
        LastWebhookVO vo = LastWebhookVO.from(info);
        if (vo.getReceivedAt() == null) {
            vo.setHint("还没收到过任何 Webhook。先去云效该 Webhook 上点「测试」，"
                    + "或确认 URL 里的 IP:端口 从公网真能访问到");
        }
        return ApiResult.ok(vo);
    }

    /**
     * 看一眼云效里现在有哪些待合并请求。
     * 这一步只查询、不调飞书，用来确认令牌、组织 ID、仓库 ID 三个值都填对了。
     */
    /**
     * 查某个 open_id 能不能换到姓名。卡片上显示「未知用户」时先跑这个。
     *
     * 用法（openId 从日志的 `openId=ou_xxx` 直接抄）：
     *   curl "127.0.0.1:18123/test/whoami?openId=ou_xxx"
     *
     * 返回飞书原始 code / msg，外加一句"该去做什么"，一次就能分清是：
     *   权限没开通（99991672）、人不在应用可用范围（41050）、还是参数传错。
     */
    @GetMapping("/whoami")
    public ApiResult<WhoAmIResultVO> whoami(@RequestParam(value = "openId", defaultValue = "") String openId) {
        return ApiResult.ok(WhoAmIResultVO.from(messageService.diagnoseUserName(openId)));
    }

    @GetMapping("/mrs")
    public ApiResult<MrListVO> openMergeRequests(@RequestParam String repo) {
        try {
            List<MrSummaryVO> list = new ArrayList<>();
            for (MrItem item : yunxiao.listOpenChangeRequests(repo)) {
                MrView mr = item.getMr();
                MrSummaryVO vo = new MrSummaryVO();
                vo.setMrId(item.getLocalId());
                vo.setTitle(mr.getTitle());
                vo.setSource(mr.getSourceBranch());
                vo.setTarget(mr.getTargetBranch());
                vo.setAuthor(mr.getAuthorName());
                vo.setStatus(mr.getStatus());
                vo.setConflict(mr.conflictText());
                vo.setRequirements(mr.requirementsText());
                list.add(vo);
            }
            MrListVO data = new MrListVO();
            data.setTotal(list.size());
            data.setItems(list);
            return ApiResult.ok(data);
        } catch (Exception e) {
            log.error("查询待合并请求失败", e);
            return ApiResult.fail("查询失败：" + e.getMessage());
        }
    }

    /**
     * 排错用：把云效列表接口的**原文**摊开给你看，不做任何过滤。
     *
     * /test/mrs 返回 count:0 时用这个分辨到底是哪种情况：
     *   1. parsedTotal = 0            → 仓库真的没有合并请求
     *   2. parsedTotal > 0 但没有 TO_BE_MERGED
     *                                 → 数据拿回来了，是 status 的值和预期不一样，
     *                                   看 statusCounts 里到底叫什么，改过滤条件即可
     *   3. parsedTotal > 0 且有 TO_BE_MERGED
     *                                 → 数据没问题，那 /test/mrs 就该有数，
     *                                   说明跑的还是旧 jar
     *
     * 加 &full=true 连原文 JSON 一起返回（默认只在 parsedTotal=0 时返回原文）。
     */
    @GetMapping("/mrs-raw")
    public ApiResult<MrRawVO> openMergeRequestsRaw(@RequestParam String repo,
                                                   @RequestParam(defaultValue = "false") boolean full) {
        String url = yunxiao.changeRequestsUrl(repo);
        MrRawVO data = new MrRawVO();
        data.setUrl(url);
        try {
            String raw = yunxiao.rawGet(url);
            data.setRawLength(raw == null ? 0 : raw.length());
            if (!org.springframework.util.StringUtils.hasText(raw)) {
                data.setHint("云效返回了空内容。检查令牌、组织 ID 是否正确");
                return ApiResult.ok(data);
            }

            fillRawRows(data, findArray(mapper.readTree(raw)));
            applyRawHint(data, raw, full);
            return ApiResult.ok(data);
        } catch (Exception e) {
            log.error("查云效原文失败", e);
            return ApiResult.fail("查云效原文失败（" + url + "）：" + e.getMessage());
        }
    }

    /** 把原文里每条请求摊平成行，同时统计状态分布 */
    private void fillRawRows(MrRawVO data, List<JsonNode> items) {
        // 状态值分布：这是分辨"字段名/枚举值变了"最直接的证据
        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        List<MrRawVO.Row> rows = new ArrayList<>();
        for (JsonNode n : items) {
            // 列表接口用 state，详情接口用 status，两个都打出来，
            // 免得下次又靠猜是哪个字段
            String status = n.path("status").asText("");
            String state = n.path("state").asText("");
            String key = !status.isEmpty() ? status : (!state.isEmpty() ? "(state) " + state : "（两者都没有）");
            statusCounts.merge(key, 1, Integer::sum);

            MrRawVO.Row row = new MrRawVO.Row();
            row.setLocalId(n.path("localId").asText(n.path("iid").asText("")));
            row.setStatus(status);
            row.setState(state);
            row.setSource(n.path("sourceBranch").asText(""));
            row.setTarget(n.path("targetBranch").asText(""));
            row.setTitle(n.path("title").asText(""));
            row.setAuthor(n.path("author").path("name").asText(""));
            rows.add(row);
        }

        data.setParsedTotal(items.size());
        data.setStatusCounts(statusCounts);
        data.setItems(rows);
        // 待合并条数：详情接口的写法（TO_BE_MERGED）和列表接口的写法（state=opened）都算
        data.setOpenCount(statusCounts.getOrDefault("TO_BE_MERGED", 0)
                + statusCounts.getOrDefault("(state) opened", 0));
    }

    /** 按解析结果写一句结论。原文默认只在"什么都没解析出来"时返回，full=true 时一律带上 */
    private void applyRawHint(MrRawVO data, String raw, boolean full) {
        if (data.getParsedTotal() == 0) {
            data.setHint("原文里没找到任何数组元素。云效可能把列表包在别的字段里，"
                    + "看下面 raw 里的结构，把字段名告诉我");
            data.setRaw(raw);
        } else if (data.getOpenCount() == 0) {
            data.setHint("拿到 " + data.getParsedTotal() + " 条数据，但没有一条是待合并状态。"
                    + "若 statusCounts 里全是 merged/closed，说明这个仓库当前确实没有待合并请求");
            if (full) {
                data.setRaw(raw);
            }
        } else {
            data.setHint("有 " + data.getOpenCount() + " 条待合并请求，数据正常。"
                    + "若 /test/mrs 仍是 total=0，说明服务器上跑的还是旧 jar");
            if (full) {
                data.setRaw(raw);
            }
        }
    }

    /**
     * 从云效响应里找出"列表"所在的数组。
     * 云效不同接口/版本包法不一样：裸数组、"data"、"list"、"items"、"result" 都见过。
     * 这里只做定位，不改内容——排错接口要如实反映原文。
     */
    private List<JsonNode> findArray(JsonNode root) {
        List<JsonNode> out = new ArrayList<>();
        if (root == null) {
            return out;
        }
        if (root.isArray()) {
            root.forEach(out::add);
            return out;
        }
        for (String field : new String[]{"data", "list", "items", "result", "changeRequests"}) {
            JsonNode v = root.get(field);
            if (v == null || v.isNull()) {
                continue;
            }
            if (v.isArray()) {
                v.forEach(out::add);
                return out;
            }
            if (v.isObject()) {
                // 形如 {"data":{"list":[...]}} 再往下钻一层
                for (String inner : new String[]{"list", "items", "result", "changeRequests"}) {
                    JsonNode iv = v.get(inner);
                    if (iv != null && iv.isArray()) {
                        iv.forEach(out::add);
                        return out;
                    }
                }
            }
        }
        return out;
    }

    /**
     * 按仓库名或完整路径查仓库 ID。
     *
     * 云效新版页面的地址栏里不带仓库 ID（只有 orgId/组名/仓库名），
     * 而 /test/mrs、合并、查询接口都要 ID，这里反查一次。
     *
     * **仓库名在组织内不唯一**（1998java/source-admin-new 和 test-group/source-admin-new
     * 是两个不同的仓库），所以推荐传完整路径：
     *   /test/repos?path=1998java/source-admin-new
     * 只传名字也能用，但返回可能有多条，每条会标明是 exact 还是 fuzzy，按 path 认。
     *   /test/repos?name=source-admin-new
     * 两个都不传就列出最近活跃的 100 个仓库。
     */
    @GetMapping("/repos")
    public ApiResult<RepoListVO> repositories(@RequestParam(required = false, defaultValue = "") String name,
                                              @RequestParam(required = false, defaultValue = "") String path) {
        try {
            String exactPath = path.trim();
            String exactName = name.trim();

            // 搜索关键字：传了路径就只用最后一段（仓库名）去搜。
            // 不把带 / 的完整路径直接塞进 search 参数，避免 %2F 被网关拦掉；
            // 完整路径的精确匹配在本地做，比依赖服务端的模糊匹配可靠。
            String keyword = RepoMatcher.keyword(exactPath, exactName);

            RepoBuckets buckets = collectRepoMatches(keyword, exactPath, exactName);

            RepoListVO data = new RepoListVO();
            data.setItems(buckets.preferred());
            data.setTotal(data.getItems().size());
            applyRepoHint(data, buckets, exactPath);
            return ApiResult.ok(data);
        } catch (Exception e) {
            log.error("查询仓库列表失败", e);
            return ApiResult.fail("查询仓库列表失败：" + e.getMessage());
        }
    }

    /** 分两桶装：路径完全对上的放 exact，同名但路径对不上的放 fuzzy */
    private RepoBuckets collectRepoMatches(String keyword, String exactPath, String exactName) {
        RepoBuckets buckets = new RepoBuckets();
        for (RepoItem repo : yunxiao.listRepositories(keyword)) {
            boolean exact = exactPath.isEmpty()
                    ? repo.getName() != null && repo.getName().equalsIgnoreCase(exactName)
                    : RepoMatcher.pathEquals(repo, exactPath);

            RepoSummaryVO vo = new RepoSummaryVO();
            vo.setRepoId(repo.getId());
            vo.setName(repo.getName());
            vo.setPath(repo.getPathWithNamespace());
            vo.setMatch(exact ? "exact" : "fuzzy");
            if (repo.isArchived()) {
                vo.setArchived(true);
            }
            (exact ? buckets.exact : buckets.fuzzy).add(vo);
        }
        return buckets;
    }

    /** 按匹配情况写一句怎么抄 repoId 的提示 */
    private void applyRepoHint(RepoListVO data, RepoBuckets buckets, String exactPath) {
        if (data.getItems().isEmpty()) {
            data.setHint("没搜到。换成完整路径再试，如 path=1998java/source-admin-new；"
                    + "或确认令牌有「代码管理-代码仓库-只读」权限");
        } else if (exactPath.isEmpty() && buckets.exact.size() > 1) {
            // 只按名字搜到多个同名仓库：这就是必须带组名的原因
            data.setHint("有 " + buckets.exact.size() + " 个同名仓库，match 都是 exact 但路径不同。"
                    + "改用 path=组名/仓库名 指定，别只看名字抄 repoId");
        } else if (buckets.exact.size() > 1) {
            data.setHint("有 " + buckets.exact.size() + " 个仓库路径完全等于 " + exactPath
                    + "，先看 path 字段确认，再抄 repoId");
        } else if (buckets.exact.isEmpty() && !exactPath.isEmpty()) {
            data.setHint("没有路径完全等于 " + exactPath + " 的仓库，下面是同名仓库。"
                    + "云效返回的 path 不一定和页面地址里的组名一致（可能带命名空间 ID），请按 path 字段认");
        } else if (buckets.exact.isEmpty()) {
            data.setHint("都是模糊匹配结果（match=fuzzy），要精确的请传 path=组名/仓库名");
        }
    }

    /** 仓库匹配的两个桶。传了 path 且能对上时只返回 exact，避免照着重名仓库抄错 ID */
    private static class RepoBuckets {
        final List<RepoSummaryVO> exact = new ArrayList<>();
        final List<RepoSummaryVO> fuzzy = new ArrayList<>();

        List<RepoSummaryVO> preferred() {
            return exact.isEmpty() ? fuzzy : exact;
        }
    }

    /** 不等 60 秒，立刻跑一轮轮询（发卡片） */
    @GetMapping("/scan")
    public ApiResult<ScanResultVO> scanNow() {
        MergeRequestPoller p = poller.getIfAvailable();
        if (p == null) {
            return ApiResult.fail("轮询没开启：把 mergebot.poll.enabled 改成 true");
        }
        try {
            p.scan();
            List<SentCardRecord> records = p.snapshot();
            ScanResultVO data = new ScanResultVO();
            data.setSent(records.size());
            List<ScanResultVO.SentRecordVO> items = new ArrayList<>();
            for (SentCardRecord record : records) {
                ScanResultVO.SentRecordVO vo = new ScanResultVO.SentRecordVO();
                vo.setRepoId(record.getRepoId());
                vo.setLocalId(record.getLocalId());
                vo.setFingerprint(record.getFingerprint());
                items.add(vo);
            }
            data.setItems(items);
            return ApiResult.ok(data);
        } catch (Exception e) {
            log.error("手动轮询失败", e);
            return ApiResult.fail("轮询失败：" + e.getMessage());
        }
    }

    /**
     * 机器人所在的群列表，用来拿 chat_id。
     *
     * 只列第一页 20 个，不翻页；群更多时日志会说明"其余未列出"，
     * 免得有人在这份列表里找不到自己的群，误以为是机器人没进群。
     */
    @GetMapping("/chats")
    public ApiResult<ChatListVO> chats() {
        try {
            ListChatResp resp = messageService.listChats();
            ListChat[] chats = resp.getData().getItems();
            int total = chats == null ? 0 : chats.length;
            boolean hasMore = Boolean.TRUE.equals(resp.getData().getHasMore());
            if (hasMore) {
                log.warn("/test/chats 只列出前 {} 个群，其余群未列出（群太多时请直接在飞书客户端看会话 ID）", total);
            }

            List<ChatSummaryVO> items = new ArrayList<>();
            if (chats != null) {
                for (ListChat chat : chats) {
                    ChatSummaryVO vo = new ChatSummaryVO();
                    vo.setChatId(chat.getChatId());
                    vo.setName(chat.getName());
                    items.add(vo);
                }
            }
            ChatListVO data = new ChatListVO();
            data.setTotal(items.size());
            data.setItems(items);
            if (hasMore) {
                data.setNote("只列出前 " + items.size() + " 个群，其余群未列出；"
                        + "群太多时请直接在飞书客户端看会话 ID");
            }
            return ApiResult.ok(data);
        } catch (Exception e) {
            log.error("查群列表失败", e);
            return ApiResult.fail("查群列表失败：" + e.getMessage());
        }
    }

    /**
     * 发一张测试卡片。
     *
     * 不传 repo / mr（或传 0）→ 发一张纯样式演示卡，用来确认"卡片能不能到群里"；
     * 传了真实的 repo / mr → **内容全部来自云效实时数据**，提交列表和链接都是真的，
     * 点按钮也会真的去合。以前这个方法不管传什么都发演示数据，
     * 卡片上写着"张三 / feature/demo"，拿去验收会被当成 bug，已经改掉。
     */
    @GetMapping("/card")
    public ApiResult<TestCardResultVO> sendTestCard(@RequestParam(defaultValue = "0") String repo,
                                                    @RequestParam(defaultValue = "0") String mr,
                                                    @RequestParam(defaultValue = "测试仓库") String name) {
        try {
            boolean real = StringUtils.hasText(repo) && !"0".equals(repo.trim())
                    && StringUtils.hasText(mr) && !"0".equals(mr.trim());

            MrView view;
            if (real) {
                view = yunxiao.getChangeRequest(repo, mr);
            } else {
                String demo = "{\"title\":\"测试：合并请求通知\",\"sourceBranch\":\"feature/demo\","
                        + "\"targetBranch\":\"test\",\"author\":{\"name\":\"张三\"},"
                        + "\"status\":\"TO_BE_MERGED\",\"conflictCheckStatus\":\"NO_CONFLICT\","
                        + "\"allRequirementsPass\":true,\"detailUrl\":\"\"}";
                view = MrView.of(mapper.readTree(demo));
            }

            List<CommitItem> commits = real
                    ? yunxiao.commitsFor(repo, view.getSourceBranch(), view.getTargetBranch())
                    : null;
            String webUrl = real ? yunxiao.webUrlFor(name, mr, view) : "";

            // 和真实发卡同一套路由：演示卡也按 name（仓库完整路径）决定发到哪个群，
            // 不然拿演示卡验证「前端群能不能收到」时会发现它跑去了默认群
            String chatId = chatRouter.chatIdFor(name);
            if (!StringUtils.hasText(chatId)) {
                return ApiResult.fail("仓库 " + name
                        + " 没有可用的目标群：未命中任何规则，且没配 feishu.chat-id");
            }
            String card = cardFactory.approvalCard(name, repo, mr, view, commits, webUrl, false, chatId);
            String messageId = sender.sendCard(chatId, card);

            TestCardResultVO data = new TestCardResultVO();
            data.setRealData(real);
            data.setCommitCount(commits == null ? 0 : commits.size());
            data.setWebUrl(webUrl);
            data.setMessageId(messageId);
            data.setCardJson(card);
            return ApiResult.ok(data);
        } catch (Exception e) {
            log.error("发测试卡片失败", e);
            return ApiResult.fail("发卡片失败：" + e.getMessage());
        }
    }
}
