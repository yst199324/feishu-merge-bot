package com.yiyu.mergebot.web.vo;

import com.yiyu.mergebot.support.WebhookDebugInfo;
import lombok.Data;

/**
 * 「最近一次 Webhook」的接口响应。
 *
 * 键名从原来的中文改成英文，和其余接口保持一致；含义没变，
 * 文档里出现的字段名同步换过了。
 */
@Data
public class LastWebhookVO {

    /** 收到时间 yyyy-MM-dd HH:mm:ss */
    private String receivedAt;

    /** 请求里有没有带密钥头 */
    private boolean tokenPresent;

    /** 密钥是否与本地配置一致 */
    private boolean tokenMatched;

    /** 处理结果 */
    private String result;

    /** 报文长度 */
    private int payloadLength;

    /** 报文原文 */
    private String payload;

    /** 还没收到过任何推送时的提示 */
    private String hint;

    public static LastWebhookVO from(WebhookDebugInfo info) {
        LastWebhookVO vo = new LastWebhookVO();
        vo.receivedAt = info.getReceivedAt();
        vo.tokenPresent = info.isTokenPresent();
        vo.tokenMatched = info.isTokenMatched();
        vo.result = info.getResult();
        vo.payloadLength = info.getPayloadLength();
        vo.payload = info.getPayload();
        return vo;
    }
}
