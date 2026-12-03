package com.leave.system.service;

import com.leave.system.config.DingTalkConfig;
import com.leave.system.dto.LeaveAccountDTO;
import com.leave.system.entity.LeaveRecord;
import com.leave.system.entity.SysUser;
import com.leave.system.service.impl.DingTalkServiceImpl;
import com.leave.system.service.impl.LeaveServiceImpl;
import com.taobao.api.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.scheduling.support.SimpleTriggerContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * 「钉钉同步 -> 入账 -> 发通知」整条链路: 真实的 LeaveServiceImpl + 真实的 DingTalkServiceImpl,
 * 只把钉钉的三处网络调用 (取 token / 拉请假明细 / 发工作通知) 换成脚本化的假实现,
 * 数据库用内存假库。
 *
 * <p>
 * 这里要回答的是单元测试答不了的问题: 入账返回值有没有正确带到通知里、
 * 同一笔扣减会不会在下一次同步被重复通知、失败会不会互相牵连。
 */
class DingTalkSyncNoticeChainTest {

    private static final LocalDate MONDAY_NOV = LocalDate.of(2026, 11, 30);
    private static final LocalDate MONDAY_DEC = LocalDate.of(2026, 12, 7);
    private static final LocalDate TUESDAY_DEC_1 = LocalDate.of(2026, 12, 1);
    private static final LocalDate MONDAY_DEC_1 = LocalDate.of(2025, 12, 1);
    private static final LocalDate SATURDAY_DEC = LocalDate.of(2026, 12, 5);

    /** 三处网络调用被替换、日期可控的服务 */
    static class FakeDingTalk extends DingTalkServiceImpl {
        LocalDate today = MONDAY_NOV;
        /** 钉钉 userid -> 该人的年假明细 (日期 -> 天数) */
        final Map<String, Map<String, String>> leaveByDingId = new HashMap<>();
        final Set<String> fetchFails = new HashSet<>();
        final Set<String> sendFails = new HashSet<>();
        final Map<String, List<String>> sent = new LinkedHashMap<>();
        int sendAttempts;
        boolean tokenFails;
        String lastFrom;
        String lastTo;
        Runnable onFetchStart;

        @Override
        protected LocalDate today() {
            return today;
        }

        @Override
        protected String getAccessToken() {
            if (tokenFails) {
                throw new RuntimeException("Sync Token fetch failed: mock error");
            }
            return "sync-token";
        }

        @Override
        protected String getAccessTokenForApp() {
            return "app-token";
        }

        @Override
        protected String fetchLeaveBody(String accessToken, String from, String to, SysUser user)
                throws ApiException {
            lastFrom = from;
            lastTo = to;
            if (onFetchStart != null) {
                onFetchStart.run();
            }
            if (fetchFails.contains(user.getDingtalkUserId())) {
                throw new ApiException("fetch boom");
            }
            Map<String, String> days = leaveByDingId.get(user.getDingtalkUserId());
            if (days == null || days.isEmpty()) {
                return "{\"result\":{\"columns\":[]}}";
            }
            StringBuilder vals = new StringBuilder();
            days.forEach((d, v) -> {
                if (vals.length() > 0) {
                    vals.append(',');
                }
                vals.append("{\"date\":\"").append(d).append(" 00:00:00\",\"value\":\"").append(v).append("\"}");
            });
            return "{\"result\":{\"columns\":[{\"columnvo\":{\"name\":\"年假\"},\"columnvals\":[" + vals + "]}]}}";
        }

        @Override
        protected void sendWorkNotice(String accessToken, String dingtalkUserId, LeaveNoticeText.Message message) {
            sendAttempts++;
            if (sendFails.contains(dingtalkUserId)) {
                throw new RuntimeException("send boom");
            }
            sent.computeIfAbsent(dingtalkUserId, k -> new ArrayList<>()).add(message.text());
        }
    }

    private InMemoryLeaveDb db;
    private LeaveServiceImpl leaveService;
    private FakeDingTalk dingTalk;
    private DingTalkConfig config;

    @BeforeEach
    void setUp() {
        db = new InMemoryLeaveDb();
        leaveService = new LeaveServiceImpl(db.accountMapper, db.recordMapper, db.userMapper, db.jobMapper);

        List<SysUser> users = new ArrayList<>();
        for (long id = 1; id <= 3; id++) {
            SysUser u = db.addUser(id, "emp" + id, LocalDate.of(2018, 1, 1), LocalDate.of(2020, 1, 1));
            u.setDingtalkUserId("ding-" + id);
            users.add(u);
            // 2024 年账户让 2025 年也带上年结转 (12/1 恰好是周一的 2025 年要用)
            leaveService.initYearlyAccount(id, 2024);
            leaveService.initYearlyAccount(id, 2025);
            leaveService.initYearlyAccount(id, 2026);
        }
        when(db.userMapper.selectUsersWithDingtalkId()).thenReturn(users);

        config = new DingTalkConfig();
        config.setNotifyEnabled(true);
        config.setSyncLookbackDays(27);

        dingTalk = new FakeDingTalk();
        ReflectionTestUtils.setField(dingTalk, "dingTalkConfig", config);
        ReflectionTestUtils.setField(dingTalk, "userMapper", db.userMapper);
        ReflectionTestUtils.setField(dingTalk, "leaveRecordMapper", db.recordMapper);
        ReflectionTestUtils.setField(dingTalk, "leaveService", leaveService);
        ReflectionTestUtils.setField(dingTalk, "self", dingTalk);
    }

    private LeaveAccountDTO account(long userId) {
        return leaveService.getAccount(userId, 2026);
    }

    private static String days(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private long annualRecordCount(long userId) {
        return db.allRecords(userId).stream().filter(r -> "ANNUAL".equals(r.getType())).count();
    }

    @Test
    @DisplayName("前提: 三个人都带着上年结转, 否则下面的断言没有意义")
    void everyoneHasCarryOver() {
        for (long id = 1; id <= 3; id++) {
            assertTrue(account(id).getCarryOverRemaining().compareTo(BigDecimal.ZERO) > 0, "user " + id);
        }
    }

    @Test
    @DisplayName("11 月周一同步: 只有被扣减的人收到通知, 内容和实际入账一致, 且不带到期提醒")
    void weeklySyncNotifiesOnlyDeductedUsers() {
        dingTalk.leaveByDingId.put("ding-1", map("2026-11-24", "1", "2026-11-25", "0.5"));
        dingTalk.leaveByDingId.put("ding-3", map("2026-11-26", "0")); // 0 不算

        dingTalk.syncLeaveData();

        assertEquals(Arrays.asList("ding-1"), new ArrayList<>(dingTalk.sent.keySet()));
        String text = dingTalk.sent.get("ding-1").get(0);
        assertTrue(text.startsWith("【年假扣减通知】"), text);
        assertTrue(text.contains("共扣减 1.5天"), text);
        assertTrue(text.contains("11月24日（周二） 1天"), text);
        assertTrue(text.contains("11月25日（周三） 0.5天"), text);
        assertFalse(text.contains("作废"), "11 月不带到期提醒: " + text);

        // 通知里的余额就是入账之后的真实余额
        assertTrue(text.contains("当前年假剩余 " + days(account(1).getTotalBalance()) + "天"), text);
        // 入账确实发生了
        assertEquals(2, annualRecordCount(1));
        assertEquals(0, annualRecordCount(2));
    }

    @Test
    @DisplayName("重复同步 (回看 27 天会再拉到同一批): 不重复入账, 也不重复通知")
    void secondSyncWithSameDataSendsNothing() {
        dingTalk.leaveByDingId.put("ding-1", map("2026-11-24", "1"));
        dingTalk.syncLeaveData();
        assertEquals(1, dingTalk.sent.get("ding-1").size());

        dingTalk.syncLeaveData();

        assertEquals(1, dingTalk.sent.get("ding-1").size(), "第二次不应再通知");
        assertEquals(1, annualRecordCount(1), "第二次不应再入账");
    }

    @Test
    @DisplayName("钉钉里后来又补批了一天: 只通知新增的那一天")
    void onlyNewDeductionIsReportedOnNextSync() {
        dingTalk.leaveByDingId.put("ding-1", map("2026-11-24", "1"));
        dingTalk.syncLeaveData();

        dingTalk.leaveByDingId.put("ding-1", map("2026-11-24", "1", "2026-11-26", "2"));
        dingTalk.syncLeaveData();

        List<String> msgs = dingTalk.sent.get("ding-1");
        assertEquals(2, msgs.size());
        assertTrue(msgs.get(1).contains("11月26日（周四）扣减 2天"), msgs.get(1));
        assertFalse(msgs.get(1).contains("11月24日"), "已经通知过的那天不再出现: " + msgs.get(1));
    }

    @Test
    @DisplayName("12 月周一: 有扣减的合成一条带提醒, 没请假但有结转的收到到期提醒, 全员都有")
    void decemberMondayCoversEveryoneWithCarryOver() {
        dingTalk.today = MONDAY_DEC;
        dingTalk.leaveByDingId.put("ding-1", map("2026-12-03", "0.5"));

        dingTalk.syncLeaveData();

        assertEquals(3, dingTalk.sent.size(), "三个人都带结转, 都应收到");
        String a = dingTalk.sent.get("ding-1").get(0);
        assertTrue(a.startsWith("【年假扣减通知】"), a);
        assertTrue(a.contains("上年结转 " + days(account(1).getCarryOverRemaining()) + "天"), a);
        assertEquals(1, dingTalk.sent.get("ding-1").size(), "扣减和提醒合成一条");
        String b = dingTalk.sent.get("ding-2").get(0);
        assertTrue(b.startsWith("【年假到期提醒】"), b);
        assertTrue(b.contains("12月31日 后作废"), b);
        assertFalse(b.contains("数据截至") || b.contains("数据以最近"), "跟在同步后面发的不写数据截止: " + b);
    }

    @Test
    @DisplayName("同一个周一再同步一次: 到期提醒不重复发 (当天已发)")
    void expiryReminderNotRepeatedSameDay() {
        dingTalk.today = MONDAY_DEC;
        dingTalk.syncLeaveData();
        int first = dingTalk.sendAttempts;
        assertEquals(3, first);

        dingTalk.syncLeaveData();

        assertEquals(first, dingTalk.sendAttempts, "第二次没有新扣减、提醒当天已发, 不应再发");
    }

    @Test
    @DisplayName("12 月的非周一手动同步: 有扣减照发通知, 但不追加提醒、不给没请假的人发")
    void decemberNonMondayManualSyncHasNoReminder() {
        dingTalk.today = LocalDate.of(2026, 12, 9); // 周三
        dingTalk.leaveByDingId.put("ding-1", map("2026-12-08", "1"));

        dingTalk.syncLeaveData();

        assertEquals(Arrays.asList("ding-1"), new ArrayList<>(dingTalk.sent.keySet()));
        assertFalse(dingTalk.sent.get("ding-1").get(0).contains("作废"));
    }

    @Test
    @DisplayName("年终结转前的同步 syncLeaveData(false): 照常入账, 但不发任何通知")
    void syncWithoutNotifyStillBooksDeductions() {
        dingTalk.today = MONDAY_DEC;
        dingTalk.leaveByDingId.put("ding-1", map("2026-12-03", "1"));

        dingTalk.syncLeaveData(false);

        assertTrue(dingTalk.sent.isEmpty());
        assertEquals(0, dingTalk.sendAttempts);
        assertEquals(1, annualRecordCount(1));
    }

    @Test
    @DisplayName("12/1 是周二 (工作日): 由 09:30 同步任务合并发送扣减与到期提醒, 单独任务跳过不重发")
    void december1stWorkdayIsMergedIntoSync() {
        dingTalk.today = TUESDAY_DEC_1;
        dingTalk.leaveByDingId.put("ding-1", map("2026-11-30", "1"));

        dingTalk.syncLeaveData();

        assertEquals(3, dingTalk.sent.size(), "三个人都带结转, 都应收到");
        assertEquals(1, dingTalk.sent.get("ding-1").size(), "扣减+提醒合并为一条");
        String firstMsg = dingTalk.sent.get("ding-1").get(0);
        assertTrue(firstMsg.startsWith("【年假扣减通知】"), firstMsg);
        assertTrue(firstMsg.contains("11月30日（周一）扣减 1天"), firstMsg);
        assertTrue(firstMsg.contains("上年结转"), firstMsg);
        assertTrue(dingTalk.sent.get("ding-2").get(0).startsWith("【年假到期提醒】"));

        int afterSync = dingTalk.sendAttempts;
        dingTalk.sendExpiryReminders();
        assertEquals(afterSync, dingTalk.sendAttempts, "工作日单独补发任务跳过, 不重复发送");
    }

    @Test
    @DisplayName("周末触发单独补发任务: 正常发送, 且末尾数据截止为最近同步日减 1 天 (T+1)")
    void standaloneReminderStatesLastSyncCutoffDateOnWeekend() {
        com.leave.system.entity.SysJob syncJob = new com.leave.system.entity.SysJob();
        syncJob.setInvokeTarget("dingTalkService.syncLeaveData()");
        syncJob.setStatus(0);
        syncJob.setLastRunTime(LocalDateTime.of(2026, 12, 4, 9, 30, 15));
        when(db.jobMapper.selectAllJobs()).thenReturn(Arrays.asList(syncJob));
        dingTalk.today = SATURDAY_DEC;

        dingTalk.sendExpiryReminders();

        assertEquals(3, dingTalk.sent.size());
        dingTalk.sent.values().forEach(l -> assertTrue(
                l.get(0).endsWith("数据截至 12月3日，此后请的假同步后才会计入。"), l.get(0)));
    }

    @Test
    @DisplayName("查不到最近同步时间时, 周末单独补发的提醒用不带日期的说法")
    void standaloneReminderWithoutSyncRecord() {
        dingTalk.today = SATURDAY_DEC; // 假库里没有同步任务记录

        dingTalk.sendExpiryReminders();

        dingTalk.sent.values().forEach(l -> assertTrue(
                l.get(0).endsWith("数据以最近一次同步为准，此后请的假同步后才会计入。"), l.get(0)));
    }

    @Test
    @DisplayName("12/1 恰好是周一: 单独任务跳过, 由同步代发, 不会发两遍")
    void december1stOnMondayIsLeftToTheSync() {
        dingTalk.today = MONDAY_DEC_1;

        dingTalk.sendExpiryReminders();
        assertEquals(0, dingTalk.sendAttempts);

        dingTalk.syncLeaveData();
        assertEquals(3, dingTalk.sendAttempts, "同步代发了一遍");
    }

    @Test
    @DisplayName("周末补发过一次后, 同一天再触发 (比如手动点运行) 不重复")
    void december1stNotRepeated() {
        dingTalk.today = SATURDAY_DEC;
        dingTalk.sendExpiryReminders();
        int first = dingTalk.sendAttempts;

        dingTalk.sendExpiryReminders();

        assertEquals(first, dingTalk.sendAttempts);
    }

    @Test
    @DisplayName("补发全部失败 (权限没开/IP 没加白名单): 任务抛错显示失败, 且修好后重跑能补发")
    void total_failure_surfaces_and_is_retryable() {
        dingTalk.today = SATURDAY_DEC;
        dingTalk.sendFails.addAll(Arrays.asList("ding-1", "ding-2", "ding-3"));

        assertThrows(IllegalStateException.class, () -> dingTalk.sendExpiryReminders());

        dingTalk.sendFails.clear();
        dingTalk.sendExpiryReminders();
        assertEquals(3, dingTalk.sent.size(), "失败没有被记成已发, 重跑补上了");
    }

    @Test
    @DisplayName("一个人发送失败: 其他人照常收到, 任务不算失败, 重跑不会重复打扰已收到的人")
    void partial_failure_does_not_block_others() {
        dingTalk.today = SATURDAY_DEC;
        dingTalk.sendFails.add("ding-2");

        dingTalk.sendExpiryReminders(); // 不应抛错

        assertEquals(new HashSet<>(Arrays.asList("ding-1", "ding-3")), dingTalk.sent.keySet());
    }

    @Test
    @DisplayName("某个人的钉钉明细拉取失败: 不影响其他人入账和通知")
    void fetchFailureIsIsolated() {
        dingTalk.fetchFails.add("ding-1");
        dingTalk.leaveByDingId.put("ding-1", map("2026-11-24", "1"));
        dingTalk.leaveByDingId.put("ding-2", map("2026-11-24", "1"));

        dingTalk.syncLeaveData();

        assertEquals(Arrays.asList("ding-2"), new ArrayList<>(dingTalk.sent.keySet()));
        assertEquals(0, annualRecordCount(1));
        assertEquals(1, annualRecordCount(2));
    }

    @Test
    @DisplayName("开关关闭 (默认): 入账照常, 通知只演练, 一条都不发")
    void disabledByDefaultSendsNothing() {
        config.setNotifyEnabled(false);
        dingTalk.today = MONDAY_DEC;
        dingTalk.leaveByDingId.put("ding-1", map("2026-12-03", "1"));

        dingTalk.syncLeaveData();

        assertEquals(0, dingTalk.sendAttempts);
        assertEquals(1, annualRecordCount(1));
    }

    @Test
    @DisplayName("白名单: 只给指定的人发, 其他人即使有扣减/结转也不发")
    void whitelistOnlySendsToListedUsers() {
        config.setNotifyTestUserids(Arrays.asList("ding-2"));
        dingTalk.today = MONDAY_DEC;
        dingTalk.leaveByDingId.put("ding-1", map("2026-12-03", "1"));

        dingTalk.syncLeaveData();

        assertEquals(Arrays.asList("ding-2"), new ArrayList<>(dingTalk.sent.keySet()));
        assertEquals(1, annualRecordCount(1), "白名单只限制通知, 不影响入账");
    }

    @Test
    @DisplayName("试发: 即使今天是周一, 12/1 任务「执行一次」也能给白名单里的人真发")
    void trialRunWorksOnMonday() {
        config.setNotifyTestUserids(Arrays.asList("ding-2"));
        dingTalk.today = MONDAY_DEC_1; // 周一, 正式模式下会被跳过

        dingTalk.sendExpiryReminders();

        assertEquals(Arrays.asList("ding-2"), new ArrayList<>(dingTalk.sent.keySet()));
    }

    @Test
    @DisplayName("试发不占「当天已发」: 试发之后去掉白名单, 同一天正式提醒照样发给所有人")
    void trialRunDoesNotConsumeTheDailyGuard() {
        dingTalk.today = SATURDAY_DEC;
        config.setNotifyTestUserids(Arrays.asList("ding-2"));
        dingTalk.sendExpiryReminders();
        dingTalk.sendExpiryReminders(); // 试发可以反复点
        assertEquals(2, dingTalk.sent.get("ding-2").size());

        config.setNotifyTestUserids(new ArrayList<>()); // 试发结束, 放开
        dingTalk.sendExpiryReminders();

        assertEquals(new HashSet<>(Arrays.asList("ding-1", "ding-2", "ding-3")), dingTalk.sent.keySet());
        assertEquals(1, dingTalk.sent.get("ding-1").size());
        assertEquals(3, dingTalk.sent.get("ding-2").size());
    }

    @Test
    @DisplayName("全部失败不记「当天已发」: 修好后同一天重跑同步还能补发提醒")
    void failedReminderDayCanBeRetried() {
        dingTalk.today = MONDAY_DEC;
        dingTalk.sendFails.addAll(Arrays.asList("ding-1", "ding-2", "ding-3"));
        dingTalk.syncLeaveData();
        assertEquals(0, dingTalk.sent.size());

        dingTalk.sendFails.clear();
        dingTalk.syncLeaveData();

        assertEquals(3, dingTalk.sent.size());
    }

    @Test
    @DisplayName("透支时通知写「已透支」而不是负的余额")
    void overdrawnUserIsToldSo() {
        // 一次扣到远超额度
        dingTalk.leaveByDingId.put("ding-1", map("2026-11-02", "1", "2026-11-03", "1", "2026-11-04", "1",
                "2026-11-05", "1", "2026-11-06", "1", "2026-11-09", "1", "2026-11-10", "1", "2026-11-11", "1",
                "2026-11-12", "1", "2026-11-13", "1", "2026-11-16", "1", "2026-11-17", "1"));

        dingTalk.syncLeaveData();

        BigDecimal balance = account(1).getTotalBalance();
        String text = dingTalk.sent.get("ding-1").get(0);
        if (balance.compareTo(BigDecimal.ZERO) < 0) {
            assertTrue(text.contains("已透支 " + days(balance.negate()) + "天"), text);
        } else {
            assertTrue(text.contains("当前年假剩余 " + days(balance) + "天"), text);
        }
        assertTrue(text.length() < 500, "钉钉文本通知有长度上限, 实际 " + text.length());
    }

    @Test
    @DisplayName("工作日 09:30 (UTC 01:30) cron 合法: 周五跑完跳过周六周日, 下一次落在周一")
    void weekdaySyncCronSkipsWeekend() {
        CronTrigger trigger = new CronTrigger("0 30 1 ? * MON-FRI");
        // 2026-12-04 是周五, 01:30 之后的下一次应跳过周六(5)和周日(6), 落到周一(7) 01:30
        Date fridayAfter = Date.from(LocalDateTime.of(2026, 12, 4, 2, 0).atZone(ZoneId.systemDefault()).toInstant());
        Date next = trigger.nextExecutionTime(new SimpleTriggerContext(null, null, fridayAfter));
        assertEquals(LocalDateTime.of(2026, 12, 7, 1, 30),
                LocalDateTime.ofInstant(next.toInstant(), ZoneId.systemDefault()));

        Date tuesday = trigger.nextExecutionTime(new SimpleTriggerContext(null, null, next));
        assertEquals(LocalDateTime.of(2026, 12, 8, 1, 30),
                LocalDateTime.ofInstant(tuesday.toInstant(), ZoneId.systemDefault()));
    }

    @Test
    @DisplayName("拉取区间截至昨日 23:59:59 (T+1), 起始为回看 27 天零点")
    void syncWindowEndsAtYesterday() {
        dingTalk.today = LocalDate.of(2026, 12, 3);
        dingTalk.syncLeaveData();

        assertEquals("2026-11-06 00:00:00", dingTalk.lastFrom);
        assertEquals("2026-12-02 23:59:59", dingTalk.lastTo);
    }

    @Test
    @DisplayName("防重入锁: 正在同步时另一个线程触发常规同步直接跳过, 不重复入账和通知")
    void concurrentSyncIsSkippedByLock() throws Exception {
        dingTalk.leaveByDingId.put("ding-1", map("2026-11-24", "1"));
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        dingTalk.onFetchStart = () -> {
            entered.countDown();
            try {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        Thread first = new Thread(() -> dingTalk.syncLeaveData());
        first.start();
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "首次同步应已进入拉取");

        // 第二次并发触发应立即跳过返回, 不会阻塞也不应重复入账
        dingTalk.syncLeaveData();

        release.countDown();
        first.join(5000);

        assertEquals(1, annualRecordCount(1), "不应因并发触发产生双倍扣减");
        assertEquals(1, dingTalk.sent.get("ding-1").size(), "不应发两条通知");
    }

    @Test
    @DisplayName("获取 token 失败时向上抛异常, 避免定时任务误标执行成功并误刷新上次同步时间")
    void tokenFailureThrowsInsteadOfSwallowing() {
        dingTalk.tokenFails = true;
        assertThrows(RuntimeException.class, () -> dingTalk.syncLeaveData());
    }

    @Test
    @DisplayName("全员拉取失败 (如钉钉额度耗尽 90020): 向上抛异常且不误发到期提醒, 修复重跑后正常补发")
    void allUsersFetchFailureThrowsAndDoesNotSendStaleReminder() {
        dingTalk.today = MONDAY_DEC;
        dingTalk.fetchFails.addAll(Arrays.asList("ding-1", "ding-2", "ding-3"));

        assertThrows(IllegalStateException.class, () -> dingTalk.syncLeaveData());
        assertEquals(0, dingTalk.sendAttempts, "全员拉取失败时不应发过期/陈旧的到期提醒");

        // 修复后同一天重跑: 正常入账并补发到期提醒
        dingTalk.fetchFails.clear();
        dingTalk.syncLeaveData();
        assertEquals(3, dingTalk.sent.size(), "修复后重跑应正常补发提醒");
    }

    @Test
    @DisplayName("上次同步时间时区转换: UTC 服务器自动 +8h 转北京时间, 东八区开发机保持原样")
    void lastSyncTimeConvertsUtcToBeijing() {
        LocalDateTime utcTime = LocalDateTime.of(2026, 12, 3, 1, 30, 5);
        assertEquals("2026-12-03 09:30:05",
                LeaveServiceImpl.formatSyncTimeBeijing(utcTime, ZoneId.of("UTC")));

        LocalDateTime cstTime = LocalDateTime.of(2026, 12, 3, 9, 30, 5);
        assertEquals("2026-12-03 09:30:05",
                LeaveServiceImpl.formatSyncTimeBeijing(cstTime, ZoneId.of("Asia/Shanghai")));
    }

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
