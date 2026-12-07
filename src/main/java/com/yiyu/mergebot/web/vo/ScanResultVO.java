package com.yiyu.mergebot.web.vo;

import lombok.Data;

import java.util.Map;

/** /test/scan 的响应：这轮扫描已发过卡片的记录（仓库+请求编号 → 指纹） */
@Data
public class ScanResultVO {

    private int sent;
    private Map<String, String> snapshot;
}
