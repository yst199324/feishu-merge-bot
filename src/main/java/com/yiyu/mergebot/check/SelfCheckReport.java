package com.yiyu.mergebot.check;

import java.util.ArrayList;
import java.util.List;

/**
 * 自检结果，Service 层的领域对象。
 *
 * 之前它是 {@code SelfCheckService} 的内部类，被 Controller 直接当 JSON 响应返回——
 * 等于 Service 的内部结构成了对外契约，改一个字段就改一次接口。
 * 现在独立出来：Service 只负责产出这份报告，Controller 负责把它转成
 * {@code web.vo.SelfCheckReportVO} 再返回，两边的结构可以各自演进。
 *
 * 报告分四组（配置 / 云效 / 飞书 / 运行环境），组里每项带"通过/待确认/需要修/跳过"
 * 和一句怎么修。纯文本版本由 {@link SelfCheckService#render} 生成。
 */
public class SelfCheckReport {

    private String time;
    private String summary;
    private Counts counts = new Counts(0, 0, 0, 0);
    private final List<Group> groups = new ArrayList<>();

    /** 统计四项数量并生成一句摘要。只由 Service 在检查结束时调用 */
    void summarize() {
        int pass = 0;
        int warn = 0;
        int fail = 0;
        int skip = 0;
        for (Group g : groups) {
            for (Result r : g.getItems()) {
                switch (r.getLevel()) {
                    case PASS:
                        pass++;
                        break;
                    case WARN:
                        warn++;
                        break;
                    case FAIL:
                        fail++;
                        break;
                    default:
                        skip++;
                        break;
                }
            }
        }
        this.counts = new Counts(pass, warn, fail, skip);
        summary = "共 " + counts.getTotal() + " 项：通过 " + pass
                + " · 待确认 " + warn + " · 需要修 " + fail + " · 跳过 " + skip;
        if (fail == 0 && warn > 0) {
            summary += "（没有必须修的项，待确认的看一眼说明即可）";
        }
    }

    /**
     * 四项计数。
     *
     * 以前是 {@code Map<String,Integer>}，键名靠调用方记（"fail"/"warn"…），
     * 写错一个字母就静默拿到 0，编译期完全看不出来。改成对象后键名由编译器保证，
     * 序列化成 JSON 后字段名和原来的键完全一致，接口结构不变。
     */
    public static class Counts {
        private final int total;
        private final int pass;
        private final int warn;
        private final int fail;
        private final int skip;

        public Counts(int pass, int warn, int fail, int skip) {
            this.pass = pass;
            this.warn = warn;
            this.fail = fail;
            this.skip = skip;
            this.total = pass + warn + fail + skip;
        }

        public int getTotal() {
            return total;
        }

        public int getPass() {
            return pass;
        }

        public int getWarn() {
            return warn;
        }

        public int getFail() {
            return fail;
        }

        public int getSkip() {
            return skip;
        }
    }

    /**
     * 第一个必须修的项，没有就返回 null。
     *
     * **只认 FAIL**。以前没有 FAIL 时会退而返回第一个「待确认」，而写权限那一项
     * 永远是待确认 —— 结果每次自检都打印"最先要修：合并 / 关闭的写权限"，
     * 让用户去修一件根本不需要修、也修不了的事。跑三次之后整份报告就没人看了。
     */
    public Result firstToFix() {
        for (Group g : groups) {
            for (Result r : g.getItems()) {
                if (r.getLevel() == Level.FAIL) {
                    return r;
                }
            }
        }
        return null;
    }

    public String getTime() {
        return time;
    }

    public void setTime(String time) {
        this.time = time;
    }

    public String getSummary() {
        return summary;
    }

    public Counts getCounts() {
        return counts;
    }

    public List<Group> getGroups() {
        return groups;
    }

    public enum Level {
        /** 验证通过 */
        PASS("通过"),
        /** 验不了，或者缺了不影响主流程 */
        WARN("待确认"),
        /** 不改就用不了 */
        FAIL("需要修"),
        /** 依赖的前一项没通过，这项没测 */
        SKIP("跳过");

        private final String label;

        Level(String label) {
            this.label = label;
        }

        /** 给人看的中文说法。纯文本报告和 JSON 的 levelLabel 都用它，避免两处各写一套 */
        public String getLabel() {
            return label;
        }
    }

    public static class Result {
        private String no;
        private final Level level;
        private final String title;
        private final String detail;
        private final String fix;

        Result(Level level, String title, String detail, String fix) {
            this.level = level;
            this.title = title;
            this.detail = detail;
            this.fix = fix;
        }

        public static Result pass(String title, String detail) {
            return new Result(Level.PASS, title, detail, null);
        }

        public static Result warn(String title, String detail, String fix) {
            return new Result(Level.WARN, title, detail, fix);
        }

        public static Result fail(String title, String detail, String fix) {
            return new Result(Level.FAIL, title, detail, fix);
        }

        public static Result skip(String title, String detail) {
            return new Result(Level.SKIP, title, detail, null);
        }

        public String getNo() {
            return no;
        }

        void setNo(String no) {
            this.no = no;
        }

        public Level getLevel() {
            return level;
        }

        public String getTitle() {
            return title;
        }

        public String getDetail() {
            return detail;
        }

        public String getFix() {
            return fix;
        }
    }

    public static class Group {
        private final String name;
        private final List<Result> items;

        Group(String name, List<Result> items) {
            this.name = name;
            this.items = items;
        }

        public String getName() {
            return name;
        }

        public List<Result> getItems() {
            return items;
        }
    }
}
