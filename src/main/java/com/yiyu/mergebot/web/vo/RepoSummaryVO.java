package com.yiyu.mergebot.web.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

/**
 * 仓库在 /test/repos 里的单行展示。
 *
 * archived 只在真的归档了才输出：以前是 Map，没归档就不放这个键；
 * 换成对象后如果不管，会多出一个 {@code "archived": false}，看的人以为状态变了。
 */
@Data
public class RepoSummaryVO {

    private String repoId;
    private String name;
    private String path;

    /** exact = 路径/名字完全对上，fuzzy = 只是搜出来的同名 */
    private String match;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean archived;
}
