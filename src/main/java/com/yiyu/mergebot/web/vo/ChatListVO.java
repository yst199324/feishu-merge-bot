package com.yiyu.mergebot.web.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.List;

/**
 * /test/chats 的响应。
 *
 * 只列第一页 20 个群：机器人所在群更多时 {@link #note} 会说明"其余未列出"，
 * 免得有人在这份列表里找不到自己的群，误以为是机器人没进群。
 */
@Data
public class ChatListVO {

    private int total;
    private List<ChatSummaryVO> items;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String note;
}
