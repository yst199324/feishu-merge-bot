package com.yiyu.mergebot.feishu;

import lombok.Data;

/**
 * 「这个 open_id 能不能换出姓名」的诊断结果。
 *
 * 以前这个方法返回 {@code Map<String, Object>}，键名散落在代码里、类型全靠约定，
 * Controller 又原样透传给调用方——改一个键就是改接口。现在固定成这个类：
 * Service 负责填，Controller 负责转成 VO。
 *
 * 字段分三组：
 *  - 飞书原始结果：{@link #success}、{@link #code}、{@link #msg}、{@link #name}
 *  - 调用失败时的异常信息：{@link #error}
 *  - 给人看的处理建议：{@link #hint}
 */
@Data
public class UserNameDiagnosis {

    private String openId;

    /** 飞书接口是否成功；还没调通时为 null */
    private Boolean success;

    /** 飞书业务错误码，成功时为 0 或 null */
    private Integer code;

    /** 飞书原始错误信息 */
    private String msg;

    /** 换出来的姓名，查不到时为 null */
    private String name;

    /** 调用直接抛异常时的原因（网络、凭证等） */
    private String error;

    /** 该去做什么：权限没开、人不在可用范围、还是参数传错 */
    private String hint;
}
