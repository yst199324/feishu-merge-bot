package com.yiyu.mergebot.web.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

import java.util.List;

/** /test/repos 的响应：总数 + 明细 + 一句怎么继续 */
@Data
public class RepoListVO {

    private int total;
    private List<RepoSummaryVO> items;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String hint;
}
