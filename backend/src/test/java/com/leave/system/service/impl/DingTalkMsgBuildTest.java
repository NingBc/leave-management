package com.leave.system.service.impl;

import com.dingtalk.api.request.OapiMessageCorpconversationAsyncsendV2Request.Msg;
import com.leave.system.service.LeaveNoticeText;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 通知发出去的消息结构: 配了跳转地址发带按钮的卡片, 没配发 markdown 消息。不调用钉钉。 */
class DingTalkMsgBuildTest {

    private static final String LINK = "http://lm.yuanw.tech/login#/dashboard";

    private static LeaveNoticeText.Message message() {
        TreeMap<LocalDate, BigDecimal> d = new TreeMap<>();
        d.put(LocalDate.of(2026, 12, 3), new BigDecimal("0.5"));
        return LeaveNoticeText.compose(LocalDate.of(2026, 12, 7), d, new BigDecimal("7.5"), new BigDecimal("2"),
                LocalDate.of(2026, 12, 31), true, false, null);
    }

    @Test
    @DisplayName("配了地址: action_card, 带「查看年假」按钮, 正文是 Markdown")
    void actionCardWhenLinkConfigured() {
        Msg msg = DingTalkServiceImpl.buildMsg(message(), LINK, "查看年假");

        assertEquals("action_card", msg.getMsgtype());
        assertNull(msg.getMarkdown());
        assertEquals("年假扣减通知", msg.getActionCard().getTitle());
        assertEquals("查看年假", msg.getActionCard().getSingleTitle());
        assertTrue(msg.getActionCard().getMarkdown().contains("**0.5天**"), msg.getActionCard().getMarkdown());
    }

    @Test
    @DisplayName("按钮地址包成钉钉协议链接, 原地址编码后原样还原 (含 # 号), 且指定侧边栏打开")
    void linkIsWrappedForDingTalk() {
        String url = DingTalkServiceImpl.buildMsg(message(), LINK, "查看年假").getActionCard().getSingleUrl();

        assertTrue(url.startsWith("dingtalk://dingtalkclient/page/link?url="), url);
        assertTrue(url.endsWith("&pc_slide=true"), url);
        String encoded = url.substring("dingtalk://dingtalkclient/page/link?url=".length(),
                url.length() - "&pc_slide=true".length());
        assertTrue(!encoded.contains("#") && !encoded.contains("/"), "编码后不能再带 # 和 /: " + encoded);
        assertEquals(LINK, URLDecoder.decode(encoded, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("没配地址 (空或空白): 退回 markdown 消息, 不带按钮")
    void markdownWhenNoLink() {
        for (String link : new String[] { "", "  ", null }) {
            Msg msg = DingTalkServiceImpl.buildMsg(message(), link, "查看年假");
            assertEquals("markdown", msg.getMsgtype(), "link=" + link);
            assertNull(msg.getActionCard());
            assertEquals("年假扣减通知", msg.getMarkdown().getTitle());
            assertTrue(msg.getMarkdown().getText().startsWith("### 年假扣减通知"));
        }
    }

    @Test
    @DisplayName("按钮文字取配置; 配置为空时回落到「查看年假」")
    void buttonTitleFromConfig() {
        assertEquals("打开年假系统",
                DingTalkServiceImpl.buildMsg(message(), LINK, "打开年假系统").getActionCard().getSingleTitle());
        assertEquals("查看年假",
                DingTalkServiceImpl.buildMsg(message(), LINK, " ").getActionCard().getSingleTitle());
        assertEquals("查看年假",
                DingTalkServiceImpl.buildMsg(message(), LINK, null).getActionCard().getSingleTitle());
    }
}
