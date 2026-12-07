package com.yiyu.mergebot.web.vo;

import com.yiyu.mergebot.feishu.UserNameDiagnosis;
import lombok.Data;

/**
 * 「这个 open_id 能不能换出姓名」的接口响应。
 *
 * 字段与 Service 的 {@link UserNameDiagnosis} 对应，但独立存在：
 * 飞书以后换错误码或加字段，只改 Service；接口要不要暴露，由这里决定。
 */
@Data
public class WhoAmIResultVO {

    private String openId;

    /** 飞书接口是否成功；还没调通时为 null */
    private Boolean success;

    /** 飞书业务错误码 */
    private Integer code;

    /** 飞书原始错误信息 */
    private String msg;

    /** 换出来的姓名 */
    private String name;

    /** 调用直接抛异常时的原因 */
    private String error;

    /** 该去做什么 */
    private String hint;

    public static WhoAmIResultVO from(UserNameDiagnosis diagnosis) {
        WhoAmIResultVO vo = new WhoAmIResultVO();
        vo.openId = diagnosis.getOpenId();
        vo.success = diagnosis.getSuccess();
        vo.code = diagnosis.getCode();
        vo.msg = diagnosis.getMsg();
        vo.name = diagnosis.getName();
        vo.error = diagnosis.getError();
        vo.hint = diagnosis.getHint();
        return vo;
    }
}
