package com.yiyu.mergebot.web.vo;

import lombok.Data;

import java.util.List;

/**
 * /test/scan 的响应：这轮扫描已发过卡片的记录。
 *
 * 原来是 {@code Map<String,String>}（键是 "repoId:mrId" 拼出来的），
 * 脚本要自己按冒号切；现在每一项三个字段，各自有名字。
 */
@Data
public class ScanResultVO {

    private int sent;
    private List<SentRecordVO> items;

    @Data
    public static class SentRecordVO {
        private String repoId;
        private String localId;
        /** 上次发卡片时的内容指纹，用来判断"这条请求有没有新提交" */
        private String fingerprint;
    }
}
