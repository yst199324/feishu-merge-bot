package com.yiyu.mergebot.feishu;

import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.yunxiao.CommitItem;
import com.yiyu.mergebot.yunxiao.MrView;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.yiyu.mergebot.feishu.CardJson.blank;
import static com.yiyu.mergebot.feishu.CardJson.button;
import static com.yiyu.mergebot.feishu.CardJson.buttons;
import static com.yiyu.mergebot.feishu.CardJson.card;
import static com.yiyu.mergebot.feishu.CardJson.copyValue;
import static com.yiyu.mergebot.feishu.CardJson.esc;
import static com.yiyu.mergebot.feishu.CardJson.formatTime;
import static com.yiyu.mergebot.feishu.CardJson.headOf;
import static com.yiyu.mergebot.feishu.CardJson.linkButton;
import static com.yiyu.mergebot.feishu.CardJson.linkRow;
import static com.yiyu.mergebot.feishu.CardJson.markdown;
import static com.yiyu.mergebot.feishu.CardJson.nowText;
import static com.yiyu.mergebot.feishu.CardJson.plain;
import static com.yiyu.mergebot.feishu.CardJson.shortTime;
import static com.yiyu.mergebot.feishu.CardJson.toJson;
import static com.yiyu.mergebot.feishu.CardJson.trim;

/**
 * 卡片构造。全部使用卡片 JSON 2.0 结构。
 *
 * 两个关键点（写错就会出现"点了没反应"）：
 *  1. 2.0 结构不再支持 tag=action 的交互模块，按钮直接放进 body.elements；
 *  2. 按钮点击回调必须写在 behaviors 里（type=callback），不是按钮的 value 字段。
 */
@Component
public class CardFactory {

    private final MentionResolver mentionResolver;

    /** 给单元测试用的构造器：没有配置规则时就是一张不带 @ 的普通卡片。 */
    public CardFactory() {
        this.mentionResolver = new MentionResolver(new FeishuProperties());
    }

    @Autowired
    public CardFactory(MentionResolver mentionResolver) {
        this.mentionResolver = mentionResolver;
    }

    /**
     * 待审批卡片（带提交内容和云效链接）。
     *
     * 注意这里**没有"不带 commits"的简化重载**：曾经有一个 4 参数的版本，
     * 签名上写着支持 mr 为 null，方法体里却直接调 mr.mergeable()，
     * 真为 null 就会空指针。反正没人用到，删掉比留着"看着安全其实会炸"强。
     *
     * @param commits 本次带的提交，可为空（查不到就不显示这一段，不影响卡片发出去）
     * @param webUrl  合并请求在云效网页上的地址，可为空（空则回落到详情接口返回的 detailUrl）
     */
    public String approvalCard(String repoName, String repoId, String localId, MrView mr,
                               List<CommitItem> commits, String webUrl) {
        return approvalCard(repoName, repoId, localId, mr, commits, webUrl, false);
    }

    /**
     * @param latestOnly true 表示 commits 里只有"最后一条提交"（来自 Webhook 报文的 last_commit），
     *                   不是完整列表。这时标题写「最近提交」而不是「本次提交（N 个）」，
     *                   并提示总条数——一次推了 5 个提交却只显示 1 条，写"1 个"会让人以为只改了一处。
     */
    public String approvalCard(String repoName, String repoId, String localId, MrView mr,
                               List<CommitItem> commits, String webUrl, boolean latestOnly) {
        return approvalCard(repoName, repoId, localId, mr, commits, webUrl, latestOnly, null);
    }

    /**
     * @param chatId 卡片将发到的群。@ 配置里写的是显示名时，要按这个群的成员名单换成 open_id；
     *               传 null 才回落到默认审批群（自检、演示卡用）。
     */
    public String approvalCard(String repoName, String repoId, String localId, MrView mr,
                               List<CommitItem> commits, String webUrl, boolean latestOnly, String chatId) {
        // 最近一条提交。Webhook 入口传进来的就是报文里的 last_commit（只有一条），**不额外调云效接口**；
        // 把这一行塞进按钮值，结果卡替换原卡片时才能原样保留。
        List<CommitItem> list = commits == null ? new ArrayList<>() : commits;
        String commitBlock = list.isEmpty() ? ""
                : commitsBlock(list, mr == null ? 0 : mr.getAhead(), latestOnly);
        return approvalCardBody(repoName, repoId, localId, mr,
                commitBlock, latestCommitLine(list), webUrl, chatId);
    }

    /**
     * 用按钮带回来的「最近提交」文本恢复待审批卡。
     *
     * 点「取消」、或重复点击发现上次没生效时，服务端手里只有这一行文本，没有完整提交列表。
     * **不能为此再调一次云效接口**：一来多余，二来接口一失败，
     * 恢复出来的卡片就会凭空少一段提交内容——用户看到的就是"点了一下卡片变简单了"。
     */
    public String approvalCardFromCallback(String repoName, String repoId, String localId,
                                           MrView mr, String commitLine, String webUrl) {
        String line = commitLine == null ? "" : commitLine;
        String block = line.isEmpty() ? ""
                : "<font color='grey'>最近提交</font>\n" + esc(line);
        return approvalCardBody(repoName, repoId, localId, mr, block, line, webUrl, null);
    }

    /** 两种来源共用同一套卡片骨架，避免各写一份导致"恢复后的卡片和原卡片不一样" */
    private String approvalCardBody(String repoName, String repoId, String localId, MrView mr,
                                    String commitBlock, String commitLine, String webUrl, String chatId) {
        List<Object> elements = new ArrayList<>();
        elements.add(markdown(summary(repoName, repoId, localId, mr)));
        addMention(elements, repoName, chatId);
        addDescription(elements, mr, commitBlock);

        // 链接优先用 Webhook 报文里云效自己给的（调用方已经解析好传进来），
        // 拿不到才回落到详情接口/本地拼接。提前算好，因为还要塞进按钮值给结果卡用
        String url = blank(webUrl, mr == null ? "" : blank(mr.getDetailUrl(), ""));

        // 按钮区单独一个方法：能不能点的规则比较绕，混在骨架里容易看漏。
        // 链接和最近提交会跟着按钮值带下去，给结果卡透传。
        elements.add(actionButtons(repoName, repoId, localId, mr, commitLine, url));
        addLinkBlock(elements, repoName, url);

        elements.add(markdown("<font color='grey'>机器人自动检查：冲突 "
                + mr.conflictText() + "；卡点 " + mr.requirementsText()
                + behindHint(mr) + "</font>"));
        if (!url.isEmpty()) {
            elements.add(markdown("<font color='grey'>云效链接（点一下在浏览器打开）：" + esc(url) + "</font>"));
        }

        return toJson(card(headTemplate(mr), approvalHeadTitle(mr, repoName), elements));
    }

    /**
     * @ 负责人。标签由 MentionResolver 生成，这里**刻意不经过 esc()**：
     * 卡片里的 at 标签是 <at id="ou_xxx"></at>，转义后飞书只会当成一串普通文字。
     * 只加在待审批卡上：结果卡是同一条消息的原地更新，再 @ 一次属于重复打扰。
     *
     * chatId 为空时按项目路径路由，不能回落默认群：
     * 「点取消 / 重复点击」恢复待审批卡走的就是这条路，它必须和初次发卡用同一个群，
     * 否则配在前端群的人换不到 open_id，恢复出来的卡片会少掉那行 @。
     */
    private void addMention(List<Object> elements, String repoName, String chatId) {
        String targetChatId = blank(chatId, mentionResolver.chatIdFor(repoName));
        String mentions = mentionResolver.atTags(repoName, targetChatId);
        if (!mentions.isEmpty()) {
            elements.add(markdown(mentions));
        }
    }

    /** 说明 + 提交列表。审核的人最先想知道"这个改动是干什么的" */
    private void addDescription(List<Object> elements, MrView mr, String commitBlock) {
        // 没有说明时明确写"未填写"，而不是悄悄省略——省略会让人以为是卡片渲染出了问题
        String desc = trim(mr == null ? null : mr.getDescription(), 200);
        if (!desc.isEmpty()) {
            elements.add(markdown("<font color='grey'>说明</font>\n" + esc(desc)));
        }
        if (!commitBlock.isEmpty()) {
            elements.add(markdown(commitBlock));
        }
    }

    /**
     * 云效链接区：一行两个按钮（主操作「在云效打开」+ 窄一号的「复制」），
     * 下面再留一行灰字原文，想直接看到完整地址的人不用点。
     *
     * 为什么不把 URL 单列一行放在正文而放在最底部：太占地方，大部分时候没人看。
     *
     * 注意：**手机端长按卡片不会选中文字**，弹出的是消息菜单（转发/复制消息链接/置顶），
     * 「复制消息链接」拿到的是 applink.feishu.cn 的飞书消息链接，不是这里这串云效地址。
     * 所以灰字不能写"长按可复制"——早期版本就写错了这句，用户照着长按，复制出来的是一条飞书链接。
     * 真正能复制的是**文本消息**，所以「复制」做成按钮：点了由机器人私聊发一条只有链接的纯文本。
     */
    private void addLinkBlock(List<Object> elements, String repoName, String url) {
        if (!url.isEmpty()) {
            elements.add(linkRow("在云效打开", url, copyValue(repoName, url)));
        }
    }

    /**
     * 待审批卡的头部文案。
     *
     * 头部跟着状态走：已关闭灰、已合并绿、待审批蓝。
     * 群里颜色是"要不要处理"的信号，蓝色待审批配两个灰按钮会自相矛盾。
     */
    private String approvalHeadTitle(MrView mr, String repoName) {
        String mrTitle = mr == null ? "" : blank(mr.getTitle(), "");
        String label = headLabel(mr);
        String headTitle = headOf(label, mrTitle, repoName);
        return label.equals(headTitle) ? "合并请求" + label : headTitle;
    }

    /**
     * 两个操作按钮。请求已终结时**两个都禁用并把拒绝按钮置灰**，
     * 提示语说真实原因（不能再用写死的"存在冲突或卡点未通过"误导人）。
     */
    private Map<String, Object> actionButtons(String repoName, String repoId, String localId,
                                              MrView mr, String commitLine, String url) {
        boolean finished = mr.isFinished();
        // 不再要求 status=TO_BE_MERGED：审核中但无冲突、卡点也过了的请求，云效允许直接合。
        // 只按"终态 / 开发中 / 冲突 / 卡点"四个确定条件判断按钮状态，和点按钮时的校验保持同一口径。
        boolean canMerge = !finished && !mr.isUnderDevelopment()
                && !mr.hasConflict() && mr.isAllRequirementsPass();
        String tips = finished
                ? "合并请求已" + (mr.isClosed() ? "关闭" : "合并") + "，不能再操作"
                : "存在冲突或卡点未通过，不能合并。点拒绝或让提交人处理";

        Map<String, Object> mergeValue = value("merge", repoName, repoId, localId, commitLine, url);
        Map<String, Object> closeValue = value("close", repoName, repoId, localId, commitLine, url);
        Map<String, Object> mergeBtn = button("合并", canMerge ? "primary" : "default", mergeValue);
        Map<String, Object> closeBtn = button("拒绝", finished ? "default" : "danger", closeValue);
        if (!canMerge) {
            mergeBtn.put("disabled", true);
            mergeBtn.put("disabled_tips", plain(tips));
        }
        if (finished) {
            closeBtn.put("disabled", true);
            closeBtn.put("disabled_tips", plain(tips));
        }
        return buttons(mergeBtn, closeBtn);
    }

    /** 头部状态标签 */
    private String headLabel(MrView mr) {
        return mr.isClosed() ? "已关闭" : (mr.isMerged() ? "已合并" : "待审批");
    }

    /** 头部颜色，和结果卡的三色约定一致 */
    private String headTemplate(MrView mr) {
        return mr.isClosed() ? "grey" : (mr.isMerged() ? "green" : "blue");
    }

    /**
     * 本次提交那一段。
     *
     * 两种来源，文案必须区分开，否则会误导审核人：
     *   - 完整列表（调"比较两个分支"接口拿的）：写「本次提交（N 个）」，列前 5 条，多的写"另有 X 个"
     *   - 只有最后一条（Webhook 报文的 last_commit）：写「最近提交」，并明确说总共 N 个
     *
     * 只显示 1 条却写"本次提交（1 个）"是最坏的情况——一次推了 5 个提交，
     * 审核的人会以为只改了一处就点了合并。
     */
    private String commitsBlock(List<CommitItem> commits, int ahead, boolean latestOnly) {
        int total = Math.max(ahead, commits.size());
        StringBuilder sb = new StringBuilder();
        sb.append("<font color='grey'>")
                .append(latestOnly ? "最近提交" : "本次提交（" + total + " 个）")
                .append("</font>\n");

        int show = Math.min(commits.size(), 5);
        for (int i = 0; i < show; i++) {
            CommitItem c = commits.get(i);
            // 不用反引号包提交号：飞书卡片对行内代码的渲染各版本不一样，
            // 万一不认就会把反引号原样显示出来，很难看。用普通文本 + 空格分隔即可
            sb.append(c.getShortId()).append("　").append(esc(c.getMessage()));
            if (!c.getAuthor().isEmpty()) {
                sb.append("　").append(esc(c.getAuthor()));
            }
            sb.append("\n");
        }

        if (latestOnly) {
            // ahead 拿不到（0）时就不提总数，免得写出"共 1 个"这种反而错的话
            if (total > show) {
                sb.append("<font color='grey'>这条合并请求共 ").append(total)
                        .append(" 个提交，点下方链接看全部</font>");
            }
        } else if (total > show) {
            sb.append("<font color='grey'>…另有 ").append(total - show)
                    .append(" 个提交，点下方链接去云效看全部</font>");
        }
        return sb.toString().trim();
    }

    /** 目标分支已经往前走了，提示一句——不拦，但提交人可能要先合并一下目标分支 */
    private String behindHint(MrView mr) {
        if (mr == null || mr.getBehind() <= 0) {
            return "";
        }
        return "；目标分支已前进 " + mr.getBehind() + " 个提交";
    }

    /** 二次确认卡片：合并是不可逆动作，多一次点击换掉一整类误操作 */
    public String confirmCard(String repoName, String repoId, String localId, MrView mr,
                              String commitLine, String webUrl) {
        List<Object> elements = new ArrayList<>();
        elements.add(markdown("**确认要把这个合并请求合进 "
                + esc(blank(mr.getTargetBranch(), "目标分支")) + " 吗？**\n"
                + "项目：" + esc(blank(repoName, "repoId=" + repoId)) + "\n"
                + branchLine(mr) + "\n"
                + "发起人：" + esc(blank(mr.getAuthorName(), "未知")) + "\n"
                + "发起时间：" + esc(formatTime(mr.getCreatedAt()))));

        // 把最近提交和 Webhook 链接继续往下带：确认卡的按钮被点之后，结果卡还要用
        Map<String, Object> okValue = value("merge_ok", repoName, repoId, localId, commitLine, webUrl);
        Map<String, Object> cancelValue = value("cancel", repoName, repoId, localId, commitLine, webUrl);

        elements.add(buttons(
                button("确认合并", "primary_filled", okValue),
                button("取消", "default", cancelValue)));

        // header 也带上标题：合并是不可逆操作，确认时看错请求是最贵的一类错。
        // 大标题里写清楚"确认的是哪一件事"，比正文里描述一百字都顶用。
        // 和其它卡片共用 headOf，截断规则保持一致（按显示宽度，中文算两格）
        return toJson(card("orange", headOf("二次确认", mr.getTitle(), ""), elements));
    }

    /**
     * 通用通知卡：一个标题、几行正文、一行灰色脚注。没有按钮、不承载任何业务数据。
     *
     * 给自检接口用（"能看到这张卡，就说明机器人在群里且能发消息"）。
     * 放在这里而不是让调用方自己拼字符串，是因为卡片结构必须只有一处源头：
     * 之前自检卡手拼的是 1.0 结构（header + elements），业务卡是 2.0（body.elements），
     * 两套并存时飞书一旦收紧 1.0，就会出现"业务卡正常、自检卡发不出去"这种怪事。
     *
     * @param lines    正文，每行一条，内容按 markdown 渲染（可含 **加粗**）
     * @param footNote 脚注，灰色小字；为空则不显示
     */
    public String noticeCard(String title, List<String> lines, String footNote) {
        List<Object> elements = new ArrayList<>();
        for (String line : lines) {
            elements.add(markdown(line));
        }
        if (!blank(footNote, "").isEmpty()) {
            elements.add(markdown("<font color='grey'>" + esc(footNote) + "</font>"));
        }
        return toJson(card("blue", title, elements));
    }

    /**
     * 结果卡：把一次操作的结果回写到卡片上。
     *
     * 四个设计点，都是踩过坑之后定下来的：
     *  1. **header 是「结果 · 标题」**。群消息列表只显示这一行，
     *     以前只写"操作成功"，刷过去之后完全不知道是哪条请求被合了；
     *  2. **已合并绿、已拒绝灰、失败红**。拒绝是正常决策不是异常，不能用黄/红；
     *  3. **正文第一行是结果**（加粗+着色），紧跟着是完整标题——
     *     header 里的标题会被截断到 24 字，正文这条给全的；
     *  4. **链接不占正文版面**：底部一行「去云效查看」+ 小号「复制」，再跟一行灰字原文。
     *     灰字后面不能写"长按可复制"——手机端长按卡片是消息菜单，复制到的是飞书链接，
     *     真要复制得点「复制」，由机器人私聊发一条纯文本。
     *
     * @param kind   这次是什么结果，决定头部文字和颜色
     * @param message 结果说明，如「已合并进 test」
     */
    public String resultCard(String repoName, String taskTitle, ResultKind kind, String operator,
                             String message, MrView mr, String detailUrl, String commitLine) {
        List<Object> elements = new ArrayList<>();
        elements.add(markdown(resultHead(kind, message, taskTitle, commitLine)));
        elements.add(markdown(resultDetail(repoName, operator, mr)));

        String url = blank(detailUrl, mr == null ? "" : blank(mr.getDetailUrl(), ""));
        if (!url.isEmpty()) {
            // 结果卡和待审批卡用同一套按钮行：打开 + 复制。
            // 结果卡虽然不能再操作了，但"把链接捞到电脑上看"这个需求一样有
            elements.add(linkRow("去云效查看", url, copyValue(repoName, url)));
            elements.add(markdown("<font color='grey'>云效链接（点一下在浏览器打开）：" + esc(url) + "</font>"));
        }

        return toJson(card(kind.getColor(), headOf(kind.getLabel(), taskTitle, repoName), elements));
    }

    /** 结果卡上半段：结论、完整标题、最近提交。正文的标题不截断，header 放不下就用这里看全 */
    private String resultHead(ResultKind kind, String message, String taskTitle, String commitLine) {
        StringBuilder sb = new StringBuilder();
        // 结果行放最前面。加「结果：」标签是有意的：不带标签时，
        // 一行彩色加粗的字容易被误读成标题，而它其实是操作结论。
        // 值保留加粗 + 按状态着色，标签本身用普通字重。
        sb.append("结果：**<font color='").append(kind.getColor()).append("'>")
                .append(esc(message)).append("</font>**\n");
        // 完整标题，**不截断**——header 那行放不下是必然的，正文就是用来看全的
        if (!blank(taskTitle, "").isEmpty()) {
            sb.append("标题：**").append(esc(taskTitle)).append("**\n");
        }
        // 最近提交紧跟标题下一行。用的是 Webhook 报文里的 last_commit，
        // 由按钮值透传过来，**不额外调云效接口**（合并后源分支可能已删，也查不到）
        if (!blank(commitLine, "").isEmpty()) {
            sb.append("\n<font color='grey'>最近提交</font>\n")
                    .append(esc(commitLine)).append("\n");
        }
        return sb.append("\n").toString().trim();
    }

    /** 结果卡下半段：项目、分支、发起人、处理人（谁在什么时候点的） */
    private String resultDetail(String repoName, String operator, MrView mr) {
        StringBuilder sb = new StringBuilder();
        sb.append("项目：").append(esc(blank(repoName, "未知"))).append("\n");
        if (mr != null) {
            sb.append(branchLine(mr)).append("\n");
            // 发起时间和发起人并一行，省一行版面
            sb.append("发起人：").append(esc(blank(mr.getAuthorName(), "未知")))
                    .append(" · ").append(esc(shortTime(mr.getCreatedAt()))).append("\n");
        }
        // 谁在什么时候处理的。以前只有发起时间，回看时对不上"是哪次点的"
        sb.append("处理：").append(esc(blank(operator, "未知")))
                .append(" · ").append(esc(nowText()));
        return sb.toString();
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 按钮回传参数。repo / mr / name 直接塞进按钮，点击时原样带回，
     * 服务端就不用维护"卡片消息 id -> 合并请求"的对应表。
     */
    /**
     * 按钮的回调值。
     *
     * `commit` 是「最近提交」那一行，`url` 是 Webhook 报文里云效自己给的合并请求链接。
     * 为什么要把展示用的东西塞进按钮值：结果卡是**整张替换**原卡片的，服务端没有旧卡片内容，
     * 而合并之后源分支可能已删、详情接口也可能不再返回链接字段。
     * 让按钮带回来，结果卡才能原样保留，且不额外调任何接口、不靠本地拼地址猜。
     */
    private Map<String, Object> value(String act, String repoName, String repoId, String localId,
                                      String commitLine, String webUrl) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("act", act);
        v.put("repo", repoId);
        v.put("mr", localId);
        v.put("name", repoName == null ? "" : repoName);
        v.put("commit", commitLine == null ? "" : commitLine);
        v.put("url", webUrl == null ? "" : webUrl);
        return v;
    }

    /** 只取最后一条提交，一行。结果卡要显示的就是这一行，不带整段列表 */
    private String latestCommitLine(List<CommitItem> commits) {
        if (commits == null || commits.isEmpty()) {
            return "";
        }
        CommitItem c = commits.get(0);
        String line = (blank(c.getShortId(), "") + "　" + blank(c.getMessage(), "")
                + "　" + blank(c.getAuthor(), "")).trim();
        // 三个字段都空时会拼出两个全角空格，绝不能当成"有提交"塞进卡片，
        // 否则会渲染出一行「最近提交」下面只有空格的怪东西
        return line.replace("\u3000", "").trim().isEmpty() ? "" : line;
    }

    /**
     * 卡片正文。
     *
     * 标题不在这里——它已经放到 header 大字位置了，正文再写一遍是重复。
     * 「从哪个分支合到哪个分支」必须一眼能看见：
     * 目标分支是提交人自己选的，可能是 master，看到不是 test 就直接点拒绝。
     *
     * 分支单独占一行、用箭头连起来，别拆成两行——拆开后看不出"谁合到谁"。
     */
    /**
     * 分支行，三类卡片共用：源分支蓝色、目标分支绿色，**都加粗**。
     *
     * 颜色表示"方向"：蓝=从哪来，绿=合到哪去，一眼看出箭头两头不是同一个东西。
     * 必须连在一行、用箭头接起来——拆成两行就看不出"谁合到谁"。
     */
    private String branchLine(MrView mr) {
        return "分支：<font color='blue'>**" + esc(blank(mr.getSourceBranch(), "未知"))
                + "**</font> → <font color='green'>**"
                + esc(blank(mr.getTargetBranch(), "未知")) + "**</font>";
    }

    private String summary(String repoName, String repoId, String localId, MrView mr) {
        return "项目：" + esc(blank(repoName, "repoId=" + repoId)) + "\n"
                + branchLine(mr) + "\n"
                + "发起人：" + esc(blank(mr.getAuthorName(), "未知")) + "\n"
                + "发起时间：" + esc(formatTime(mr.getCreatedAt())) + "\n"
                + "编号：" + esc(localId) + "　状态：" + esc(mr.getStatus());
    }

}
