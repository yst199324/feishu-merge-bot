package com.yiyu.mergebot.web.vo;

import com.yiyu.mergebot.check.SelfCheckReport;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 自检报告的对外结构。
 *
 * 和 {@link SelfCheckReport} 字段基本一一对应，但**刻意分成两个类**：
 * 报告是 Service 的产出，字段会随检查项调整；这个 VO 是接口契约，改动要当成接口变更对待。
 * 中间这层转换就是防止"Service 里改个字段名，接口悄悄变了"。
 *
 * JSON 里同时给 level（PASS 等机器值）和 levelLabel（通过 等中文），
 * 脚本用前者、人看后者，不用自己维护一份映射。
 */
@Data
public class SelfCheckReportVO {

    private String time;
    private String summary;
    private Map<String, Integer> counts;
    private List<GroupVO> groups;

    public static SelfCheckReportVO from(SelfCheckReport report) {
        SelfCheckReportVO vo = new SelfCheckReportVO();
        vo.time = report.getTime();
        vo.summary = report.getSummary();
        vo.counts = report.getCounts();
        List<GroupVO> groupVOs = new ArrayList<>();
        for (SelfCheckReport.Group group : report.getGroups()) {
            groupVOs.add(GroupVO.from(group));
        }
        vo.groups = groupVOs;
        return vo;
    }

    @Data
    public static class GroupVO {
        private String name;
        private List<ItemVO> items;

        static GroupVO from(SelfCheckReport.Group group) {
            GroupVO vo = new GroupVO();
            vo.name = group.getName();
            List<ItemVO> items = new ArrayList<>();
            for (SelfCheckReport.Result result : group.getItems()) {
                items.add(ItemVO.from(result));
            }
            vo.items = items;
            return vo;
        }
    }

    @Data
    public static class ItemVO {
        private String no;
        /** PASS / WARN / FAIL / SKIP，给脚本判断用 */
        private String level;
        /** 通过 / 待确认 / 需要修 / 跳过，给人看 */
        private String levelLabel;
        private String title;
        private String detail;
        private String fix;

        static ItemVO from(SelfCheckReport.Result result) {
            ItemVO vo = new ItemVO();
            vo.no = result.getNo();
            vo.level = result.getLevel().name();
            vo.levelLabel = result.getLevel().getLabel();
            vo.title = result.getTitle();
            vo.detail = result.getDetail();
            vo.fix = result.getFix();
            return vo;
        }
    }
}
