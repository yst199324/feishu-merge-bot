package com.yiyu.mergebot.web.vo;

import lombok.Data;

/** /test/card 的响应：发出去的那张卡长什么样、发到哪 */
@Data
public class TestCardResultVO {

    /** false = 用的是内置演示数据，不是云效实时数据 */
    private boolean realData;

    private int commitCount;
    private String webUrl;
    private String messageId;

    /** 卡片 JSON 原文，用来核对渲染结果 */
    private String cardJson;
}
