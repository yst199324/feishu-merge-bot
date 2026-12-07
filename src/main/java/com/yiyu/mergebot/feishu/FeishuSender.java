package com.yiyu.mergebot.feishu;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.Client;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.Map;

/**
 * 只负责"往外发"：交互卡片、群文本、私聊文本。
 *
 * 和查询（群列表、群成员、姓名）分开，是因为这两类事情失败的后果完全不同：
 * 发送失败要立刻告诉调用方（卡片没发出去 = 这条通知丢了），查询失败可以降级、可以缓存。
 * 混在一个类里时，缓存字段和发送方法互相无关，读代码要在两套关注点之间来回跳。
 */
@Slf4j
@Component
public class FeishuSender {

    private final Client client;
    private final ObjectMapper mapper = new ObjectMapper();

    public FeishuSender(Client client) {
        this.client = client;
    }

    /** 发送交互卡片，返回 message_id。失败抛异常：卡片发不出去必须让调用方知道 */
    public String sendCard(String chatId, String cardJson) {
        try {
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType("chat_id")
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(chatId)
                            .msgType("interactive")
                            .content(cardJson)
                            .build())
                    .build();
            CreateMessageResp resp = client.im().message().create(req);
            if (!resp.success()) {
                throw new IllegalStateException("发卡片失败 code=" + resp.getCode() + " msg=" + resp.getMsg());
            }
            return resp.getData().getMessageId();
        } catch (Exception e) {
            throw new IllegalStateException("发卡片失败: " + e.getMessage(), e);
        }
    }

    /**
     * 发纯文本到群。
     *
     * 内容必须走 JSON 序列化：原先是手写 {"text":"..."}，只把双引号替换掉，
     * 一旦文本里有换行、反斜杠或制表符，拼出来就是非法 JSON，飞书直接拒收。
     * 令牌提醒那种多行消息必然带换行，所以这里改掉。
     */
    public void sendText(String chatId, String text) {
        try {
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType("chat_id")
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(chatId)
                            .msgType("text")
                            .content(mapper.writeValueAsString(textPayload(text)))
                            .build())
                    .build();
            client.im().message().create(req);
        } catch (Exception e) {
            log.error("发文本失败：{}", e.getMessage());
        }
    }

    /**
     * 给**某个人**发一条纯文本（私聊）。
     *
     * 和 {@link #sendText} 只差 receiveIdType：那个往群里发（chat_id），这个往人发（open_id）。
     *
     * 为什么返回成功与否：调用方要据此弹不同的提示。发失败却提示"已复制"，
     * 比干脆不提示更糟——用户会去私聊里找一个根本没有的会话。
     *
     * 失败的常见原因：应用可用范围不包含这个人、或对方从没和机器人建立过会话。
     * 这些都属于"换个方式也能拿到链接"，所以只记 warn 不抛异常。
     */
    public boolean sendTextToUser(String openId, String text) {
        if (!StringUtils.hasText(openId) || !StringUtils.hasText(text)) {
            return false;
        }
        try {
            CreateMessageReq req = CreateMessageReq.newBuilder()
                    .receiveIdType("open_id")
                    .createMessageReqBody(CreateMessageReqBody.newBuilder()
                            .receiveId(openId)
                            .msgType("text")
                            .content(mapper.writeValueAsString(textPayload(text)))
                            .build())
                    .build();
            CreateMessageResp resp = client.im().message().create(req);
            if (!resp.success()) {
                log.warn("私聊发文本失败 openId={} code={} msg={}", openId, resp.getCode(), resp.getMsg());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("私聊发文本异常 openId={}：{}", openId, e.getMessage());
            return false;
        }
    }

    private Map<String, String> textPayload(String text) {
        Map<String, String> payload = new HashMap<>();
        payload.put("text", text);
        return payload;
    }
}
