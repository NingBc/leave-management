package com.leave.system.service;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 钉钉年假通知的文案。只做字符串拼装, 不碰数据库和网络, 便于单测。
 *
 * <p>
 * 两种消息:
 * <ul>
 * <li>扣减通知: 本次实际扣了哪几天, 以及当前剩余; 处于到期提醒期且还有结转时, 把结转作废提醒并进剩余那一行。</li>
 * <li>到期提醒: 没有扣减, 但上年结转还有剩余 (只在 12 月的周一 / 12 月 1 日发)。</li>
 * </ul>
 *
 * <p>
 * 写法上的取舍:
 * <ul>
 * <li>日期写「11月24日」而不是「11-24」, 数字后直接跟「天」, 全部用中文标点, 一眼能读。</li>
 * <li>结转是「剩余」的一部分, 所以写成「剩余 7.5天, 其中上年结转 2天」, 而不是并列的两个数, 免得被理解成 7.5 + 2。</li>
 * <li>结转当天 (12 月 31 日) 仍可休, 过了才作废, 所以写「12月31日 后作废」, 不写「12月31日 作废」。</li>
 * <li>只有一天扣减时压成一行; 多天才逐行列出。</li>
 * </ul>
 */
public final class LeaveNoticeText {

    private LeaveNoticeText() {
    }

    /**
     * 一条通知的三种形态: 钉钉卡片的标题、Markdown 正文 (卡片 / markdown 消息用), 以及纯文本 (演练日志、
     * 没法用 Markdown 的场合)。三者内容一致, 只是排版不同。
     */
    public record Message(String title, String text, String markdown) {
    }

    /** 同 {@link #compose}, 只取纯文本; 没有要说的内容返回 null */
    public static String build(LocalDate today, Map<LocalDate, BigDecimal> deductions,
            BigDecimal totalBalance, BigDecimal carryOverRemaining, LocalDate carryOverExpiry,
            boolean includeExpiry, boolean showCutoff, LocalDate cutoffDate) {
        Message m = compose(today, deductions, totalBalance, carryOverRemaining, carryOverExpiry,
                includeExpiry, showCutoff, cutoffDate);
        return m == null ? null : m.text();
    }

    /**
     * @param today              通知发出的日期, 用来决定日期要不要带年份
     * @param deductions         本次同步实际新扣减的 日期 -> 天数, 可为空
     * @param totalBalance       当前年假剩余, 为空则不写; 负数表示透支
     * @param carryOverRemaining 上年结转还剩多少, 为空按 0 处理
     * @param carryOverExpiry    结转作废日 (当天仍可休), 为空按 today 所在年的 12-31
     * @param includeExpiry      是否处于到期提醒期
     * @param showCutoff         是否在末尾说明「数据截至哪天」。单独补发的提醒不是刚同步完的, 要写;
     *                           跟在同步后面发的不用写
     * @param cutoffDate         最近一次同步的日期, 为空则用不带日期的说法
     * @return 消息; 没有任何要说的内容时返回 null (不要发)
     */
    public static Message compose(LocalDate today, Map<LocalDate, BigDecimal> deductions,
            BigDecimal totalBalance, BigDecimal carryOverRemaining, LocalDate carryOverExpiry,
            boolean includeExpiry, boolean showCutoff, LocalDate cutoffDate) {
        boolean hasDeduction = deductions != null && !deductions.isEmpty();
        boolean hasExpiry = includeExpiry
                && carryOverRemaining != null && carryOverRemaining.compareTo(BigDecimal.ZERO) > 0;
        if (!hasDeduction && !hasExpiry) {
            return null;
        }

        // 纯文本逐行; Markdown 按「块」(块之间空一行, 钉钉 Markdown 单个换行会被吞掉)
        String title = hasDeduction ? "年假扣减通知" : "年假到期提醒";
        List<String> lines = new ArrayList<>();
        List<String> blocks = new ArrayList<>();
        lines.add("【" + title + "】");
        blocks.add("### " + title);
        if (hasDeduction) {
            if (deductions.size() == 1) {
                Map.Entry<LocalDate, BigDecimal> only = deductions.entrySet().iterator().next();
                String dateLabel = formatDateWithWeekday(today, only.getKey());
                lines.add(dateLabel + "扣减 " + days(only.getValue()));
                blocks.add(dateLabel + "扣减 **" + days(only.getValue()) + "**");
            } else {
                BigDecimal total = deductions.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
                lines.add("共扣减 " + days(total) + "：");
                blocks.add("共扣减 **" + days(total) + "**：");
                List<String> items = new ArrayList<>();
                deductions.forEach((date, d) -> {
                    String dateLabel = formatDateWithWeekday(today, date);
                    lines.add(dateLabel + " " + days(d));
                    items.add("- " + dateLabel + "　" + days(d));
                });
                blocks.add(String.join("\n", items));
            }
        }

        boolean overdrawn = totalBalance != null && totalBalance.compareTo(BigDecimal.ZERO) < 0;
        String expiryTail = null;
        String expiryTailMd = null;
        if (hasExpiry) {
            LocalDate expiry = carryOverExpiry != null ? carryOverExpiry : LocalDate.of(today.getYear(), 12, 31);
            expiryTail = "上年结转 " + days(carryOverRemaining) + "，" + formatDate(today, expiry) + " 后作废，请尽快休完。";
            expiryTailMd = "上年结转 **" + days(carryOverRemaining) + "**，**" + formatDate(today, expiry)
                    + "** 后作废，请尽快休完。";
        }

        if (totalBalance == null || overdrawn) {
            if (overdrawn) {
                lines.add("当前年假已透支 " + days(totalBalance.negate()));
                blocks.add("当前年假已透支 **" + days(totalBalance.negate()) + "**");
            }
            if (expiryTail != null) {
                lines.add("⚠️ " + expiryTail);
                blocks.add("> ⚠️ " + expiryTailMd);
            }
        } else if (expiryTail != null) {
            lines.add("⚠️ 当前年假剩余 " + days(totalBalance) + "，其中" + expiryTail);
            blocks.add("当前年假剩余 **" + days(totalBalance) + "**");
            blocks.add("> ⚠️ 其中" + expiryTailMd);
        } else {
            lines.add("当前年假剩余 " + days(totalBalance));
            blocks.add("当前年假剩余 **" + days(totalBalance) + "**");
        }

        if (showCutoff) {
            String cutoff = cutoffDate != null
                    ? "数据截至 " + formatDate(today, cutoffDate) + "，此后请的假同步后才会计入。"
                    : "数据以最近一次同步为准，此后请的假同步后才会计入。";
            lines.add(cutoff);
            blocks.add(cutoff);
        }

        return new Message(title, String.join("\n", lines), String.join("\n\n", blocks));
    }

    /** 12 月 1 日及 12 月的每周一追加到期提醒 (12/1 落在周末时自动在 12 月首个周一随 09:30 同步任务发送) */
    public static boolean isExpiryReminderDay(LocalDate date) {
        return date.getMonthValue() == 12
                && (date.getDayOfWeek() == DayOfWeek.MONDAY || date.getDayOfMonth() == 1);
    }

    /**
     * 从「yyyy-MM-dd HH:mm:ss」这样的同步时间里取出日期; 取不到 (「暂无同步记录」「获取失败」等) 返回 null。
     */
    public static LocalDate parseSyncDate(String lastSyncTime) {
        if (lastSyncTime == null || lastSyncTime.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(lastSyncTime.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String formatDate(LocalDate today, LocalDate date) {
        return date.getYear() == today.getYear()
                ? date.getMonthValue() + "月" + date.getDayOfMonth() + "日"
                : date.getYear() + "年" + date.getMonthValue() + "月" + date.getDayOfMonth() + "日";
    }

    /** 扣减明细日期带上中文星期, 例如「12月3日（周四）」或跨年「2025年12月30日（周二）」 */
    private static String formatDateWithWeekday(LocalDate today, LocalDate date) {
        return formatDate(today, date) + "（" + weekday(date) + "）";
    }

    private static String weekday(LocalDate date) {
        return switch (date.getDayOfWeek()) {
            case MONDAY -> "周一";
            case TUESDAY -> "周二";
            case WEDNESDAY -> "周三";
            case THURSDAY -> "周四";
            case FRIDAY -> "周五";
            case SATURDAY -> "周六";
            case SUNDAY -> "周日";
        };
    }

    /** 1.0 -> "1天", 0.50 -> "0.5天", 10 -> "10天" */
    private static String days(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString() + "天";
    }
}
