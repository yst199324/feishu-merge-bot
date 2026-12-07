package com.yiyu.mergebot.feishu;

import lombok.Data;

/**
 * 群探测结果，供自检使用。
 *
 * 和 {@link UserNameDiagnosis} 一样是"服务层的产出物"，独立成文件而不是挂在
 * {@link FeishuMessageService} 里面：自检要按它做判断，放在服务类内部会让
 * 「服务实现」和「结果数据结构」绑死，改字段就得动服务类。
 */
@Data
public class ChatProbe {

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
