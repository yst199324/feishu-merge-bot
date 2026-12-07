package com.yiyu.mergebot.web.vo;

import lombok.Data;

import java.util.List;

/** /test/mrs 的响应：总数 + 明细 */
@Data
public class MrListVO {

    private int total;
    private List<MrSummaryVO> items;
}
