package com.leave.system.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 年假钉钉通知的文案与「哪天追加到期提醒」的判断。 */
class LeaveNoticeTextTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7); // 周一
    private static final LocalDate EXPIRY = LocalDate.of(2026, 12, 31);

    private static TreeMap<LocalDate, BigDecimal> oneDay() {
        TreeMap<LocalDate, BigDecimal> m = new TreeMap<>();
        m.put(LocalDate.of(2026, 12, 3), new BigDecimal("0.5"));
        return m;
    }

    private static TreeMap<LocalDate, BigDecimal> twoDays() {
        TreeMap<LocalDate, BigDecimal> m = new TreeMap<>();
        m.put(LocalDate.of(2026, 12, 3), new BigDecimal("0.5"));
        m.put(LocalDate.of(2026, 12, 2), new BigDecimal("1.0"));
        return m;
    }

    private static String build(TreeMap<LocalDate, BigDecimal> deductions, String total, String carry,
            boolean includeExpiry, boolean showCutoff, LocalDate cutoff) {
        return LeaveNoticeText.build(TODAY, deductions,
                total == null ? null : new BigDecimal(total),
                carry == null ? null : new BigDecimal(carry),
                EXPIRY, includeExpiry, showCutoff, cutoff);
    }

    @Test
    @DisplayName("只扣了一天: 压成一行, 带星期几, 不用列表")
    void singleDayDeduction() {
        assertEquals("【年假扣减通知】\n"
                + "12月3日（周四）扣减 0.5天\n"
                + "当前年假剩余 7.5天",
                build(oneDay(), "7.50", "0", false, false, null));
    }

    @Test
    @DisplayName("扣了多天: 先给合计, 再按日期先后逐行列出并带星期几, 天数去掉多余的 0")
    void multiDayDeduction() {
        assertEquals("【年假扣减通知】\n"
                + "共扣减 1.5天：\n"
                + "12月2日（周三） 1天\n"
                + "12月3日（周四） 0.5天\n"
                + "当前年假剩余 7.5天",
                build(twoDays(), "7.5", "0", false, false, null));
    }

    @Test
    @DisplayName("扣减 + 提醒期: 结转并进「剩余」那一行, 写明是其中的一部分, 不并列成两个数")
    void deductionWithExpiry() {
        assertEquals("【年假扣减通知】\n"
                + "共扣减 1.5天：\n"
                + "12月2日（周三） 1天\n"
                + "12月3日（周四） 0.5天\n"
                + "⚠️ 当前年假剩余 7.5天，其中上年结转 2天，12月31日 后作废，请尽快休完。",
                build(twoDays(), "7.5", "2", true, false, null));
    }

    @Test
    @DisplayName("没扣减但有结转: 到期提醒, 跟在同步后面发的不写数据截止")
    void expiryOnlyRightAfterSync() {
        assertEquals("【年假到期提醒】\n"
                + "⚠️ 当前年假剩余 9天，其中上年结转 3.5天，12月31日 后作废，请尽快休完。",
                build(null, "9", "3.5", true, false, null));
    }

    @Test
    @DisplayName("单独补发的提醒: 末尾写明数据截至哪天, 提醒此后请的假还没计入")
    void standaloneReminderStatesDataCutoff() {
        assertEquals("【年假到期提醒】\n"
                + "⚠️ 当前年假剩余 9天，其中上年结转 3.5天，12月31日 后作废，请尽快休完。\n"
                + "数据截至 11月30日，此后请的假同步后才会计入。",
                LeaveNoticeText.build(LocalDate.of(2026, 12, 1), new TreeMap<>(), new BigDecimal("9"),
                        new BigDecimal("3.5"), EXPIRY, true, true, LocalDate.of(2026, 11, 30)));
    }

    @Test
    @DisplayName("查不到最近同步日期: 用不带日期的说法, 不能写成「截至 null」")
    void standaloneReminderWithoutKnownCutoff() {
        String text = build(null, "9", "3.5", true, true, null);
        assertTrue(text.endsWith("数据以最近一次同步为准，此后请的假同步后才会计入。"), text);
        assertFalse(text.contains("null"), text);
    }

    @Test
    @DisplayName("没扣减、结转为 0 或为空: 没东西可说, 返回 null 不发")
    void nothingToSay() {
        assertNull(build(new TreeMap<>(), "9", "0", true, true, null));
        assertNull(build(null, "9", null, true, true, null));
    }

    @Test
    @DisplayName("没扣减且不在提醒期: 即使有结转也不发")
    void expiryOffMeansNoMessage() {
        assertNull(build(new TreeMap<>(), "9", "3", false, false, null));
    }

    @Test
    @DisplayName("非提醒期的扣减通知不带结转提醒, 即使还有结转")
    void deductionWithoutExpiryWindowHasNoWarning() {
        String text = build(twoDays(), "7.5", "2", false, false, null);
        assertFalse(text.contains("作废") || text.contains("结转"), text);
    }

    @Test
    @DisplayName("余额为负: 写已透支, 不写负数")
    void overdrawn() {
        String text = build(twoDays(), "-1.5", "0", false, false, null);
        assertTrue(text.contains("当前年假已透支 1.5天"), text);
        assertFalse(text.contains("剩余") || text.contains("-"), text);
    }

    @Test
    @DisplayName("没有余额数据时只写扣减, 不写 null")
    void missingBalance() {
        String text = build(oneDay(), null, null, false, false, null);
        assertEquals("【年假扣减通知】\n12月3日（周四）扣减 0.5天", text);
    }

    @Test
    @DisplayName("补批的跨年请假带完整年份和星期几")
    void crossYearDateKeepsYear() {
        TreeMap<LocalDate, BigDecimal> m = new TreeMap<>();
        m.put(LocalDate.of(2025, 12, 30), new BigDecimal("1"));
        String text = LeaveNoticeText.build(LocalDate.of(2026, 1, 5), m, new BigDecimal("4"),
                BigDecimal.ZERO, null, false, false, null);
        assertTrue(text.contains("2025年12月30日（周二）扣减 1天"), text);
    }

    @Test
    @DisplayName("没传作废日: 按今年 12 月 31 日")
    void defaultExpiryDate() {
        String text = LeaveNoticeText.build(TODAY, null, new BigDecimal("9"), new BigDecimal("3"),
                null, true, false, null);
        assertTrue(text.contains("12月31日 后作废"), text);
    }

    @Test
    @DisplayName("最坏情况 (回看 27 天都有扣减 + 星期 + 提醒 + 截止说明) 仍远小于钉钉通知的长度上限 (2048 字符)")
    void worstCaseLengthIsSafe() {
        TreeMap<LocalDate, BigDecimal> m = new TreeMap<>();
        for (int i = 0; i < 27; i++) {
            m.put(LocalDate.of(2026, 11, 10).plusDays(i), new BigDecimal("0.5"));
        }
        String text = LeaveNoticeText.build(TODAY, m, new BigDecimal("12.5"), new BigDecimal("3.5"),
                EXPIRY, true, true, LocalDate.of(2026, 11, 30));
        assertTrue(text.length() < 1000, "实际 " + text.length());
    }

    @Test
    @DisplayName("Markdown: 标题 + 加粗关键数字 + 列表 + 引用, 块之间空一行 (钉钉会吞掉单个换行)")
    void markdownLayout() {
        LeaveNoticeText.Message m = LeaveNoticeText.compose(TODAY, twoDays(), new BigDecimal("7.5"),
                new BigDecimal("2"), EXPIRY, true, false, null);
        assertEquals("年假扣减通知", m.title());
        assertEquals("### 年假扣减通知\n\n"
                + "共扣减 **1.5天**：\n\n"
                + "- 12月2日（周三）　1天\n"
                + "- 12月3日（周四）　0.5天\n\n"
                + "当前年假剩余 **7.5天**\n\n"
                + "> ⚠️ 其中上年结转 **2天**，**12月31日** 后作废，请尽快休完。",
                m.markdown());
    }

    @Test
    @DisplayName("Markdown: 单日扣减一行; 到期提醒带数据截止说明")
    void markdownSingleDayAndReminder() {
        assertEquals("### 年假扣减通知\n\n12月3日（周四）扣减 **0.5天**\n\n当前年假剩余 **7.5天**",
                LeaveNoticeText.compose(TODAY, oneDay(), new BigDecimal("7.5"), BigDecimal.ZERO, EXPIRY,
                        false, false, null).markdown());
        LeaveNoticeText.Message r = LeaveNoticeText.compose(LocalDate.of(2026, 12, 1), null, new BigDecimal("9"),
                new BigDecimal("4.5"), EXPIRY, true, true, LocalDate.of(2026, 11, 30));
        assertEquals("年假到期提醒", r.title());
        assertEquals("### 年假到期提醒\n\n"
                + "当前年假剩余 **9天**\n\n"
                + "> ⚠️ 其中上年结转 **4.5天**，**12月31日** 后作废，请尽快休完。\n\n"
                + "数据截至 11月30日，此后请的假同步后才会计入。", r.markdown());
    }

    @Test
    @DisplayName("Markdown: 透支写已透支, 没有余额数据时不写 null")
    void markdownOverdrawnAndMissingBalance() {
        String over = LeaveNoticeText.compose(TODAY, oneDay(), new BigDecimal("-1.5"), BigDecimal.ZERO, EXPIRY,
                false, false, null).markdown();
        assertTrue(over.contains("当前年假已透支 **1.5天**"), over);
        String none = LeaveNoticeText.compose(TODAY, oneDay(), null, null, EXPIRY, false, false, null).markdown();
        assertFalse(none.contains("null"), none);
    }

    @Test
    @DisplayName("没有要说的内容: compose 返回 null, 和 build 一致")
    void composeNullWhenNothingToSay() {
        assertNull(LeaveNoticeText.compose(TODAY, new TreeMap<>(), new BigDecimal("9"), BigDecimal.ZERO, EXPIRY,
                true, true, null));
    }

    @Test
    @DisplayName("12 月 1 日和 12 月的周一算到期提醒日")
    void expiryReminderDay() {
        // 2026-12: 周一是 7 / 14 / 21 / 28; 12-01 是周二 (工作日同步合并发送)
        for (int d : new int[] { 1, 7, 14, 21, 28 }) {
            assertTrue(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2026, 12, d)), "12-" + d);
        }
        assertFalse(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2026, 12, 2)));
        assertFalse(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2026, 12, 8)));
        // 11 月的周一与 11 月 1 日都不算
        assertFalse(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2026, 11, 1)));
        assertFalse(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2026, 11, 30)));
        // 2027-01-01 / 2027-01-04 是 1 月, 不算
        assertFalse(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2027, 1, 1)));
        assertFalse(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2027, 1, 4)));
        // 12-01 恰好是周一的年份 (2025-12-01)
        assertTrue(LeaveNoticeText.isExpiryReminderDay(LocalDate.of(2025, 12, 1)));
    }

    @Test
    @DisplayName("从页面同样用的「最近同步时间」里取日期; 「暂无同步记录」等取不到返回 null")
    void parseSyncDate() {
        assertEquals(LocalDate.of(2026, 11, 30), LeaveNoticeText.parseSyncDate("2026-11-30 02:00:15"));
        assertNull(LeaveNoticeText.parseSyncDate("暂无同步记录"));
        assertNull(LeaveNoticeText.parseSyncDate("获取失败"));
        assertNull(LeaveNoticeText.parseSyncDate(null));
        assertNull(LeaveNoticeText.parseSyncDate(""));
    }
}
