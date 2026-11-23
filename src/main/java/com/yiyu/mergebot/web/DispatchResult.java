package com.yiyu.mergebot.web;

/**
 * 一次 Webhook 投递的处理结论。
 *
 * 为什么要单独抽一个类型：同一份业务逻辑要给两个入口用，而两个入口要的答案不一样——
 * 云效入口只需要 200 / 400 / 500 三种人话，监听服务的内部入口需要
 * "删文件 / 进死信 / 进重试"三态。把结论抽成值对象，两边各自映射，
 * 业务代码就不用关心返回码，将来再加第三个入口也不用动业务。
 *
 * {@code note} 是给人看的一句话，会原样写进 {@code /test/last-webhook}。
 * 排查"云效说推送成功、群里却没有卡片"时全靠它，所以措辞沿用改造前的写法，
 * 一个字都别丢（自检那边也在按"成功 / 忽略"开头判断结论）。
 */
public final class DispatchResult {

    /**
     * 结论种类。这是"该不该重试"的唯一依据。
     */
    public enum Outcome {
        /** 处理完了：发了卡片，或确认这条不需要处理（状态已经不是待合并） */
        DONE,
        /** 明确不用处理：重复投递、非合并请求事件、不该发卡的动作 */
        IGNORED,
        /**
         * 同一条投递**上一次还在处理中**，这次没有执行。
         *
         * ⚠️ 这一态绝对不能一律回 200：它和 DONE 的意思相反——DONE 是"别再来了"，
         * IN_FLIGHT 是"过一会儿再来"。监听服务把这两个都当成功就会删文件，
         * 万一第一次处理最后失败了，这条消息就静默消失——正是整套方案要消灭的那个洞。
         *
         * 两个入口口径不同：
         *  - 内部入口 → **503**，让队列按阶梯重试，绝不能删文件；
         *  - 云效入口 → **200**，因为云效不会自动重投，回失败只会在它后台多一条假失败记录。
         */
        IN_FLIGHT,
        /** 重试再多次也没用，要人工介入：报文解析不了、取不到编号、缺投递编号、云效凭据失效 */
        PERMANENT_FAIL,
        /** 现在处理不了，过一会儿可能就好了：云效连不上、发飞书卡片失败、其他未预期异常 */
        RETRYABLE
    }

    /** 凭据失效的机器标记。两侧契约：relay 的 {@code CredentialFailureDetector} 认这个值。 */
    public static final String REASON_AUTH = "AUTH";

    private final Outcome outcome;
    private final String note;
    private final String reason;

    private DispatchResult(Outcome outcome, String note, String reason) {
        this.outcome = outcome;
        this.note = note == null ? "" : note;
        this.reason = reason;
    }

    public static DispatchResult done(String note) {
        return new DispatchResult(Outcome.DONE, note, null);
    }

    public static DispatchResult ignored(String note) {
        return new DispatchResult(Outcome.IGNORED, note, null);
    }

    public static DispatchResult inFlight(String note) {
        return new DispatchResult(Outcome.IN_FLIGHT, note, null);
    }

    public static DispatchResult permanentFail(String note) {
        return new DispatchResult(Outcome.PERMANENT_FAIL, note, null);
    }

    /**
     * 永久失败，且原因是「云效凭据失效」。
     *
     * <p>为什么要多带一个机器字段：监听服务要按原因把死信分成 auth / bad 两类 ——
     * 前者换完令牌能补发，后者补发也没用。以前它靠从 {@code note} 里找"凭据""令牌"
     * 这些词来猜，文案一改就静默退化成 bad，运维会漏掉整整一批该补的消息。
     * 现在给一个固定的 {@code reason=AUTH}，中文怎么写都不影响判断。</p>
     *
     * @param note 给人看的说明，措辞不受约束
     */
    public static DispatchResult permanentFailAuth(String note) {
        return new DispatchResult(Outcome.PERMANENT_FAIL, note, REASON_AUTH);
    }

    public static DispatchResult retryable(String note) {
        return new DispatchResult(Outcome.RETRYABLE, note, null);
    }

    public Outcome getOutcome() {
        return outcome;
    }

    public String getNote() {
        return note;
    }

    /**
     * 机器可读的附加原因，没有时返回 null。
     *
     * <p>只用于给下游分拣死信，<b>不参与控制流</b>。null 表示"没有额外说明"，
     * 序列化时直接省略这个字段，响应体与没有它时完全一致。</p>
     */
    public String getReason() {
        return reason;
    }

    /** 这条投递要不要继续重试 */
    public boolean isRetryable() {
        return outcome == Outcome.RETRYABLE;
    }
}
