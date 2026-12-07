package com.yiyu.mergebot.feishu;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yiyu.mergebot.config.FeishuProperties;
import com.yiyu.mergebot.yunxiao.MrView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @ 标签必须以原始尖括号进卡片，且只出现在待审批卡上。
 *
 * 卡片正文其他地方都过 esc()，唯独 at 标签不能转义：
 * 一旦变成 &lt;at ...&gt;，飞书只会把它当成一串文字显示，人也不会收到提醒。
 */
class CardFactoryMentionTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private CardFactory factory(String... people) {
        FeishuProperties props = new FeishuProperties();
        FeishuProperties.MentionRule rule = new FeishuProperties.MentionRule();
        rule.setPrefix("1998java/");
        rule.setPeople(Arrays.asList(people));
        props.getMentionRules().add(rule);
        props.setMentionFallbackAll(true);
        return new CardFactory(new MentionResolver(props));
    }

    private MrView mr() throws Exception {
        return MrView.of(mapper.readTree("{\"title\":\"修复订单导出超时\",\"status\":\"TO_BE_MERGED\","
                + "\"sourceBranch\":\"dev\",\"targetBranch\":\"test\",\"authorName\":\"李四\"}"));
    }

    @Test
    @DisplayName("待审批卡：at 标签原样输出，没有被转义成文字")
    void approvalCardKeepsRawAtTag() throws Exception {
        String json = factory("ou_lead").approvalCard(
                "1998java/user_center", "2813489", "36", mr(), Collections.emptyList(), "");

        // JSON 序列化会把标签里的双引号写成 \"，这是正常的；真正不能出现的是 esc() 产生的 &lt;
        assertTrue(json.contains("<at id=") && json.contains("ou_lead"), "at 标签必须原样出现在卡片里");
        assertFalse(json.contains("&lt;at"), "转义后飞书不会识别为 @人");
    }

    @Test
    @DisplayName("未命中的仓库走 @所有人")
    void approvalCardFallbackAll() throws Exception {
        String json = factory("ou_lead").approvalCard(
                "other-group/demo", "2813489", "36", mr(), Collections.emptyList(), "");

        assertTrue(json.contains("<at id=all></at>"));
    }

    @Test
    @DisplayName("结果卡不再 @ 一次：它是同一条消息的原地更新，重复 @ 属于打扰")
    void resultCardHasNoAtTag() throws Exception {
        String json = factory("ou_lead").resultCard("1998java/user_center", "修复订单导出超时",
                ResultKind.MERGED, "张三（123456）", "已合并进 test", mr(), "", "");

        assertFalse(json.contains("<at "), "结果卡不应该再触发一次提醒");
    }
}
