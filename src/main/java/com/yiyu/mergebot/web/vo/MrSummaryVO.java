package com.yiyu.mergebot.web.vo;

import lombok.Data;

/** 待合并请求在 /test/mrs 里的单行展示 */
@Data
public class MrSummaryVO {

    private String mrId;
    private String title;
    private String source;
    private String target;
    private String author;
    private String status;
    private String conflict;
    private String requirements;
}
