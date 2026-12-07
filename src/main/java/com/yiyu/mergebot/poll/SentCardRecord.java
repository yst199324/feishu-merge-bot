package com.yiyu.mergebot.poll;

/**
 * 已发过卡片的记录，供 {@code /test/scan} 查看。
 *
 * 以前这是 {@code Map<String,String>}，键是把仓库编号和合并请求编号拼成
 * {@code "repoId:mrId"} 的字符串，调用方还得自己按冒号切。改成记录后
 * 三个字段各自有名字，JSON 里也不再是一串拼接键。
 */
public class SentCardRecord {

    private final String repoId;
    private final String localId;
    private final String fingerprint;

    public SentCardRecord(String repoId, String localId, String fingerprint) {
        this.repoId = repoId;
        this.localId = localId;
        this.fingerprint = fingerprint;
    }

    public String getRepoId() {
        return repoId;
    }

    public String getLocalId() {
        return localId;
    }

    public String getFingerprint() {
        return fingerprint;
    }
}
