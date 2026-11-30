package com.leave.system.service.impl;

import com.leave.system.config.DingTalkConfig;
import com.leave.system.dto.LeaveAccountDTO;
import com.leave.system.entity.SysUser;
import com.leave.system.service.LeaveNoticeText;
import com.leave.system.service.LeaveService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 同步之后「谁收到什么通知」的编排: 有扣减的发扣减通知, 提醒期内没扣减但有结转的发到期提醒,
 * 开关关闭时只演练不发, 白名单只给指定的人发, 单个人发送失败不影响别人。
 * 发送点被子类覆盖, 不会真的调用钉钉。
 */
class DingTalkNoticeFlowTest {

    /** 记录发送而不调钉钉的实现 */
    private static class RecordingService extends DingTalkServiceImpl {
        final Map<String, String> sent = new LinkedHashMap<>();
        int tokenFetches;
        String failFor;

        @Override
        protected String getAccessTokenForApp() {
            tokenFetches++;
            return "token";
        }

        @Override
        protected void sendWorkNotice(String accessToken, String dingtalkUserId, LeaveNoticeText.Message message) {
            if (dingtalkUserId.equals(failFor)) {
                throw new RuntimeException("boom");
            }
            sent.put(dingtalkUserId, message.text());
        }
    }

    private RecordingService service;
    private DingTalkConfig config;
    private LeaveService leaveService;
    private List<SysUser> users;

    private static SysUser user(long id, String name, String dingId) {
        SysUser u = new SysUser();
        u.setId(id);
        u.setUsername(name);
        u.setDingtalkUserId(dingId);
        return u;
    }

    private static LeaveAccountDTO account(String total, String carry) {
        LeaveAccountDTO dto = new LeaveAccountDTO();
        dto.setTotalBalance(new BigDecimal(total));
        dto.setCarryOverRemaining(new BigDecimal(carry));
        dto.setCarryOverExpiry(LocalDate.of(LocalDate.now().getYear(), 12, 31));
        return dto;
    }

    private static TreeMap<LocalDate, BigDecimal> deducted(String days) {
        TreeMap<LocalDate, BigDecimal> m = new TreeMap<>();
        m.put(LocalDate.now().minusDays(3), new BigDecimal(days));
        return m;
    }

    @BeforeEach
    void setUp() {
        service = new RecordingService();
        config = new DingTalkConfig();
        config.setNotifyEnabled(true);
        leaveService = mock(LeaveService.class);
        ReflectionTestUtils.setField(service, "dingTalkConfig", config);
        ReflectionTestUtils.setField(service, "leaveService", leaveService);

        users = Arrays.asList(user(1, "a", "ding-a"), user(2, "b", "ding-b"), user(3, "c", "ding-c"));
        when(leaveService.getAccount(1L, LocalDate.now().getYear())).thenReturn(account("7.5", "0"));
        when(leaveService.getAccount(2L, LocalDate.now().getYear())).thenReturn(account("9", "3"));
        when(leaveService.getAccount(3L, LocalDate.now().getYear())).thenReturn(account("5", "0"));
    }

    @Test
    @DisplayName("非提醒期: 只有被扣减的人收到扣减通知, 没扣减的人什么也没有")
    void onlyDeductedUsersAreNotifiedOutsideReminderPeriod() {
        Map<Long, TreeMap<LocalDate, BigDecimal>> applied = new HashMap<>();
        applied.put(2L, deducted("1"));

        service.notifyUsers(users, applied, false, false);

        assertEquals(Collections.singletonList("ding-b"), new ArrayList<>(service.sent.keySet()));
        String text = service.sent.get("ding-b");
        assertTrue(text.startsWith("【年假扣减通知】"), text);
        assertFalse(text.contains("作废"), "非提醒期不带结转提醒: " + text);
        assertEquals(1, service.tokenFetches, "整批共用一个 token");
        // 没被通知的人连账户都不用算
        verify(leaveService, never()).getAccount(1L, LocalDate.now().getYear());
    }

    @Test
    @DisplayName("提醒期: 有扣减的带提醒; 没扣减但有结转的收到到期提醒; 没扣减也没结转的不发")
    void reminderPeriodCoversUsersWithoutDeduction() {
        Map<Long, TreeMap<LocalDate, BigDecimal>> applied = new HashMap<>();
        applied.put(1L, deducted("0.5")); // 有扣减, 无结转
        // 用户 2: 没扣减, 有结转 3 天; 用户 3: 没扣减, 没结转

        service.notifyUsers(users, applied, true, false);

        assertEquals(Arrays.asList("ding-a", "ding-b"), new ArrayList<>(service.sent.keySet()));
        assertTrue(service.sent.get("ding-a").startsWith("【年假扣减通知】"));
        assertFalse(service.sent.get("ding-a").contains("作废"), "无结转就不提作废");
        assertTrue(service.sent.get("ding-b").startsWith("【年假到期提醒】"));
        assertTrue(service.sent.get("ding-b").contains("上年结转 3天"));
    }

    @Test
    @DisplayName("提醒期内同时有扣减和结转: 合成一条消息, 不发两条")
    void deductionAndExpiryAreMergedIntoOneMessage() {
        Map<Long, TreeMap<LocalDate, BigDecimal>> applied = new HashMap<>();
        applied.put(2L, deducted("1"));

        service.notifyUsers(users, applied, true, false);

        String text = service.sent.get("ding-b");
        assertTrue(text.startsWith("【年假扣减通知】"), text);
        assertTrue(text.contains("上年结转 3天"), text);
        assertEquals(1, service.sent.size(), "只有 b 有东西可发");
    }

    @Test
    @DisplayName("开关关闭: 只演练, 不取 token 也不发送")
    void disabledMeansDryRun() {
        config.setNotifyEnabled(false);
        Map<Long, TreeMap<LocalDate, BigDecimal>> applied = new HashMap<>();
        applied.put(1L, deducted("1"));

        service.notifyUsers(users, applied, true, false);

        assertTrue(service.sent.isEmpty());
        assertEquals(0, service.tokenFetches);
    }

    @Test
    @DisplayName("白名单非空: 只给名单里的人发, 其他人即使有扣减也不发")
    void whitelistRestrictsRecipients() {
        config.setNotifyTestUserids(Collections.singletonList("ding-b"));
        Map<Long, TreeMap<LocalDate, BigDecimal>> applied = new HashMap<>();
        applied.put(1L, deducted("1"));
        applied.put(2L, deducted("1"));

        service.notifyUsers(users, applied, false, false);

        assertEquals(Collections.singletonList("ding-b"), new ArrayList<>(service.sent.keySet()));
    }

    @Test
    @DisplayName("某个人发送失败: 其他人照常收到")
    void oneFailureDoesNotBlockOthers() {
        service.failFor = "ding-a";
        Map<Long, TreeMap<LocalDate, BigDecimal>> applied = new HashMap<>();
        applied.put(1L, deducted("1"));
        applied.put(2L, deducted("1"));

        service.notifyUsers(users, applied, false, false);

        assertEquals(Collections.singletonList("ding-b"), new ArrayList<>(service.sent.keySet()));
    }

    @Test
    @DisplayName("某个人取账户失败: 跳过他, 其他人照常收到")
    void accountLookupFailureIsIsolated() {
        when(leaveService.getAccount(anyLong(), anyInt())).thenAnswer(inv -> {
            if ((Long) inv.getArgument(0) == 1L) {
                throw new IllegalStateException("db down");
            }
            return account("9", "3");
        });
        Map<Long, TreeMap<LocalDate, BigDecimal>> applied = new HashMap<>();
        applied.put(1L, deducted("1"));
        applied.put(2L, deducted("1"));

        service.notifyUsers(users, applied, false, false);

        assertEquals(Collections.singletonList("ding-b"), new ArrayList<>(service.sent.keySet()));
    }
}
