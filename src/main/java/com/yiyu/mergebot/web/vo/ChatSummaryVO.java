package com.yiyu.mergebot.web.vo;

import lombok.Data;

/** 机器人在的群，用于抄 chat_id */
@Data
public class ChatSummaryVO {

    private String chatId;
    private String name;
}
