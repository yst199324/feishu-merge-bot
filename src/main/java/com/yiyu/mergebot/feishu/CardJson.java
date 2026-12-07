package com.yiyu.mergebot.feishu;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 飞书卡片 JSON 的底层零件：结构拼装、转义、时间格式、按显示宽度截断。
 *
 * 这些方法和"卡片上写什么业务内容"无关，纯粹是飞书卡片 2.0 结构的知识：
 * 按钮要放 behaviors、weight 只在 width=weighted 时生效、header 是单行 plain_text。
 * 抽出来之后，{@link CardFactory} 只关心"待审批卡/结果卡分别要展示哪些字段"。
 *
 * 全部是静态方法：没有状态，不需要注入，也就不该让每个 Builder 各持一份。
 */
final class CardJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 卡片头部那一行大概能放多少个"半角字符"（一个中文算两个）。
     *
     * 飞书 header 是单行 plain_text，**不支持换行**（换行符会被忽略），
     * 群消息列表也只显示这一行。所以标题再长也只能截，
     * 我们截得合理一点，别让飞书再截第二次。
     */
    private static final int HEAD_MAX_WIDTH = 38;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 结果卡里用短格式：一群人看群消息，年份没什么用，省出来的位置给别的信息 */
    private static final DateTimeFormatter SHORT_TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    private CardJson() {
    }

    static Map<String, Object> card(String template, String title, List<Object> elements) {
        Map<String, Object> headerTitle = new LinkedHashMap<>();
        headerTitle.put("tag", "plain_text");
        headerTitle.put("content", title);

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("template", template);
        header.put("title", headerTitle);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("elements", elements);

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("update_multi", true);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schema", "2.0");
        root.put("config", config);
        root.put("header", header);
        root.put("body", body);
        return root;
    }

    static Map<String, Object> markdown(String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tag", "markdown");
        m.put("content", content);
        return m;
    }

    static Map<String, Object> plain(String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tag", "plain_text");
        m.put("content", content);
        return m;
    }

    /** 两个按钮并排一行 */
    static Map<String, Object> buttons(Map<String, Object> left, Map<String, Object> right) {
        Map<String, Object> col1 = new LinkedHashMap<>();
        col1.put("tag", "column");
        col1.put("width", "auto");
        col1.put("weight", 1);
        col1.put("vertical_align", "center");
        col1.put("elements", Arrays.asList(left));

        Map<String, Object> col2 = new LinkedHashMap<>();
        col2.put("tag", "column");
        col2.put("width", "auto");
        col2.put("weight", 1);
        col2.put("vertical_align", "center");
        col2.put("elements", Arrays.asList(right));

        Map<String, Object> set = new LinkedHashMap<>();
        set.put("tag", "column_set");
        set.put("flex_mode", "bisect");
        set.put("horizontal_spacing", "8px");
        set.put("columns", Arrays.asList(col1, col2));
        return set;
    }

    /**
     * 卡片底部那一行：左边「在云效打开」占大部分宽度，右边一个窄一号的「复制」。
     *
     * 为什么「复制」要做成按钮：卡片正文的文字在手机端**不可选中**，长按弹的是消息菜单，
     * 「复制消息链接」拿到的是一条 applink.feishu.cn 的飞书链接，不是云效地址。
     * 唯一能真正复制出原文的是普通文本消息，所以按钮点了之后由机器人私聊发一条纯文本。
     *
     * 尺寸上刻意压小（分栏权重 3:1 + size=small）：
     * 打开云效才是主操作，复制只是"顺手把链接捞到电脑上"的辅助动作，不该和主按钮一样抢眼。
     */
    static Map<String, Object> linkRow(String linkText, String url, Map<String, Object> copyValue) {
        Map<String, Object> open = linkButton(linkText, "default", url);
        Map<String, Object> copy = button("复制", "default", copyValue);
        copy.put("size", "small");
        return weightedRow(open, 3, copy, 1);
    }

    /**
     * 按权重分栏的一行。
     *
     * 关键点：`weight` **只在 column 的 width 为 weighted 时才生效**，
     * 写成 width=auto 配 weight 是无效的（飞书不会报错，只是白写）。
     */
    static Map<String, Object> weightedRow(Map<String, Object> left, int leftWeight,
                                           Map<String, Object> right, int rightWeight) {
        Map<String, Object> col1 = column(left, leftWeight);
        Map<String, Object> col2 = column(right, rightWeight);

        Map<String, Object> set = new LinkedHashMap<>();
        set.put("tag", "column_set");
        // 用 none 而不是 bisect：bisect 是二等分，会把小按钮撑成和主按钮一样宽
        set.put("flex_mode", "none");
        set.put("horizontal_spacing", "8px");
        set.put("columns", Arrays.asList(col1, col2));
        return set;
    }

    static Map<String, Object> column(Map<String, Object> element, int weight) {
        Map<String, Object> col = new LinkedHashMap<>();
        col.put("tag", "column");
        col.put("width", "weighted");
        col.put("weight", weight);
        col.put("vertical_align", "center");
        col.put("elements", Arrays.asList(element));
        return col;
    }

    /**
     * 「复制」按钮的回传值。
     *
     * 只带链接和项目名，**不带仓库编号和请求编号**：复制是只读动作，
     * 不需要这两个参数也能完成；少带两个字段，卡片被转发到别的群也照样能用。
     */
    static Map<String, Object> copyValue(String repoName, String url) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("act", "copy");
        v.put("url", url == null ? "" : url);
        v.put("name", repoName == null ? "" : repoName);
        return v;
    }

    /** 回调按钮：点击后把 value 回传给服务端 */
    static Map<String, Object> button(String text, String type, Map<String, Object> callbackValue) {
        Map<String, Object> behavior = new LinkedHashMap<>();
        behavior.put("type", "callback");
        behavior.put("value", callbackValue);
        return rawButton(text, type, behavior);
    }

    /** 跳转按钮：只在卡片上打开链接，不回调服务端 */
    static Map<String, Object> linkButton(String text, String type, String url) {
        Map<String, Object> behavior = new LinkedHashMap<>();
        behavior.put("type", "open_url");
        behavior.put("default_url", url);
        return rawButton(text, type, behavior);
    }

    static Map<String, Object> rawButton(String text, String type, Map<String, Object> behavior) {
        Map<String, Object> btn = new LinkedHashMap<>();
        btn.put("tag", "button");
        btn.put("text", plain(text));
        btn.put("type", type);
        btn.put("width", "fill");
        btn.put("behaviors", Arrays.asList(behavior));
        return btn;
    }

    static String toJson(Map<String, Object> card) {
        try {
            return MAPPER.writeValueAsString(card);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("卡片 JSON 序列化失败", e);
        }
    }

    /** 卡片文本里带 & < > 会破坏结构，简单转义 */
    static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String blank(String s, String fallback) {
        return s == null || s.trim().isEmpty() ? fallback : s;
    }

    /**
     * 截断长文本。合并请求说明经常是好几段加空行，
     * 原样贴进卡片会把按钮挤到看不见，所以超长截断、连续空行压成一个。
     */
    static String trim(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace("\r\n", "\n").replaceAll("\n{3,}", "\n\n").trim();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }

    /**
     * header 文案：「状态 · 标题」。
     *
     * 标题为空回落到项目名；两个都空就只显示状态。
     * 为什么一定要带标题：群消息列表只显示这一行，只写状态等于没说是哪条请求。
     *
     * 截断按**显示宽度**算，不是字符数：中文一个字占两位宽。
     * 以前按"24 个字符"截，中文标题实际占 48 宽（超出后被飞书再截一次，看着像被切了两次），
     * 而英文项目名只占 24 宽（白白浪费）。现在统一按宽度 38 算：
     * 中文标题能放 19 个字，`1998java/source-admin-new` 这种项目名能完整显示。
     */
    static String headOf(String status, String title, String repoName) {
        String t = blank(title, "");
        if (t.isEmpty()) {
            t = blank(repoName, "");
        }
        return t.isEmpty() ? status : status + " · " + shortenByWidth(t, HEAD_MAX_WIDTH);
    }

    /**
     * 按显示宽度截断：中文/全角算 2，其余算 1。
     *
     * 截断后加省略号，让读者知道"后面还有"。
     * 完整内容一定还会在正文里出现一次，不用担心里面的字丢了。
     */
    static String shortenByWidth(String s, int maxWidth) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        int width = 0;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int cw = isWide(c) ? 2 : 1;
            if (width + cw > maxWidth) {
                return sb.append("…").toString();
            }
            sb.append(c);
            width += cw;
        }
        return s;
    }

    /** 粗略判断是不是"占两格"的字符：CJK 汉字、假名、全角标点都在这个区间 */
    private static boolean isWide(char c) {
        return c >= 0x1100 && (c <= 0x115F        // 韩文字母
                || c == 0x2329 || c == 0x232A
                || (c >= 0x2E80 && c <= 0xA4CF)   // CJK 部首、汉字、假名、全角符号
                || (c >= 0xAC00 && c <= 0xD7A3)   // 韩文音节
                || (c >= 0xF900 && c <= 0xFAFF)   // CJK 兼容汉字
                || (c >= 0xFE30 && c <= 0xFE6F)   // CJK 兼容形式
                || (c >= 0xFF00 && c <= 0xFF60)   // 全角 ASCII
                || (c >= 0xFFE0 && c <= 0xFFE6));
    }

    /** 卡片生成时刻，即"处理时间"。卡片是同步渲染的，和真正处理完的时间差在毫秒级 */
    static String nowText() {
        return LocalDateTime.now().format(SHORT_TIME_FMT);
    }

    /** 把云效时间转成短格式（MM-dd HH:mm），解析不出来时退回原样 */
    static String shortTime(String raw) {
        String full = formatTime(raw);
        if ("未知".equals(full)) {
            return full;
        }
        try {
            return LocalDateTime.parse(full, TIME_FMT).format(SHORT_TIME_FMT);
        } catch (Exception ignore) {
            return full;
        }
    }

    /**
     * 把云效返回的时间变成群里看得懂的样子。
     *
     * 云效不同接口给的时间格式不一样，三种都见过：
     *   2026-11-18T06:20:33Z           UTC，要转成东八区才是本地时间
     *   2026-11-18T14:20:33+08:00      带偏移量
     *   2026-11-18 14:20:33            纯本地时间
     * 逐个试，全失败就原样截到分钟，不抛异常——时间显示不出来不该让卡片发不出去。
     */
    static String formatTime(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "未知";
        }
        String s = raw.trim();
        try {
            return OffsetDateTime.parse(s)
                    .atZoneSameInstant(ZoneId.systemDefault())
                    .format(TIME_FMT);
        } catch (Exception ignore) {
            // 不是带时区的格式，试下一种
        }
        try {
            return Instant.parse(s)
                    .atZone(ZoneId.systemDefault())
                    .format(TIME_FMT);
        } catch (Exception ignore) {
            // 同上
        }
        String t = s.replace('T', ' ');
        return t.length() >= 16 ? t.substring(0, 16) : t;
    }
}
