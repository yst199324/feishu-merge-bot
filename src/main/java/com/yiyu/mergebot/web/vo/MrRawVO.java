package com.yiyu.mergebot.web.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * /test/mrs-raw 的响应：云效列表接口的原文 + 解析统计。
 *
 * 只用于排错：判断「到底没有数据」、「字段名变了」还是「跑的是旧 jar」。
 * 原文放 {@link #raw}，按需返回（默认只在没解析出东西时给），避免响应过大。
 */
@Data
public class MrRawVO {

    private String url;
    private int rawLength;
    private int parsedTotal;
    private Map<String, Integer> statusCounts;
    private List<Row> items;
    private int openCount;
    private String hint;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String raw;

    @Data
    public static class Row {
        private String localId;
        private String status;
        private String state;
        private String source;
        private String target;
        private String title;
        private String author;
    }
}
