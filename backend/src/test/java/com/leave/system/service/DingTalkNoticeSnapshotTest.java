package com.leave.system.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leave.system.config.DingTalkConfig;
import com.leave.system.dto.CarryOverExpiryDTO;
import com.leave.system.dto.LeaveAccountDTO;
import com.leave.system.entity.LeaveAccount;
import com.leave.system.entity.LeaveRecord;
import com.leave.system.entity.SysUser;
import com.leave.system.service.DingTalkSyncNoticeChainTest.FakeDingTalk;
import com.leave.system.service.impl.LeaveServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.when;

/**
 * 用生产快照里的真实数据跑钉钉通知: 全程不连数据库, 钉钉三处网络调用也是假的, 一条都不会真发。
 *
 * <p>
 * 回答的是手造数据答不了的问题: 真实的人 (透支的、没有账户的、中途入职的、已离职的)
 * 会收到什么内容, 收到的人数和天数是否与页面上「结转将作废」汇总一致。
 *
 * <p>
 * 快照含员工姓名, 不要提交进仓库。默认跳过:
 * <pre>
 *   mvn -o test -Dtest=DingTalkNoticeSnapshotTest -Dleave.snapshot=/path/to/snap
 * </pre>
 * 目录里要有 users.jsonl / accounts.jsonl / records.jsonl (与 SnapshotRehearsalTest 相同)。
 */
class DingTalkNoticeSnapshotTest {

    private static final String SNAP = System.getProperty("leave.snapshot");
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final int YEAR = 2026;

    private InMemoryLeaveDb db;
    private LeaveServiceImpl leaveService;
    private FakeDingTalk dingTalk;
    private List<SysUser> notifiable;

    @BeforeEach
    void load() throws Exception {
        assumeTrue(SNAP != null, "需要 -Dleave.snapshot=<快照目录>");
        db = new InMemoryLeaveDb();
        notifiable = new ArrayList<>();

        for (JsonNode n : read("users.jsonl")) {
            SysUser u = new SysUser();
            u.setId(n.get("id").asLong());
            u.setUsername("u" + u.getId());
            u.setRealName(text(n, "realName"));
            u.setEmployeeNumber(text(n, "employeeNumber"));
            u.setStatus(text(n, "status"));
            u.setFirstWorkDate(date(n, "firstWorkDate"));
            u.setEntryDate(date(n, "entryDate"));
            u.setResignationDate(date(n, "resignationDate"));
            u.setDeleted(n.get("deleted").asInt());
            // 快照不含钉钉 ID: 按 selectUsersWithDingtalkId 的条件 (在职且未删除) 给每个人一个假 ID
            if (!"RESIGNED".equals(u.getStatus()) && u.getDeleted() == 0) {
                u.setDingtalkUserId("ding-" + u.getId());
                notifiable.add(u);
            }
            db.load(u);
        }
        for (JsonNode n : read("accounts.jsonl")) {
            LeaveAccount a = new LeaveAccount();
            a.setId(n.get("id").asLong());
            a.setUserId(n.get("userId").asLong());
            a.setYear(n.get("year").asInt());
            a.setSocialSeniority(n.get("socialSeniority").asInt());
            a.setStandardQuota(dec(n, "standardQuota"));
            a.setDaysEmployed(n.get("daysEmployed").asInt());
            a.setActualQuota(dec(n, "actualQuota"));
            a.setLastYearBalance(dec(n, "lastYearBalance"));
            a.setDeleted(n.get("deleted").asInt());
            db.load(a);
        }
        for (JsonNode n : read("records.jsonl")) {
            LeaveRecord r = new LeaveRecord();
            r.setId(n.get("id").asLong());
            r.setUserId(n.get("userId").asLong());
            r.setStartDate(date(n, "startDate"));
            r.setEndDate(date(n, "endDate"));
            r.setDays(dec(n, "days"));
            r.setType(text(n, "type"));
            r.setExpiryDate(date(n, "expiryDate"));
            r.setRemarks(text(n, "remarks"));
            r.setCreateTime(LocalDateTime.parse(text(n, "createTime").replace(' ', 'T')));
            r.setDeleted(n.get("deleted").asInt());
            db.load(r);
        }
        when(db.userMapper.selectUsersWithDingtalkId()).thenReturn(notifiable);

        leaveService = new LeaveServiceImpl(db.accountMapper, db.recordMapper, db.userMapper, db.jobMapper);

        DingTalkConfig config = new DingTalkConfig();
        config.setNotifyEnabled(true);
        config.setSyncLookbackDays(27);
        dingTalk = new FakeDingTalk();
        ReflectionTestUtils.setField(dingTalk, "dingTalkConfig", config);
        ReflectionTestUtils.setField(dingTalk, "userMapper", db.userMapper);
        ReflectionTestUtils.setField(dingTalk, "leaveRecordMapper", db.recordMapper);
        ReflectionTestUtils.setField(dingTalk, "leaveService", leaveService);
        ReflectionTestUtils.setField(dingTalk, "self", dingTalk);
    }

    @Test
    @DisplayName("12/1 补发: 收到的人 = 页面「结转将作废」的人, 天数一致, 文案无异常")
    void december1stReminderMatchesCarryOverPage() {
        dingTalk.today = LocalDate.of(2026, 12, 1);

        dingTalk.sendExpiryReminders();

        // 页面汇总接口算出的「结转将作废」的人和天数
        CarryOverExpiryDTO page = leaveService.getCarryOverExpiry(YEAR);
        Set<String> expected = new HashSet<>();
        BigDecimal carryTotal = BigDecimal.ZERO;
        for (SysUser u : notifiable) {
            LeaveAccountDTO dto = leaveService.getAccount(u.getId(), YEAR);
            if (dto.getCarryOverRemaining().signum() > 0) {
                expected.add(u.getDingtalkUserId());
                carryTotal = carryTotal.add(dto.getCarryOverRemaining());
            }
        }

        System.out.printf("[12/1 补发] 可通知 %d 人; 收到提醒 %d 人; 页面汇总 %d 人 共 %s 天%n",
                notifiable.size(), dingTalk.sent.size(), page.getUserCount(), page.getTotalDays());
        assertEquals(expected, dingTalk.sent.keySet(), "收到提醒的人应恰好是结转>0 的在职员工");
        assertEquals(page.getUserCount(), dingTalk.sent.size(), "人数应与页面汇总一致");
        assertEquals(0, carryTotal.compareTo(page.getTotalDays()), "天数应与页面汇总一致");

        List<String> all = new ArrayList<>();
        dingTalk.sent.values().forEach(l -> all.addAll(l));
        for (String text : all) {
            assertTrue(text.startsWith("【年假到期提醒】"), text);
            assertFalse(text.contains("null") || text.contains("NaN"), text);
            assertTrue(text.contains("12月31日 后作废"), text);
            assertTrue(text.contains("数据"), "单独补发要写数据截止: " + text);
            assertTrue(text.length() < 500, text);
        }
        System.out.println("[12/1 补发] 示例文案(无姓名):\n" + all.get(0));
    }

    @Test
    @DisplayName("12 月周一同步 + 每个人都新扣一天: 真实账本上的扣减通知, 余额与扣减后的页面一致")
    void decemberMondayWithEveryoneDeducted() {
        dingTalk.today = LocalDate.of(2026, 12, 7);
        // 给每个可通知的人让钉钉在 11-27 比本地多报 1 天 (只在内存里, 不碰任何库)。
        // 有些人 11-27 在真实数据里本来就有请假记录, 同步是按差额入账的, 所以要在已有基础上 +1。
        LocalDate day = LocalDate.of(2026, 11, 27);
        for (SysUser u : notifiable) {
            BigDecimal existing = db.recordMapper.sumAnnualLeaveUsage(u.getId(), day).abs();
            Map<String, String> days = new LinkedHashMap<>();
            days.put("2026-11-27", existing.add(BigDecimal.ONE).toPlainString());
            dingTalk.leaveByDingId.put(u.getDingtalkUserId(), days);
        }

        dingTalk.syncLeaveData();

        int overdrawn = 0;
        int withExpiryLine = 0;
        for (SysUser u : notifiable) {
            List<String> msgs = dingTalk.sent.get(u.getDingtalkUserId());
            assertEquals(1, msgs.size(), "每人恰好一条 (扣减+提醒合并)");
            String text = msgs.get(0);
            assertTrue(text.startsWith("【年假扣减通知】"), text);
            assertFalse(text.contains("null") || text.contains("NaN"), text);
            assertTrue(text.contains("11月27日 扣减 1天"), text);
            BigDecimal balance = leaveService.getAccount(u.getId(), YEAR).getTotalBalance();
            if (balance.signum() < 0) {
                overdrawn++;
                assertTrue(text.contains("已透支 " + plain(balance.negate()) + "天"), text);
            } else {
                assertTrue(text.contains("当前年假剩余 " + plain(balance) + "天"), text);
            }
            if (text.contains("作废")) {
                withExpiryLine++;
            }
        }
        System.out.printf("[12 月周一] 通知 %d 人, 其中带到期提醒 %d 人, 扣完后透支 %d 人%n",
                notifiable.size(), withExpiryLine, overdrawn);
    }

    @Test
    @DisplayName("11 月周一同步、没有任何新扣减: 一条都不发 (真实数据上的静默基线)")
    void quietWeekSendsNothing() {
        dingTalk.today = LocalDate.of(2026, 11, 30);

        dingTalk.syncLeaveData();

        assertEquals(0, dingTalk.sendAttempts);
    }

    // ------------------------------------------------------------------

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private static List<JsonNode> read(String file) throws IOException {
        List<JsonNode> rows = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(SNAP, file))) {
            if (!line.trim().isEmpty()) {
                rows.add(MAPPER.readTree(line));
            }
        }
        return rows;
    }

    private static String text(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static LocalDate date(JsonNode n, String f) {
        String t = text(n, f);
        return t == null ? null : LocalDate.parse(t.substring(0, 10));
    }

    private static BigDecimal dec(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() ? null : v.decimalValue();
    }
}
