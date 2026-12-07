package com.yiyu.mergebot.support;

import lombok.Data;

/**
 * 最近一次收到的 Webhook 快照，供 /test/last-webhook 排查用。
 *
 * 以前这里是个 {@code Map<String,Object>}，键还是中文（"收到时间""token 是否匹配"），
 * 服务层造出来直接当接口响应发出去。现在固定成字段，Controller 再转成 VO。
 */
@Data
public class WebhookDebugInfo {

    /** 收到时间，yyyy-MM-dd HH:mm:ss */
    private String receivedAt;

    /** 请求里有没有带密钥头 */
    private boolean tokenPresent;

    /** 密钥是否与本地配置一致 */
    private boolean tokenMatched;

    /** 处理结果，比如"已发卡片""报文里取不到 repoId""忽略：不是合并请求事件" */
    private String result;

    /** 报文长度（字节/字符数，按收到的字符串算） */
    private int payloadLength;

    /** 报文原文，可能是 null */
    private String payload;
}
