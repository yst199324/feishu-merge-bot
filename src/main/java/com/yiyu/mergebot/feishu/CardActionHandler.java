package com.yiyu.mergebot.feishu;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.event.cardcallback.P2CardActionTriggerHandler;
import com.lark.oapi.event.cardcallback.model.CallBackCard;
import com.lark.oapi.event.cardcallback.model.CallBackToast;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerData;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.support.AuditEntry;
import com.yiyu.mergebot.support.AuditLog;
import com.yiyu.mergebot.support.IdempotentStore;
import com.yiyu.mergebot.support.MrLocks;
import com.yiyu.mergebot.support.Texts;
import com.yiyu.mergebot.yunxiao.MrView;
import com.yiyu.mergebot.yunxiao.YunxiaoClient;
import com.yiyu.mergebot.yunxiao.YunxiaoException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 卡片按钮点击回调处理。
 *
 * 按实际执行顺序，一共六道关，缺一层都会出问题：
 *  1. 通道层：走长连接，服务主动连出去，飞书借着这条连接推事件，不需要验签；
 *  2. 人员层：白名单 + 本群成员。卡片发在群里，不校验等于谁拿到卡片都能合代码；
 *  3. 串行层：按合并请求加锁，同一条请求同时只允许一次操作（`MrLocks`）；
 *  4. 幂等层：同一张卡片的同一个动作只执行一次，防飞书重推和连点；
 *  5. 状态层：点之前重查一次 MR。卡片可能是半小时前发的，这期间代码可能又变了；
 *  6. 结果层：结果回写到卡片，群里所有人看到同一个结论，也不会有人再点。
 *
 * ⚠️ 第 3 层一定在第 4 层之前。反过来的话，拿锁失败也会消耗幂等名额，
 * 用户按提示再点一次就会被误判成"重复请求"，而实际一次都没执行。
 *
 * 例外只有一个：**「复制」** 是只读动作（把卡片上的链接私发回点击人），
 * 在分发表里提前返回，不走 2~4 层。它不改云效任何数据，重复点也只是再发一条私聊。
 *
 * 另一个必须知道的设计：**云效暂时联系不上时，卡片一个字都不动**（只弹一句提示）。
 * 以前会换成红色失败卡、按钮消失，服务恢复后那张卡就永久废了，只能去云效手工操作。
 * 出口统一在 {@link #respondServiceUnavailable}，但只能用"确定什么都没发生"的那几处——
 * 调过写接口之后的失败必须换卡，否则会出现二次合并（见 doMerge 里的注释）。
 */
@Slf4j
@Component
public class CardActionHandler extends P2CardActionTriggerHandler {

    private final FeishuProperties props;
    private final CardFactory cardFactory;
    private final YunxiaoClient yunxiao;
    private final FeishuMessageService messageService;
    private final FeishuSender sender;
    private final IdempotentStore idempotent;
    private final MrLocks mrLocks;
    private final AuditLog auditLog;
    /**
     * 按项目路径算目标群。
     *
     * 所有「群」的判断都以它为准：权限校验用哪个群的名单、令牌提醒发到哪个群、
     * 卡片发到哪个群，必须是同一套口径。用回调里的群或者默认群都会在配置变更后对不上。
     */
    private final ChatRouter chatRouter;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 令牌问题提醒的最小间隔：一小时内只往群里发一次，避免连点几次刷屏 */
    private static final long AUTH_ALERT_INTERVAL_MS = 3600 * 1000L;
    private volatile long lastAuthAlertAt;

    /**
     * 云效暂时联系不上时的统一提示。
     *
     * 措辞要交代三件事，缺一件用户就会重复点：谁出问题了（云效）、这次有没有执行（没有）、
     * 接下来怎么办（稍等再点）。原来弹的是"处理失败：连接被拒"这类原始报错，
     * 看着像系统坏了，审批人会跑去云效手工操作。
     */
    private static final String SERVICE_UNAVAILABLE_HINT = "云效暂时联系不上，这次没有执行，稍等一会儿再点";

    /**
     * 点击处理走到了哪一步。
     *
     * <p>为什么不用字符串：这个值同时干两件事 —— 记审计日志（给人看），
     * 以及<b>守护 7.5 的安全边界</b>（「只有查详情这一步失败才允许不换卡」、
     * 「调过写接口之后不许撤幂等」）。用字符串时，哪天有人为了统一文案把
     * "确认合并结果"改成别的写法，判断就再也不命中 —— 编译通过、语义看着也合法，
     * 但写接口成功之后会把幂等登记撤掉，用户再点一次就是二次合并。</p>
     *
     * <p>换成枚举后，改名是重构动作（编译器帮你查全），漏写分支也看得出来。
     * {@code label} 只进日志和提示文案，措辞随便改，不影响任何判断。</p>
     */
    private enum Step {
        /** 刚进来，校验还没做完 */
        VALIDATING("校验点击"),
        /** 正在重查云效详情。**只有这一步失败才允许"不换卡"** */
        LOADING_MR("查详情"),
        /** 合并接口已经调过，结果未知 */
        MERGE_CALLED("调用云效合并接口"),
        /** 合并接口已返回，正在确认最终状态 */
        CONFIRMING("确认合并结果"),
        /** 关闭接口已经调过，结果未知 */
        CLOSE_CALLED("调用云效关闭接口");

        private final String label;

        Step(String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    public CardActionHandler(FeishuProperties props,
                             CardFactory cardFactory,
                             YunxiaoClient yunxiao,
                             FeishuMessageService messageService,
                             FeishuSender sender,
                             IdempotentStore idempotent,
                             MrLocks mrLocks,
                             AuditLog auditLog,
                             ChatRouter chatRouter) {
        this.props = props;
        this.cardFactory = cardFactory;
        this.yunxiao = yunxiao;
        this.messageService = messageService;
        this.sender = sender;
        this.idempotent = idempotent;
        this.mrLocks = mrLocks;
        this.auditLog = auditLog;
        this.chatRouter = chatRouter;
    }

    @Override
    public P2CardActionTriggerResponse handle(P2CardActionTrigger event) throws Exception {
        P2CardActionTriggerResponse resp = new P2CardActionTriggerResponse();
        // 声明在 try 外面，兜底 catch 里也要能写进审计日志
        AuditEntry audit = null;
        try {
            P2CardActionTriggerData data = event.getEvent();
            if (data == null) {
                resp.setToast(toast("error", "回调内容为空"));
                return resp;
            }

            CallbackParams p = parseParams(data);
            // 先建记录，**刻意先不查姓名**：查姓名要打飞书通讯录接口，
            // 没通过权限校验的点击不该浪费那一次调用。先用 id 末 6 位占位，通过后再补真名。
            audit = new AuditEntry(p.act, "未知用户（" + tail6(p.openId) + "）", p.openId, p.chatId,
                    p.messageId, p.repoName, p.repoId, p.localId, p.commitLine, p.webUrl);
            // 起点日志：后面每一条都带同一个 trace，能直接串起来
            audit.step("收到点击", "act=" + p.act + " openId=" + tail6(p.openId)
                    + " 项目=" + p.repoName + " mr=" + p.localId + " 消息=" + p.messageId);

            // 「复制」只把卡片上已有的链接私发回点击人：不改任何数据、也不需要仓库和请求编号，
            // 所以提前分出去，不走人员/参数校验——卡片被转发出去之后，
            // 谁点都只是拿到他自己屏幕上就能看到的那个地址，和读卡片同等权限。
            // 合并、拒绝这些写操作一个都不放过 checkClickable。
            if ("copy".equals(p.act)) {
                return copyLink(resp, audit, p.openId);
            }

            String targetChatId = resolveTargetChat(p);
            if (!checkClickable(audit, resp, p.openId, p.act, p.repoId, p.localId, targetChatId)) {
                return resp;   // 不通过的原因已经写进 toast、日志和审计
            }

            // 人员和参数都过了，这时才值得花一次飞书接口查姓名（有 10 分钟缓存兜着）
            audit.operator(messageService.displayName(p.openId));

            return dispatchAction(resp, audit, p);
        } catch (Exception e) {
            return handleError(resp, audit, e);
        }
    }

    /** 卡片回调里我们用到的全部字段，避免 handle 里散落十几个局部变量 */
    private static class CallbackParams {
        String openId = "";
        String messageId = "";
        String chatId = "";
        String act = "";
        String repoId = "";
        String localId = "";
        String repoName = "";
        String commitLine = "";
        String webUrl = "";
    }

    private CallbackParams parseParams(P2CardActionTriggerData data) {
        CallbackParams p = new CallbackParams();
        p.openId = data.getOperator() == null ? "" : data.getOperator().getOpenId();
        p.messageId = data.getContext() == null ? "" : data.getContext().getOpenMessageId();
        p.chatId = data.getContext() == null ? "" : data.getContext().getOpenChatId();

        Map<String, Object> value = data.getAction() == null || data.getAction().getValue() == null
                ? Collections.<String, Object>emptyMap()
                : data.getAction().getValue();
        p.act = str(value.get("act"));
        p.repoId = str(value.get("repo"));
        p.localId = str(value.get("mr"));
        p.repoName = str(value.get("name"));
        // 待审批卡上的「最近提交」那一行，由按钮值带回来。结果卡是整张替换的，
        // 服务端没有旧卡片内容，只能靠这个字段把它带过来（不额外调云效接口）
        p.commitLine = str(value.get("commit"));
        // Webhook 报文里云效自己给的链接，结果卡的「去云效查看」直接用它
        p.webUrl = str(value.get("url"));
        return p;
    }

    /**
     * 群 ID 一律按项目路径算，不用回调里的群、更不用默认群：
     * 卡片发到哪个群、权限按哪个群的名单校验、@ 人按哪个群的名单换 open_id，
     * 三处必须是同一套口径。配置改了群之后，老卡片也不会拿老群的身份继续点。
     * 回调自带的群只留在审计里用于排查。
     */
    private String resolveTargetChat(CallbackParams p) {
        String targetChatId = chatRouter.chatIdFor(p.repoName);
        if (StringUtils.hasText(p.chatId) && StringUtils.hasText(targetChatId)
                && !p.chatId.equals(targetChatId)) {
            log.warn("回调所在群与项目路由结果不一致，按路由结果校验 repo={} 回调群={} 路由群={}",
                    p.repoName, p.chatId, targetChatId);
        }
        return targetChatId;
    }

    /** 动作分发。校验已经全部做完，这里只负责把动作交给对应的处理方法 */
    private P2CardActionTriggerResponse dispatchAction(P2CardActionTriggerResponse resp,
                                                       AuditEntry audit, CallbackParams p) throws Exception {
        switch (p.act) {
            case "merge":
                return showConfirmCard(resp, audit, p.repoName, p.repoId, p.localId);
            case "cancel":
                return restoreApprovalCard(resp, audit, p.repoName, p.repoId, p.localId);
            case "merge_ok":
                return doMerge(resp, audit, p.repoName, p.repoId, p.localId, p.act);
            case "close":
                return doClose(resp, audit, p.repoName, p.repoId, p.localId, p.act);
            default:
                audit.stepFail("动作分发", "未知操作 act=" + p.act);
                auditLog.write(audit.result("忽略", "未知操作 act=" + p.act));
                resp.setToast(toast("warning", "未知操作：" + p.act));
                return resp;
        }
    }

    /**
     * 兜底异常。
     *
     * 落到这一层的基本是"点合并 / 点取消"在查详情时失败：这两个动作还没登记幂等，
     * 也就没有登记要撤，卡片保持原样即可（飞书收到空 card 就不动原卡片）。
     * 云效暂时联系不上时给统一提示，其余异常保留原始报错——排查时那句原文最有用。
     */
    private P2CardActionTriggerResponse handleError(P2CardActionTriggerResponse resp,
                                                    AuditEntry audit, Exception e) {
        boolean unavailable = isServiceUnavailable(e);
        if (audit != null) {
            audit.stepError("处理回调", rootMessage(e), e);
            auditLog.write(audit.result(unavailable ? "未执行" : "异常",
                    unavailable
                            ? "云效暂时联系不上，本次没有执行：" + rootMessage(e)
                            : "处理过程中抛异常：" + rootMessage(e)));
        } else {
            // 连 AuditEntry 都没建起来就挂了，只能打一条不带 trace 的
            log.error("处理卡片回调失败（还没建起审计记录就抛异常）", e);
        }
        resp.setToast(toast("error",
                unavailable ? SERVICE_UNAVAILABLE_HINT : "处理失败：" + rootMessage(e)));
        return resp;
    }

    /**
     * 点按钮的第一道闸：这个人能不能点、卡片参数全不全。
     *
     * 抽成一个方法是为了让 handle() 只管"分发"，不堆校验细节；
     * 以后要加"这个仓库是否允许操作"之类的判断，只改这里一处。
     *
     * @return true = 可以继续往下走。false 时 toast、日志、审计都已经写好
     */
    private boolean checkClickable(AuditEntry audit, P2CardActionTriggerResponse resp,
                                   String openId, String act, String repoId, String localId,
                                   String chatId) {
        if (!allowed(openId, chatId)) {
            audit.stepFail("权限校验", "该用户既不在白名单、也不在卡片所在群");
            auditLog.write(audit.result("拒绝", "该用户既不在白名单、也不在卡片所在群"));
            resp.setToast(toast("error", "你没有合并权限。你的 open_id 是 " + openId));
            return false;
        }
        if (!StringUtils.hasText(act) || !StringUtils.hasText(repoId) || !StringUtils.hasText(localId)) {
            audit.stepFail("参数校验", "卡片回传的 act/repo/mr 有空值");
            auditLog.write(audit.result("拒绝", "卡片参数缺失 act/repo/mr 有空值"));
            resp.setToast(toast("error", "卡片参数缺失，请让提交人重新发起合并请求"));
            return false;
        }
        return true;
    }

    /**
     * 点「复制」：把云效链接**私聊**发给点的人。
     *
     * 为什么要绕这一圈，而不是在卡片上直接复制：卡片里的文字在手机端不可选中，
     * 长按弹出的是消息菜单，「复制消息链接」复制到的是 applink.feishu.cn 的飞书链接，
     * 不是云效地址。唯一能真正复制出原文的是普通文本消息，所以由机器人发一条。
     *
     * 三个说法上的取舍：
     *  - **发私聊不发群里**：群里发会刷屏，链接别人也未必想要一份；
     *  - **只发链接本身**：文本消息是整条复制的，带上标题就会连标题一起抄走；
     *  - **不改卡片**：复制是只读动作，卡片保持原样，群里其他人看到的还是那张待审批卡。
     */
    private P2CardActionTriggerResponse copyLink(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                 String openId) {
        if (!StringUtils.hasText(openId)) {
            audit.stepFail("复制链接", "回调里没有操作人的 open_id");
            auditLog.write(audit.result("未执行", "拿不到操作人 open_id，没法私聊"));
            resp.setToast(toast("error", "识别不出点击人，没法私聊发给你"));
            return resp;
        }
        String url = audit.getWebUrl();
        if (!StringUtils.hasText(url)) {
            audit.stepFail("复制链接", "这张卡片上没有云效链接");
            auditLog.write(audit.result("未执行", "卡片上没有云效链接（老卡片，或云效没返回链接）"));
            resp.setToast(toast("warning", "这张卡片上没有链接，去云效里打开吧"));
            return resp;
        }
        if (!sender.sendTextToUser(openId, url)) {
            audit.stepFail("复制链接", "私聊发文本失败 openId=" + tail6(openId));
            auditLog.write(audit.result("失败", "私聊发链接失败：机器人可能发不了这个人的私聊"));
            resp.setToast(toast("error", "私聊发送失败，可先点左边按钮打开，再从浏览器地址栏复制"));
            return resp;
        }
        audit.step("复制链接", "已私聊发给 openId=" + tail6(openId));
        // 成功也记一条：以后要查"谁什么时候拿走过这个链接"，日志里有据
        auditLog.write(audit.result("已复制", "链接已私聊发给点击人"));
        resp.setToast(toast("success", "已发到私聊，长按那条消息即可复制"));
        return resp;
    }

    /** 点「合并」：只弹确认卡，一行代码都不动。合并是不可逆动作，必须再确认一次 */
    private P2CardActionTriggerResponse showConfirmCard(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                        String repoName, String repoId, String localId)
            throws Exception {
        MrView mr = yunxiao.getChangeRequest(repoId, localId);
        audit.title(mr.getTitle()).branches(mr.branchText());
        audit.step("弹出确认卡", "状态=" + mr.getStatus() + " 分支=" + mr.branchText());
        auditLog.write(audit.result("已弹确认卡", "等人点确认合并，未做任何变更"));
        setCard(resp, cardFactory.confirmCard(repoName, repoId, localId, mr,
                audit.getLatestCommit(), audit.getWebUrl()));
        return resp;
    }

    /**
     * 点「取消」：把卡片换回待审批态。
     *
     * 内容和初次发卡保持一致，否则会出现"刚发的卡片有提交列表、点一下取消就没了"的怪异现象。
     */
    private P2CardActionTriggerResponse restoreApprovalCard(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                            String repoName, String repoId, String localId)
            throws Exception {
        MrView mr = yunxiao.getChangeRequest(repoId, localId);
        audit.title(mr.getTitle()).branches(mr.branchText());
        audit.step("取消合并", "卡片回到待审批");
        auditLog.write(audit.result("已取消", "卡片回到待审批状态，云效没有变更"));
        setCard(resp, cardFactory.approvalCardFromCallback(repoName, repoId, localId, mr,
                audit.getLatestCommit(), resultUrl(audit, repoName, localId, mr)));
        resp.setToast(toast("info", "已取消"));
        return resp;
    }

    private P2CardActionTriggerResponse doMerge(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                String repoName, String repoId, String localId,
                                                String act) throws Exception {
        String messageId = audit.getMessageId();
        String operator = audit.getOperator();

        // ★ 顺序不能动：**先拿锁，再登记幂等**。
        // 反过来（原来就是反的）会出这种事：拿锁失败只弹一句"正在处理中"、卡片和按钮都不变，
        // 但幂等名额已经被占掉；用户按提示再点一次，就被当成"重复请求"直接返回，
        // 而这一次其实压根没执行。两个人同时点时最容易被当成"已经合过了"。
        ReentrantLock lock = mrLocks.of(repoId, localId);
        if (!lock.tryLock()) {
            // 这次根本没执行，也要留审计痕迹——不然"点了没反应"查不出原因
            audit.stepFail("加锁", "同一条请求正在处理中（已被另一次操作加锁）");
            auditLog.write(audit.result("未执行", "同一条请求正在处理中（已被另一次操作加锁）"));
            resp.setToast(toast("warning", "这个合并请求正在处理中，请稍候再点"));
            return resp;
        }
        String idemKey = dupKey(messageId, repoId, localId, act);
        // 记录"当前正在做哪一步"。掉进 catch 时靠它把失败精确归到步骤上，
        // 免得所有异常都被记成"合并失败"，把排查带到错误的代码位置。
        // 用枚举而不是字符串：这个值还守着 7.5 的安全边界（见上面 Step 的说明）
        Step step = Step.VALIDATING;
        try {
            // 幂等层：飞书回调超时会重推，同一张卡片的同一个动作只执行一次。
            // 用按钮专用有效期（60 秒）：飞书重推都在秒级，窗口太长会让
            // "确认合并结果"失败后想重试的人被自己半小时前的记录挡住。
            // 过期也不会重复合并——后面还有锁和"落笔前重查状态"两层兜底。
            if (!idempotent.firstTime(idemKey, IdempotentStore.CLICK_TTL_MILLIS)) {
                return alreadyHandled(resp, audit, idemKey, repoId, localId, true);
            }

            // 状态层：卡片可能是半小时前发的，落笔前必须重查一次
            step = Step.LOADING_MR;
            MrView mr = yunxiao.getChangeRequest(repoId, localId);
            audit.title(mr.getTitle()).branches(mr.branchText());
            audit.step(step.label(), "状态=" + mr.getStatus() + " 分支=" + mr.branchText()
                    + " 冲突=" + mr.conflictText());

            // 别人已经在云效把请求关掉/合掉了：这是正常终态，不是操作失败
            ResultKind finished = finishedKind(mr);
            if (finished != null) {
                return finishedResult(resp, audit, mr, finished);
            }

            String reason = notMergeableReason(mr);
            if (reason != null) {
                return fail(resp, audit, mr, "未执行", reason);
            }

            step = Step.MERGE_CALLED;
            audit.step(step.label(), "mr=" + localId);
            yunxiao.merge(repoId, localId);

            step = Step.CONFIRMING;
            return finishMerge(resp, audit, repoName, repoId, localId, operator);
        } catch (YunxiaoException e) {
            return handleMergeFailure(resp, audit, step, idemKey, repoId, localId, e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 合并失败：按"失败发生在哪一步"决定撤不撤幂等、换什么卡。
     *
     * ⚠️ 安全边界（设计文档 7.5），别为了"体验统一"改掉：
     * 只有"查详情"阶段且是"云效暂时联系不上"时，才允许走"不换卡、可重试"的统一出口——
     * 那一刻连状态都没读到，可以确定什么都没发生。
     * 下面所有分支（尤其是"确认合并结果"）都必须换卡：只要调用过写接口（合并、关闭），
     * 结果就是未知的，留一张还能点的卡片给用户，他再点一次就是二次合并。
     */
    private P2CardActionTriggerResponse handleMergeFailure(P2CardActionTriggerResponse resp,
                                                           AuditEntry audit, Step step, String idemKey,
                                                           String repoId, String localId, YunxiaoException e)
            throws Exception {
        if (step == Step.LOADING_MR && e.isServiceUnavailable()) {
            return respondServiceUnavailable(resp, audit, idemKey, step.label(), e);
        }
        // 用 step 变量把失败精确归到"哪一步"，比给每段套 try-catch 干净，
        // 也不会出现"查详情失败却记成合并失败"这种把排查带偏的情况
        audit.stepError(step.label(), rootMessage(e), e);
        // 只有"查详情"阶段能确定什么都没发生，才撤销登记。
        // 调过合并接口之后（MERGE_CALLED / CONFIRMING）结果未知，保留登记：
        // 万一同一个回调被重推、或有人从旧卡片再点，会走 alreadyHandled 按云效真实状态
        // 给结论，不会再合一次。
        // 注意这时卡片会被换成失败卡、按钮消失，用户只能去云效核对——这是有意的：
        // 结果未知时留一个还能点的按钮，等于把二次合并的机会递到他手上。
        if (step == Step.LOADING_MR) {
            idempotent.forget(idemKey);
            return fail(resp, audit, MrView.of(null), "失败", "查合并请求详情失败：" + rootMessage(e));
        }
        if (step == Step.CONFIRMING) {
            return fail(resp, audit, MrView.of(null), "失败",
                    "合并接口已返回成功，但确认状态时出错：" + rootMessage(e) + "，请去云效确认是否已合并");
        }
        return failOnYunxiao(resp, audit, repoId, localId, e);
    }

    /**
     * 合并后的收尾：确认状态、写审计、把卡片换成结果卡。
     *
     * 抽出来的原因：doMerge 已经要管锁、幂等、状态校验、调接口，
     * 再把"确认 + 出结果"塞进去就超过一屏了，读的人容易漏掉分支。
     */
    private P2CardActionTriggerResponse finishMerge(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                    String repoName, String repoId, String localId,
                                                    String operator) throws Exception {
        MrView latest = confirmMerged(repoId, localId);
        if (!latest.isMerged()) {
            return fail(resp, audit, latest, "失败", "合并接口返回成功，但状态仍是 " + latest.getStatus());
        }
        audit.title(latest.getTitle()).branches(latest.branchText())
                .result("成功", "已合并进 " + latest.getTargetBranch());
        audit.step("合并完成", "状态=MERGED 耗时=" + audit.costMs() + "ms");
        auditLog.write(audit);
        resp.setToast(toast("success", "已合并"));
        setCard(resp, cardFactory.resultCard(repoName, latest.getTitle(), ResultKind.MERGED, operator,
                "已合并进 " + latest.getTargetBranch(), latest,
                resultUrl(audit, repoName, localId, latest), audit.getLatestCommit()));
        return resp;
    }

    /**
     * 合并之后确认状态。
     *
     * 云效状态偶尔慢半拍，第一次查不到就立刻再查一次。
     * **不能 sleep 等**：飞书要求卡片回调尽快返回，拖久了会被判超时并重推。
     */
    private MrView confirmMerged(String repoId, String localId) {
        MrView latest = yunxiao.getChangeRequest(repoId, localId);
        if (!latest.isMerged()) {
            latest = yunxiao.getChangeRequest(repoId, localId);
        }
        return latest;
    }

    /**
     * 为什么不能合并；能合并返回 null。
     *
     * 规则集中在一处，以后加"目标分支白名单"这类限制只改这里，
     * 不会出现"一处加了、另一处忘了"。
     */
    private String notMergeableReason(MrView mr) {
        // 不再要求 status=TO_BE_MERGED：云效没有强制评审时，审核中的请求也能直接合。
        // 只拦"确定不能合"的三种：已终结、有冲突、云效的合并卡点没过。
        if (mr.isFinished()) {
            return "状态已变化，当前是 " + mr.getStatus() + "，不能再合并";
        }
        if (mr.isUnderDevelopment()) {
            return "这条请求还在开发中，提交人取消「开发中」之后才能合";
        }
        if (mr.hasConflict()) {
            return "存在代码冲突，必须由提交人自己解决，审批人不能代解";
        }
        if (!mr.isAllRequirementsPass()) {
            return "合并卡点未全部通过（评审 / 流水线 / 评论），先去云效处理";
        }
        return null;
    }

    private P2CardActionTriggerResponse doClose(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                String repoName, String repoId, String localId,
                                                String act) throws Exception {
        String messageId = audit.getMessageId();
        String operator = audit.getOperator();

        // 同上：先锁后幂等，顺序不能反
        ReentrantLock lock = mrLocks.of(repoId, localId);
        if (!lock.tryLock()) {
            audit.stepFail("加锁", "同一条请求正在处理中（已被另一次操作加锁）");
            auditLog.write(audit.result("未执行", "同一条请求正在处理中（已被另一次操作加锁）"));
            resp.setToast(toast("warning", "这个合并请求正在处理中，请稍候再点"));
            return resp;
        }
        String idemKey = dupKey(messageId, repoId, localId, act);
        Step step = Step.VALIDATING;
        try {
            // 和 doMerge 同一套规则：只挡飞书几秒内的回调重推，60 秒后允许重新判断，
            // 到时按云效真实状态给结论（已关闭就是已关闭），不会重复关一次
            if (!idempotent.firstTime(idemKey, IdempotentStore.CLICK_TTL_MILLIS)) {
                return alreadyHandled(resp, audit, idemKey, repoId, localId, false);
            }
            step = Step.LOADING_MR;
            MrView mr = yunxiao.getChangeRequest(repoId, localId);
            audit.title(mr.getTitle()).branches(mr.branchText());
            audit.step(step.label(), "状态=" + mr.getStatus() + " 分支=" + mr.branchText());
            // 同 doMerge：已经是终态就给终态卡，不用英文状态码去吓人
            ResultKind finished = finishedKind(mr);
            if (finished != null) {
                return finishedResult(resp, audit, mr, finished);
            }
            step = Step.CLOSE_CALLED;
            audit.step(step.label(), "mr=" + localId);
            MrView after = yunxiao.close(repoId, localId);
            audit.title(after.getTitle()).branches(after.branchText())
                    .result("成功", "已拒绝（关闭）该合并请求");
            audit.step("已拒绝", "状态=" + after.getStatus() + " 耗时=" + audit.costMs() + "ms");
            auditLog.write(audit);
            resp.setToast(toast("success", "已拒绝"));
            setCard(resp, cardFactory.resultCard(repoName, mr.getTitle(), ResultKind.CLOSED, operator,
                    "已拒绝（关闭）该合并请求", after,
                    resultUrl(audit, repoName, localId, mr), audit.getLatestCommit()));
            return resp;
        } catch (YunxiaoException e) {
            // 同 doMerge 的同名分支：查详情失败时什么都没发生，不换卡、可重试。
            // 调过关闭接口之后一律换卡——那时结果未知（设计文档 7.5）。
            if (step == Step.LOADING_MR && e.isServiceUnavailable()) {
                return respondServiceUnavailable(resp, audit, idemKey, step.label(), e);
            }
            audit.stepError(step.label(), rootMessage(e), e);
            // 和 doMerge 同一条规矩：只有"查详情"阶段能确定什么都没发生，才撤销登记。
            // 调过关闭接口之后结果未知，保留登记：回调重推或从旧卡片再点时会走 alreadyHandled
            // 按云效真实状态给结论，不会盲目再关一次。
            // 同样，这一步卡片会换成失败卡、按钮消失，用户需去云效核对。
            if (step == Step.LOADING_MR) {
                idempotent.forget(idemKey);
                return fail(resp, audit, MrView.of(null), "失败", "查合并请求详情失败：" + rootMessage(e));
            }
            return failOnYunxiao(resp, audit, repoId, localId, e);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 去重键。
     *
     * 正常用「卡片消息编号 + 动作」，同一张卡片的同一个动作只执行一次。
     * 消息编号缺失时（回调结构变化、转发卡片等）退化成「仓库 + 请求编号 + 动作」——
     * **不能直接用空值拼**，否则所有请求共用同一个键，
     * 第一个点完之后这台服务上其它所有请求都会被当成重复，再也合不了。
     */
    private String dupKey(String messageId, String repoId, String localId, String act) {
        if (StringUtils.hasText(messageId)) {
            return messageId + ":" + act;
        }
        log.warn("卡片回调没带消息编号，改用仓库+请求编号去重 repo={} mr={} act={}", repoId, localId, act);
        return "nb:" + repoId + ":" + localId + ":" + act;
    }

    /**
     * 重复点击的处理。
     *
     * 关键点：**结论必须按云效当前真实状态给**，不能一律报成功。
     * 原来这里固定渲染绿色「操作成功」卡（内容是"已经处理过，当前状态 X"），
     * 会让审批人以为合进去了，实际可能上一次根本没执行。
     *
     * @param idemKey 登记键，重查详情失败时要撤销
     * @param merging true = 这次点的是合并；false = 点的是拒绝
     */
    private P2CardActionTriggerResponse alreadyHandled(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                       String idemKey, String repoId, String localId,
                                                       boolean merging) throws Exception {
        MrView mr;
        try {
            mr = yunxiao.getChangeRequest(repoId, localId);
        } catch (YunxiaoException e) {
            // ⚠️ 这里**不能**退回 safeGet 那样"查不到就给空视图再重画卡片"：
            // 空视图画出来的是一张没有标题、没有分支的残卡，却把原卡片覆盖掉了，
            // 等于把一张还能用的卡片弄坏。查不到就什么都不动，等云效恢复。
            if (e.isServiceUnavailable()) {
                return respondServiceUnavailable(resp, audit, idemKey, "幂等校验（重查详情）", e);
            }
            // 令牌问题这种重试无用的失败，照旧换失败卡并写清原因
            idempotent.forget(idemKey);
            return failOnYunxiao(resp, audit, repoId, localId, e);
        }
        boolean done = merging ? mr.isMerged() : mr.isClosed();
        String operator = audit.getOperator();
        String target = blank(mr.getTargetBranch(), "目标分支");

        if (!done) {
            // 上次可能压根没执行，但也可能这期间别人在云效把请求终结了。
            // 后者要给终态卡，不能恢复成一张"还能点"的待审批卡
            ResultKind finished = finishedKind(mr);
            if (finished != null) {
                return finishedResult(resp, audit, mr, finished);
            }
            // 上次没成：把卡片恢复成待审批态（带按钮），让用户能立刻再点。
            // 不能给结果卡——那样按钮就没了，用户只能干等 30 分钟让幂等过期，或者去云效手工合。
            audit.title(mr.getTitle()).branches(mr.branchText())
                    .result("未执行", "重复点击且上次未生效，卡片已恢复为待审批；当前状态 "
                            + blank(mr.getStatus(), "未知"));
            auditLog.write(audit);
            audit.stepFail("幂等校验", "重复点击，但当前状态仍是 " + blank(mr.getStatus(), "未知")
                    + "，已恢复待审批卡片供重试");
            setCard(resp, cardFactory.approvalCardFromCallback(audit.getProject(), repoId, localId, mr,
                    audit.getLatestCommit(), resultUrl(audit, audit.getProject(), localId, mr)));
            resp.setToast(toast("info", "上次操作没有生效，已恢复卡片，可以重新点"));
            return resp;
        }

        ResultKind kind = merging ? ResultKind.MERGED : ResultKind.CLOSED;
        audit.title(mr.getTitle()).branches(mr.branchText())
                .result("重复", "此前已经处理完成（" + kind.getLabel() + "），本次点击没有重复执行");
        auditLog.write(audit);
        audit.stepFail("幂等校验", "同一动作此前已处理过，本次不重复执行；当前状态=" + mr.getStatus());

        resp.setToast(toast("success", "这个请求已经" + kind.getLabel() + "了"));
        setCard(resp, cardFactory.resultCard(audit.getProject(), mr.getTitle(), kind, operator,
                merging ? "已经合并进 " + target : "已经拒绝（关闭）", mr,
                resultUrl(audit, audit.getProject(), localId, mr), audit.getLatestCommit()));
        return resp;
    }

    /**
     * 失败/未执行的统一出口：先写审计，再改卡片。
     *
     * @param result  审计结果：未执行 / 失败
     * @param message 给用户看的原因，同时进审计明细
     */
    private P2CardActionTriggerResponse fail(P2CardActionTriggerResponse resp, AuditEntry audit,
                                             MrView mr, String result, String message) throws Exception {
        audit.title(mr.getTitle()).branches(mr.branchText()).result(result, message);
        auditLog.write(audit);
        // 每个失败分支都必须留下一条带 trace 的日志，
        // 这样"为什么没合上"能直接从日志看出来，不用靠猜
        audit.stepFail("操作未完成", result + "：" + message);

        resp.setToast(toast("error", message));
        setCard(resp, cardFactory.resultCard(audit.getProject(), mr.getTitle(), ResultKind.FAILED,
                audit.getOperator(), message, mr,
                resultUrl(audit, audit.getProject(), audit.getMrId(), mr), audit.getLatestCommit()));
        return resp;
    }

    /**
     * 云效暂时联系不上时的统一出口：写审计、弹一句提示、**不换卡**、撤掉幂等名额。
     *
     * 只做这四件事，一件都不多做：
     *  1. 审计照写（结果记"未执行"），否则"点了没反应"事后查不出原因；
     *  2. 提示用统一文案，不再把"连接被拒"这类原始报错甩给审批人；
     *  3. **不调用 setCard**——飞书收到不带 card 的响应就保留原卡片和按钮，服务恢复后还能接着点。
     *     这就是整个改造的目的：以前这里会换成红色失败卡、按钮消失，那张卡就永久废了；
     *  4. 撤掉幂等名额，否则用户"稍等一会儿再点"会被自己 60 秒前的记录挡成"重复请求"。
     *
     * ⚠️ 只能在"确定什么都没发生"时用（查详情阶段）。调过写接口之后的失败必须换卡，见 doMerge 里的说明。
     */
    private P2CardActionTriggerResponse respondServiceUnavailable(P2CardActionTriggerResponse resp,
                                                                  AuditEntry audit, String idemKey,
                                                                  String step, Exception e) {
        audit.stepError(step, rootMessage(e), e);
        audit.stepFail("云效不可用", "本次没有执行，卡片保持原样");
        auditLog.write(audit.result("未执行", "云效暂时联系不上，本次没有执行：" + rootMessage(e)));
        forgetQuietly(idemKey);
        resp.setToast(toast("error", SERVICE_UNAVAILABLE_HINT));
        return resp;
    }

    /** 撤掉幂等名额。没有键（点合并 / 点取消这两个没登记的动作）就什么都不做 */
    private void forgetQuietly(String idemKey) {
        if (StringUtils.hasText(idemKey)) {
            idempotent.forget(idemKey);
        }
    }

    /** 是不是"云效暂时联系不上"。非云效异常（含发飞书卡片失败）一律不算，避免把真故障说成"等会儿再试" */
    private boolean isServiceUnavailable(Throwable e) {
        return e instanceof YunxiaoException && ((YunxiaoException) e).isServiceUnavailable();
    }

    /**
     * 云效接口失败时的统一出口。
     *
     * 令牌失效（401）和权限不足（403）要单独对待：这两种情况**点多少次都不会成功**，
     * 必须有人去换令牌或改权限。所以除了在卡片上写清楚，还往群里发一条带处理步骤的提醒，
     * 免得审批人反复点、或者以为是自己操作错了。
     *
     * 为什么不另外做定时探测：令牌到期日很长，日常真正会遇到的是"被删掉 / 权限被改"，
     * 而这类问题只有在真正调用云效时才会暴露。点击时顺手判断，零额外开销，也不会有误报。
     */
    private P2CardActionTriggerResponse failOnYunxiao(P2CardActionTriggerResponse resp, AuditEntry audit,
                                                      String repoId, String localId,
                                                      YunxiaoException e) throws Exception {
        if (e.isAuth()) {
            // 401 和 403 分开写：一个是"令牌没了"，一个是"权限不够"，
            // 处理动作完全不同（前者要换令牌重启，后者改完权限就好），混成一句话会让人做错事。
            // 判断依据是异常带来的状态码，不再去 message 里找 "HTTP 401"
            boolean expired = e.getHttpStatus() == HttpStatus.UNAUTHORIZED.value();
            alertTokenProblem(audit, expired);
            return fail(resp, audit, safeGet(repoId, localId), "失败",
                    expired
                            ? "云效令牌已失效（401），这次操作没有执行。群里已发处理步骤"
                            : "云效令牌权限不足（403），这次操作没有执行。群里已发处理步骤");
        }
        return fail(resp, audit, safeGet(repoId, localId), "失败", "云效返回失败：" + rootMessage(e));
    }

    /**
     * 别人在云效把请求终结了？返回对应的终态，否则返回 null。
     *
     * 只认这两个状态——它们代表"这件事已经结束"，再点合并/拒绝都不会有结果。
     */
    private ResultKind finishedKind(MrView mr) {
        if (mr.isClosed()) {
            return ResultKind.CLOSED_ALREADY;
        }
        if (mr.isMerged()) {
            return ResultKind.MERGED;
        }
        return null;
    }

    /**
     * 请求已经终结时给终态卡，**不是失败卡**。
     *
     * 以前走 fail() 会渲染红色「操作失败」，让人以为系统出错、反复去点；
     * 实际上请求早就结束了，属于正常终态。审计里也记「已结束」而不是「失败」。
     */
    private P2CardActionTriggerResponse finishedResult(P2CardActionTriggerResponse resp,
                                                       AuditEntry audit, MrView mr,
                                                       ResultKind kind) throws Exception {
        String desc = kind == ResultKind.CLOSED_ALREADY
                ? "该合并请求已被关闭" : "该合并请求已被合并";
        audit.title(mr.getTitle()).branches(mr.branchText()).result("已结束", desc);
        auditLog.write(audit);
        audit.stepFail("状态校验", "请求已终结（" + mr.getStatus() + "），本次没有执行");
        resp.setToast(toast("info", desc + "，不能再操作"));
        setCard(resp, cardFactory.resultCard(audit.getProject(), mr.getTitle(), kind,
                audit.getOperator(), desc, mr,
                resultUrl(audit, audit.getProject(), audit.getMrId(), mr),
                audit.getLatestCommit()));
        return resp;
    }

    /**
     * 卡片上的云效链接。
     *
     * 优先用 **Webhook 报文里云效自己给的 url**（发卡时塞进按钮值、一路透传过来），
     * 那是云效拼的、最准。只有老版本发出的卡片没带这个字段时，才回落到本地拼接。
     */
    private String resultUrl(AuditEntry audit, String repoName, String localId, MrView mr) {
        return StringUtils.hasText(audit.getWebUrl())
                ? audit.getWebUrl()
                : yunxiao.webUrlFor(repoName, localId, mr);
    }

    /**
     * 令牌问题的群提醒。一小时内最多发一次，避免连续点几次刷屏。
     *
     * @param expired true = 401 令牌失效，false = 403 权限不足。两种要人做的事完全不同
     */
    private void alertTokenProblem(AuditEntry audit, boolean expired) {
        long now = System.currentTimeMillis();
        if (now - lastAuthAlertAt < AUTH_ALERT_INTERVAL_MS) {
            audit.step("令牌提醒", "一小时内已提醒过，本次跳过（避免刷屏）");
            return;
        }
        // 发到出问题的那张卡片所在的群，不往默认群塞：
        // 令牌是全局的，但提醒只该打扰正在操作这个项目的人。
        String chatId = chatRouter.chatIdFor(audit.getProject());
        if (!StringUtils.hasText(chatId)) {
            audit.step("令牌提醒", "这个项目没有可用的目标群，提醒发不出去");
            return;
        }
        lastAuthAlertAt = now;
        String text = expired
                ? "⚠️ 云效令牌失效了\n\n"
                + "刚才有人点「合并」或「拒绝」时，云效返回「令牌无效或已过期」，操作没有执行。\n\n"
                + "处理：\n"
                + "1. 云效 → 头像 → 个人设置 → 个人访问令牌，新建一个\n"
                + "2. 勾权限：代码管理 → 代码仓库 → 只读；合并请求 → 读 + 写\n"
                + "3. 填到服务器 application.yml 的 yunxiao.token\n"
                + "4. 进部署目录执行 ./restart.sh\n\n"
                + "（同一类提醒一小时内只发一次）"
                : "⚠️ 云效令牌权限不足\n\n"
                + "刚才有人点「合并」或「拒绝」时被云效拒绝：令牌本身有效，但缺少接口权限，操作没有执行。\n\n"
                + "处理：编辑这个令牌，勾上「代码仓库 → 只读」和「合并请求 → 读 + 写」。\n"
                + "保存即可，令牌值不变，不用改配置也不用重启。";
        sender.sendText(chatId, text);
        audit.step("令牌提醒", "已往群里发处理步骤（" + (expired ? "401 失效" : "403 缺权限") + "）");
    }

    /** 查询失败时也要能出卡片，不能让异常把提示吞掉；但失败原因要留痕，否则只会看到一张空卡片 */
    private MrView safeGet(String repoId, String localId) {
        try {
            return yunxiao.getChangeRequest(repoId, localId);
        } catch (Exception e) {
            log.warn("查合并请求详情失败，卡片上部分字段会为空 repo={} mr={}：{}", repoId, localId, rootMessage(e));
            return MrView.of(null);
        }
    }

    /**
     * 人员层：谁能点。
     *
     * 两条放行通道，满足任一条即可：
     *  1. 白名单——固定那几个人，写在配置里，不受群成员变动影响；
     *  2. 本群成员——卡片发在哪个群，那个群里的人都能点（feishu.allow-group-members 控制）。
     *
     * 加第二条的原因：维护名单是纯人力成本，加一个人要改配置、重启服务。
     * 换成"群里的人"之后，加人减人自动生效，最迟一个缓存周期。
     *
     * 不提供"完全不校验"的开关：卡片可以被转发，放开等于任何拿到卡片的人都能合代码。
     * 不过飞书在卡片转发后会把回传交互组件置为禁用态，转发卡片本身点不动，
     * 所以这里按「卡片所在群」判断即可，不需要再额外比对群是不是配置过的。
     */
    private boolean allowed(String openId, String chatId) {
        if (!StringUtils.hasText(openId)) {
            return false;
        }
        // 通道一：白名单
        if (props.getAllowedOpenIds() != null && props.getAllowedOpenIds().contains(openId)) {
            return true;
        }
        // 通道二：是不是「卡片所在群」的成员。
        // 多群之后必须按回调里的 chatId 判断：还按默认群的话，前端群里的人点自己卡片的按钮会被误拒。
        // 放行规则没变，只是查名单的群从固定默认群换成这张卡片实际所在的群。
        if (!props.isAllowGroupMembers()) {
            return false;
        }
        if (messageService.isGroupMember(openId, chatId)) {
            return true;
        }
        log.warn("既不在白名单、也不在卡片所在群 openId={} chatId={}", openId, chatId);
        return false;
    }

    private void setCard(P2CardActionTriggerResponse resp, String cardJson) throws Exception {
        CallBackCard card = new CallBackCard();
        card.setType("raw");
        card.setData(mapper.readValue(cardJson, Map.class));
        resp.setCard(card);
    }

    private CallBackToast toast(String type, String content) {
        CallBackToast t = new CallBackToast();
        t.setType(type);
        t.setContent(content);
        return t;
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 取 open_id 末 6 位。还没查到姓名时先用它标识"是谁点的"，不额外打接口 */
    private String tail6(String s) {
        return Texts.tail(s, 6);
    }

    private String blank(String s, String fallback) {
        return StringUtils.hasText(s) ? s : fallback;
    }

    /**
     * 取最根本的那句错误说明。
     *
     * 原来的写法是"只有当前层没有 message 时才往下找"，但包装异常通常都有 message
     * （比如"发卡片失败: xxx"），于是永远停在最外层，真正的原因反而看不到。
     * 这里改成一路走到最里层，取最深的一句。
     */
    private String rootMessage(Throwable e) {
        String deepest = null;
        Throwable t = e;
        while (t != null) {
            if (StringUtils.hasText(t.getMessage())) {
                deepest = t.getMessage();
            }
            if (t.getCause() == null || t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return deepest == null ? e.getClass().getSimpleName() : deepest;
    }
}
