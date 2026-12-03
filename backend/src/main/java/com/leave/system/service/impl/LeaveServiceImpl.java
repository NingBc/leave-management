package com.leave.system.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.leave.system.dto.CarryOverExpiryDTO;
import com.leave.system.dto.LeaveAccountDTO;
import com.leave.system.entity.LeaveAccount;
import com.leave.system.entity.LeaveRecord;
import com.leave.system.entity.SysUser;
import com.leave.system.exception.BusinessException;
import com.leave.system.mapper.LeaveAccountMapper;
import com.leave.system.mapper.LeaveRecordMapper;
import com.leave.system.mapper.SysJobMapper;
import com.leave.system.mapper.SysUserMapper;
import com.leave.system.service.LeaveService;
import com.leave.system.entity.SysJob;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.format.DateTimeFormatter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class LeaveServiceImpl implements LeaveService {

    private static final Logger log = LoggerFactory.getLogger(LeaveServiceImpl.class);

    /** 管理页允许手工新增的记录类型 */
    private static final Set<String> ALLOWED_MANUAL_TYPES = Set.of("ANNUAL", "ADJUSTMENT_ADD", "ADJUSTMENT_DEDUCT");

    private final LeaveAccountMapper accountMapper;
    private final LeaveRecordMapper recordMapper;
    private final SysUserMapper userMapper;
    private final SysJobMapper jobMapper;

    public LeaveServiceImpl(LeaveAccountMapper accountMapper, LeaveRecordMapper recordMapper,
            SysUserMapper userMapper, SysJobMapper jobMapper) {
        this.accountMapper = accountMapper;
        this.recordMapper = recordMapper;
        this.userMapper = userMapper;
        this.jobMapper = jobMapper;
    }

    /**
     * 计算跨年结转余额 (已扣除过期作废的部分)。
     *
     * <p>
     * 实现建立在与扣减、显示完全相同的 {@link #buildBuckets} 桶账本之上:
     * <ol>
     * <li>先把上年度账户按<b>整年</b>补算 —— 上年 12 月 31 日之后不会再有人访问该年度账户,
     * actual_quota 常常冻结在年中的某个残值上。旧实现直接读这个残值做结转, 员工会凭空少拿天数。</li>
     * <li>构建上年度桶账本, 用未过期额度优先冲抵浮动债务 (透支)。</li>
     * <li>丢弃在目标年 1 月 1 日已经过期的桶, 剩余各桶之和即为结转值 (可以为负, 表示欠账结转)。</li>
     * </ol>
     *
     * @param userId User ID
     * @param year   Target year (e.g., 2025 when initializing for 2025)
     * @return Carry-over days (non-expired balance from previous year)
     */
    private BigDecimal calculateCarryOverBalance(Long userId, Integer year) {
        int lastYear = year - 1;
        // 结转是「截至上年 12/31」的快照, 流水扫描必须就此打住。
        // 不设上界的话, 目标年度已经发生的请假会被从上年度的额度桶里减掉一次、
        // 再在目标年度的账本里减掉一次 —— 员工凭空少假。年终结算延迟补跑,
        // 或管理员手工重算账户时, 这条路径每次都会重复扣。
        LocalDate lastYearEnd = LocalDate.of(lastYear, 12, 31);

        log.info("🔍 Calculating carry-over for user {} from year {} to {}", userId, lastYear, year);

        LeaveAccount lastYearAccount = accountMapper.selectLastYearAccount(userId, year);

        if (lastYearAccount == null) {
            log.info("❌ No account found for year {}, cannot carry over", lastYear);
            return BigDecimal.ZERO;
        }

        // 1. 上年度额度补算到整年 (关键: 否则结转基数是年中冻结的残值)
        SysUser user = userMapper.selectUserById(userId);
        if (user != null) {
            recalcQuotaFields(lastYearAccount, user, lastYear);
            accountMapper.updateAccount(lastYearAccount);
        } else {
            log.warn("⚠️ User {} not found, carrying over with stored quota {}", userId, lastYearAccount.getActualQuota());
        }

        // 2. 年终兜底: 把上年度还能被额度覆盖的透支归位, 留下可追溯的冲抵流水
        normalizeFloatingDebt(lastYearAccount, lastYear, LocalDate.of(lastYear, 1, 1), lastYearEnd);

        // 3. 上年度桶账本 + 债务冲抵
        TreeMap<LocalDate, BigDecimal> buckets = buildBuckets(lastYearAccount, lastYear,
                LocalDate.of(lastYear, 1, 1), lastYearEnd);
        log.info("📊 Year {} buckets before expiry: {}", lastYear, buckets);
        settleNegativeBuckets(buckets);

        // 4. 丢弃已过期的桶。正数额度作废, 负数欠账转为浮动债务继续背 (债务不过期);
        //    浮动债务本身也随结转带入下一年。
        LocalDate jan1 = LocalDate.of(year, 1, 1);
        dropExpiredBuckets(buckets, jan1);

        BigDecimal carryOver = BigDecimal.ZERO;
        for (Map.Entry<LocalDate, BigDecimal> entry : buckets.entrySet()) {
            log.info("  ➕ Carried over bucket {}: {} days",
                    entry.getKey() == null ? "FLOATING" : entry.getKey(), entry.getValue());
            carryOver = carryOver.add(entry.getValue());
        }

        log.info("💰 Final carry-over for user {} year {}: {} days", userId, year, carryOver);
        return carryOver;
    }

    /**
     * 计算工龄与在职天数的参照日期: 目标年度的 12 月 31 日, 但不晚于今天。
     *
     * <p>
     * 旧实现一律用 {@code LocalDate.now()}, 于是重算历史年度时会套用「今天」的工龄档,
     * 例如 2026 年重跑 2024 年初始化, 会按 2026 年的工龄发 2024 年的额度。
     */
    private LocalDate quotaReferenceDate(int year) {
        LocalDate endOfYear = LocalDate.of(year, 12, 31);
        LocalDate today = LocalDate.now();
        return today.isBefore(endOfYear) ? today : endOfYear;
    }

    /**
     * 离职之后的日子不再计入: 截止日取参照日与离职日中较早的一个。
     *
     * <p>
     * 在职天数一直是这样截的, 工龄档位却曾一路判到参照日 —— 8/31 离职、11/3 才满 10 年的人,
     * 离职当天算定的是 5 天档, 年终任务重新结算时按 12/31 判成 10 天档, 额度被改大。
     */
    private LocalDate cappedAtResignation(LocalDate reference, LocalDate resignationDate) {
        return resignationDate != null && resignationDate.isBefore(reference) ? resignationDate : reference;
    }

    /**
     * 累计工作年限 (社会工龄), 算到 {@code reference} 这一天。
     */
    private int calculateSeniority(LocalDate firstWorkDate, LocalDate reference) {
        if (firstWorkDate == null) {
            return 0;
        }
        if (firstWorkDate.isAfter(reference)) {
            return 0;
        }
        return java.time.Period.between(firstWorkDate, reference).getYears();
    }

    /**
     * Calculate days employed in a specific year.
     *
     * <p>
     * 区间为 [max(入职日, 1/1), min(离职日, reference)], reference 通常是 {@link #quotaReferenceDate}
     * (12/31 与今天取早); 预告年底额度时传 12/31。
     * <ul>
     * <li>离职日纳入计算: 离职之后不再累计额度 (旧实现完全忽略 resignation_date)。</li>
     * <li>入职日为空时不再直接按整年算: 当年度同样截到今天, 否则新员工 1 月 1 日就拿满额度,
     * 与有入职日的分支自相矛盾。</li>
     * </ul>
     */
    private int calculateDaysEmployed(LocalDate entryDate, LocalDate resignationDate, int year, LocalDate reference) {
        LocalDate today = LocalDate.now();
        if (year > today.getYear()) {
            return 0;
        }

        LocalDate startOfYear = LocalDate.of(year, 1, 1);
        LocalDate endOfPeriod = cappedAtResignation(reference, resignationDate);
        if (endOfPeriod.isBefore(startOfYear)) {
            return 0;
        }

        LocalDate effectiveStartDate = (entryDate == null || entryDate.isBefore(startOfYear))
                ? startOfYear
                : entryDate;
        if (effectiveStartDate.isAfter(endOfPeriod)) {
            return 0;
        }

        return (int) ChronoUnit.DAYS.between(effectiveStartDate, endOfPeriod) + 1;
    }

    /**
     * 重算并写入账户的额度字段 (工龄 / 标准额度 / 在职天数 / 实际额度)。
     * 这是全系统唯一的额度公式, initYearlyAccount 与当年度动态刷新都走这里,
     * 避免两处公式漂移 —— 旧实现的动态刷新不重算工龄档, 员工年中满 10 年也拿不到增量。
     *
     * <p>
     * 不触碰 last_year_balance, 也不落库, 由调用方决定何时写。
     *
     * @return 是否有字段发生变化
     */
    private boolean recalcQuotaFields(LeaveAccount account, SysUser user, int year) {
        return recalcQuotaFields(account, user, year, quotaReferenceDate(year));
    }

    /**
     * @param reference 工龄和在职天数算到哪一天 (已离职的算到离职日为止)。当前额度用
     *                  {@link #quotaReferenceDate} (今天封顶), 预告年底额度用 12/31 —— 同一个公式, 只是换了截止日。
     */
    private boolean recalcQuotaFields(LeaveAccount account, SysUser user, int year, LocalDate reference) {
        int seniority = calculateSeniority(user.getFirstWorkDate(),
                cappedAtResignation(reference, user.getResignationDate()));
        BigDecimal standardQuota = getQuotaBySeniority(seniority);
        int daysEmployed = calculateDaysEmployed(user.getEntryDate(), user.getResignationDate(), year, reference);

        // 实际额度 = 标准额度 × 在职天数 / 全年天数, 向下取整到 0.5
        BigDecimal daysInYear = new BigDecimal(LocalDate.of(year, 12, 31).getDayOfYear());
        BigDecimal actualQuota = standardQuota
                .multiply(new BigDecimal(daysEmployed))
                .divide(daysInYear, 10, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("2"))
                .setScale(0, RoundingMode.FLOOR)
                .divide(new BigDecimal("2"), 1, RoundingMode.FLOOR);

        boolean changed = !Objects.equals(account.getSocialSeniority(), seniority)
                || !Objects.equals(account.getDaysEmployed(), daysEmployed)
                || account.getStandardQuota() == null
                || account.getStandardQuota().compareTo(standardQuota) != 0
                || account.getActualQuota() == null
                || account.getActualQuota().compareTo(actualQuota) != 0;

        account.setSocialSeniority(seniority);
        account.setStandardQuota(standardQuota);
        account.setDaysEmployed(daysEmployed);
        account.setActualQuota(actualQuota);
        return changed;
    }

    /**
     * 年底 (12/31, 已离职则到离职日) 能累积到的额度 —— 首页「年底满 N 天」的 N。
     *
     * <p>
     * 不能拿 {@code standardQuota} 当这个数: 它是「整年在职」的档位额度, 只对 1 月 1 日之前入职的人成立;
     * 年中入职的人按入职后的天数折算, 年底也满不了它 (7 月 1 日入职的 5 天档, 年底是 2.5 而不是 5)。
     * 这里用与年终结算 ({@link #settleYearQuota}) 相同的公式和相同的截止日, 页面预告的数就是年终会算定的数。
     * 当年以外的年度已经算定, 直接取账户上的实际额度。
     */
    private BigDecimal projectYearEndQuota(LeaveAccount account, SysUser user, int year) {
        if (year != LocalDate.now().getYear()) {
            return account.getActualQuota();
        }
        LeaveAccount atYearEnd = new LeaveAccount();
        recalcQuotaFields(atYearEnd, user, year, LocalDate.of(year, 12, 31));
        return atYearEnd.getActualQuota();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public LeaveAccount initYearlyAccount(Long userId, Integer year) {
        SysUser user = userMapper.selectUserById(userId);
        if (user == null) {
            throw new BusinessException("User not found");
        }
        // 初始化 = 重算额度 + 重算上年结转
        return upsertAccount(user, year, true);
    }

    /**
     * 只刷新额度字段, <b>不重算上年结余</b>。
     *
     * <p>
     * 供「用户档案变更」这类顺带刷新的场景使用。上年结余允许管理员在页面上手工修正,
     * 若这里一并重算, 任何一次用户资料编辑都会把修正值冲掉 —— 而页面上明写着「可手动修正」。
     * 需要重算结转请走 {@link #initYearlyAccount}。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LeaveAccount refreshAccount(SysUser user, Integer year) {
        return upsertAccount(user, year, false);
    }

    private BigDecimal getQuotaBySeniority(int seniority) {
        if (seniority < 10) {
            return new BigDecimal("5.0");
        } else if (seniority < 20) {
            return new BigDecimal("10.0");
        } else {
            return new BigDecimal("15.0");
        }
    }

    /**
     * 新建或更新年度账户。
     *
     * @param recalculateCarryOver 是否重算上年结转 (并同步 CARRY_OVER 留痕记录)。
     *                             false 时保留账户上已有的 last_year_balance,
     *                             以免覆盖管理员的手工修正。
     */
    private LeaveAccount upsertAccount(SysUser user, Integer year, boolean recalculateCarryOver) {
        Long userId = user.getId();

        LeaveAccount scratch = new LeaveAccount();
        recalcQuotaFields(scratch, user, year);

        BigDecimal carryOverBalance = null;
        if (recalculateCarryOver && accountMapper.selectLastYearAccount(userId, year) != null) {
            carryOverBalance = calculateCarryOverBalance(userId, year);
            upsertCarryOverRecord(userId, year, carryOverBalance);
        }

        LeaveAccount account = accountMapper.selectAccountByUserIdAndYearIncludeDeleted(userId, year);
        boolean isNew = account == null;
        if (isNew) {
            // 建号前确认用户真实存在。refreshAccount 接的是调用方传来的 SysUser 对象,
            // 不校验的话, 一个 id 不存在的对象会在 leave_account 里留下孤儿账户。
            if (userMapper.selectUserById(userId) == null) {
                throw new BusinessException("用户不存在, 无法创建年假账户: " + userId);
            }
            account = new LeaveAccount();
            account.setUserId(userId);
            account.setYear(year);
            account.setLastYearBalance(BigDecimal.ZERO);
        }
        if (account.getDeleted() != null && account.getDeleted() == 1) {
            account.setDeleted(0);
        }

        account.setSocialSeniority(scratch.getSocialSeniority());
        account.setStandardQuota(scratch.getStandardQuota());
        account.setActualQuota(scratch.getActualQuota());
        account.setDaysEmployed(scratch.getDaysEmployed());
        if (carryOverBalance != null) {
            account.setLastYearBalance(carryOverBalance);
        }

        if (isNew) {
            account.setDeleted(0);
            accountMapper.insertAccount(account);
        } else {
            accountMapper.updateAccount(account);
        }
        return account;
    }

    /** 写入/更新 CARRY_OVER 留痕记录 (仅供页面展示结转来源, 余额以 last_year_balance 为准) */
    private void upsertCarryOverRecord(Long userId, int year, BigDecimal carryOverBalance) {
        LocalDate startOfYear = LocalDate.of(year, 1, 1);
        LocalDate expiryDate = LocalDate.of(year, 12, 31);
        String remarks = String.format("上年结余年假结转 (过期: %s)", expiryDate);

        LeaveRecord carryRecord = recordMapper.selectCarryOverRecord(userId, startOfYear);
        if (carryRecord != null) {
            carryRecord.setDays(carryOverBalance);
            carryRecord.setRemarks(remarks);
            carryRecord.setExpiryDate(expiryDate);
            recordMapper.updateRecord(carryRecord);
            return;
        }

        carryRecord = new LeaveRecord();
        carryRecord.setUserId(userId);
        carryRecord.setStartDate(startOfYear);
        carryRecord.setEndDate(startOfYear);
        carryRecord.setDays(carryOverBalance);
        carryRecord.setType("CARRY_OVER");
        carryRecord.setRemarks(remarks);
        carryRecord.setExpiryDate(expiryDate);
        carryRecord.setCreateTime(LocalDateTime.now());
        recordMapper.insertRecord(carryRecord);
    }

    /**
     * 当年度账户按天动态刷新。
     *
     * <p>
     * 当年额度是按在职天数逐日累计的, 所以每次读取/扣减前都要重算。复用
     * {@link #recalcQuotaFields} 这个唯一公式, 工龄档也会一并重算 —— 旧实现固定沿用
     * 年初的 standard_quota, 员工年中累计工龄满 10 / 20 年拿不到应有的增量。
     */
    private void refreshCurrentYearAccount(LeaveAccount account, SysUser user) {
        int year = account.getYear();
        LocalDate today = LocalDate.now();

        // Only refresh for current year
        if (year != today.getYear()) {
            return;
        }

        if (recalcQuotaFields(account, user, year)) {
            accountMapper.updateAccount(account);
            log.info("✅ Refreshed dynamic quota for user {}: employed={} days, quota={}",
                    user.getId(), account.getDaysEmployed(), account.getActualQuota());
        }
    }

    @Override
    @Transactional
    public void applyLeave(Long userId, LocalDate startDate, LocalDate endDate) {
        // Calculate days requested based on date range (default behavior)
        long daysDiff = ChronoUnit.DAYS.between(startDate, endDate) + 1;
        applyLeave(userId, startDate, endDate, new BigDecimal(daysDiff));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void applyLeave(Long userId, LocalDate startDate, LocalDate endDate, BigDecimal daysRequested) {
        int year = startDate.getYear();

        // Ensure account exists
        LeaveAccount account = accountMapper.selectAccountByUserIdAndYear(userId, year);
        if (account == null) {
            initYearlyAccount(userId, year);
            account = accountMapper.selectAccountByUserIdAndYear(userId, year);
        }

        if (daysRequested.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("Invalid duration: " + daysRequested);
        }

        log.info("📝 Processing leave application: user={}, dates={} to {}, days={}",
                userId, startDate, endDate, daysRequested);

        deductLeaveDays(userId, daysRequested, startDate, endDate, "ANNUAL", "员工请假");

        log.info("✅ Leave application processed successfully");
    }

    /**
     * 构建某用户在指定年度的年假「桶账本」—— 全系统唯一的余额计算入口。
     *
     * <p>
     * 桶的 key 是到期日, value 是该桶净余额; key 为 {@code null} 的桶代表<b>浮动债务</b>
     * (透支, 不挂在任何到期批次上)。构成:
     * <ul>
     * <li>{@code [year+1-12-31]} += 当年额度 actual_quota (两年有效期)</li>
     * <li>{@code [year-12-31]} += 上年结转 last_year_balance (今年底作废)</li>
     * <li>目标年度 1 月 1 日之后的所有非 CARRY_OVER 流水, 按各自 expiry_date 并入对应桶</li>
     * </ul>
     *
     * <p>
     * <b>为什么不取更早年度的流水:</b> 上年及以前的 ADJUSTMENT_ADD / ANNUAL / 透支
     * 已经由 {@code calculateCarryOverBalance} 折算进 last_year_balance, 再取一遍就是重复计算。
     * 旧实现用 {@code selectAvailableBalances}(按 expiry_date 过滤) 取额度、
     * 用 {@code selectFloatingRecords}(全历史) 取债务, 两边口径不一致, 导致
     * 跨年的 ADJUSTMENT_ADD 被算两次、跨年的透支债被扣两次。
     *
     * @param account  目标年度账户 (调用方负责保证 actual_quota 已刷新)
     * @param year     目标年度
     * @param asOfDate 时点; 在此之前就已过期的桶不计入
     * @return 有序桶账本, null 桶排在最后
     */
    private TreeMap<LocalDate, BigDecimal> buildBuckets(LeaveAccount account, int year, LocalDate asOfDate) {
        return buildBuckets(account, year, asOfDate, null);
    }

    /**
     * @param ledgerThrough 流水扫描的上界(含)。传 null 表示「到此刻为止」, 用于请假扣减与页面展示;
     *                      传该年度 12/31 表示「截至年底的快照」, 用于跨年结转与年终结算 ——
     *                      结转值会存进下一年度的 last_year_balance, 若把下一年度的流水也算进来,
     *                      下一年度的账本会把同一笔假再扣一遍。
     */
    private TreeMap<LocalDate, BigDecimal> buildBuckets(LeaveAccount account, int year, LocalDate asOfDate,
            LocalDate ledgerThrough) {
        // null 排最后: 浮动债务没有到期日, 排序时永远靠后
        TreeMap<LocalDate, BigDecimal> buckets = new TreeMap<>(
                Comparator.nullsLast(Comparator.naturalOrder()));

        LocalDate quotaExpiry = LocalDate.of(year + 1, 12, 31);
        LocalDate carryOverExpiry = LocalDate.of(year, 12, 31);

        BigDecimal actualQuota = account.getActualQuota() != null ? account.getActualQuota() : BigDecimal.ZERO;
        BigDecimal lastYearBalance = account.getLastYearBalance() != null ? account.getLastYearBalance()
                : BigDecimal.ZERO;

        buckets.merge(quotaExpiry, actualQuota, BigDecimal::add);
        buckets.merge(carryOverExpiry, lastYearBalance, BigDecimal::add);

        for (LeaveRecord record : recordMapper.selectLedgerRecords(account.getUserId(),
                LocalDate.of(year, 1, 1), ledgerThrough)) {
            BigDecimal days = record.getDays() != null ? record.getDays() : BigDecimal.ZERO;
            LocalDate expiry = record.getExpiryDate();

            // 到期日晚于当年额度桶的流水属于以后年度, 不参与本年度账本
            if (expiry != null && expiry.isAfter(quotaExpiry)) {
                continue;
            }
            buckets.merge(expiry, days, BigDecimal::add);
        }

        dropExpiredBuckets(buckets, asOfDate);

        return buckets;
    }

    /**
     * 丢弃在 asOfDate 之前就已过期的桶。
     *
     * <p>
     * <b>只有正数额度会作废。</b> 桶里的负数是超额消耗形成的欠账 —— 欠账不会因为
     * 所属批次到期就一笔勾销, 必须转成浮动债务继续跟着人走, 否则员工只要拖到
     * 桶过期就能把透支洗掉。
     *
     * @return 从过期桶转出的欠账 (负数或 0)
     */
    private BigDecimal dropExpiredBuckets(TreeMap<LocalDate, BigDecimal> buckets, LocalDate asOfDate) {
        BigDecimal expiredDebt = BigDecimal.ZERO;

        Iterator<Map.Entry<LocalDate, BigDecimal>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<LocalDate, BigDecimal> entry = it.next();
            LocalDate expiry = entry.getKey();
            if (expiry == null || !expiry.isBefore(asOfDate)) {
                continue;
            }
            if (entry.getValue().compareTo(BigDecimal.ZERO) < 0) {
                expiredDebt = expiredDebt.add(entry.getValue());
            }
            it.remove();
        }

        if (expiredDebt.compareTo(BigDecimal.ZERO) < 0) {
            log.info("  ⚠️  Debt {} moved out of expired bucket(s) — debt does not expire", expiredDebt);
            buckets.merge(null, expiredDebt, BigDecimal::add);
        }
        return expiredDebt;
    }

    /** 桶账本合计, 即该年度的年假总余额 (浮动债务为负数, 自然被减掉) */
    private BigDecimal sumBuckets(Map<LocalDate, BigDecimal> buckets) {
        return buckets.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * 用可用额度冲抵欠账, 按到期日从早到晚。
     *
     * <p>
     * 欠账有两种表示形式, 必须一视同仁:
     * <ul>
     * <li>{@code null} 桶的负数 —— 请假时额度不够留下的透支流水</li>
     * <li>某个到期桶的负数 —— 该批次被超额消耗, 典型来源是上年结转本身就是负数</li>
     * </ul>
     * 只冲抵前者的话, 带着负结转的员工可以把当年额度全部用光而不产生任何透支记录 ——
     * 余额虽然还是对的, 但「已经欠账」这件事在流水上看不出来。
     *
     * <p>
     * 冲抵不改变总额, 只是把欠账挪到有额度的桶上; 还不完的部分统一沉到 null 桶,
     * 因为欠账不随批次到期而消失。
     */
    private void settleNegativeBuckets(TreeMap<LocalDate, BigDecimal> buckets) {
        BigDecimal debt = BigDecimal.ZERO;
        for (Map.Entry<LocalDate, BigDecimal> entry : buckets.entrySet()) {
            if (entry.getValue().compareTo(BigDecimal.ZERO) < 0) {
                debt = debt.add(entry.getValue().negate());
                entry.setValue(BigDecimal.ZERO);
            }
        }
        if (debt.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }

        log.info("⚠️  Settling debt of {} days from available buckets", debt);
        for (Map.Entry<LocalDate, BigDecimal> entry : buckets.entrySet()) {
            if (entry.getKey() == null) {
                continue; // null 桶只用来存放还不完的欠账
            }
            BigDecimal credit = entry.getValue();
            if (credit.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal offset = credit.min(debt);
            entry.setValue(credit.subtract(offset));
            debt = debt.subtract(offset);
            if (debt.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
        }

        // 累加而不是覆盖: null 桶里若有没配对的正数流水 (无到期日的加假), 覆盖会把它整个吞掉
        buckets.merge(null, debt.negate(), BigDecimal::add);
    }

    /**
     * Core logic to deduct leave days from available balances with priority
     */
    private void deductLeaveDays(Long userId, BigDecimal daysToDeduct, LocalDate startDate, LocalDate endDate,
            String type, String remarksPrefix) {
        if (startDate == null) {
            throw new BusinessException("休假开始日期不能为空");
        }
        if (endDate == null) {
            endDate = startDate;
        }
        if (endDate.isBefore(startDate)) {
            throw new BusinessException("结束日期不能早于开始日期");
        }
        if (daysToDeduct == null || daysToDeduct.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("扣减天数必须大于 0: " + daysToDeduct);
        }

        int year = startDate.getYear();

        // Ensure account exists or init it (needed for quota info)
        LeaveAccount account = accountMapper.selectAccountByUserIdAndYear(userId, year);
        if (account == null) {
            initYearlyAccount(userId, year);
            account = accountMapper.selectAccountByUserIdAndYear(userId, year);
        }
        if (account == null) {
            throw new BusinessException("无法为用户 " + userId + " 创建 " + year + " 年度年假账户");
        }

        // Ensure quota is fresh for current year before deduction checks
        if (year == LocalDate.now().getYear()) {
            SysUser user = userMapper.selectUserById(userId);
            if (user != null) {
                refreshCurrentYearAccount(account, user);
            }
        }

        // 先还债再放款。这里落库归位: 账户在每次请假时自愈, 历史透支不会一直挂着,
        // 也不会跨年参与结转冲抵。归位不改变总余额, 只是把消耗记到正确的到期桶上。
        normalizeFloatingDebt(account, year, startDate, null);

        TreeMap<LocalDate, BigDecimal> buckets = buildBuckets(account, year, startDate);
        // 额度不足以完全覆盖的部分仍是浮动债务, 在内存里冲抵掉, 避免超发
        settleNegativeBuckets(buckets);

        // 补录进已关账的年度: 年终清理可能已经把该年度结转桶的剩余写成了 EXPIRED 流水。
        // 但请假发生那天 (不晚于 12/31) 这批额度还有效 —— 不能让清零的桶把它挡在门外,
        // 否则补登的假会被记到当年额度, 员工白少天数, 而 1/26 的复跑也纠正不了。
        // 做法: 分配前把作废「还回去」, 分配后按实际吃掉的部分等额缩减作废流水。
        LocalDate carryExpiry = LocalDate.of(year, 12, 31);
        List<LeaveRecord> expiredRecords = recordMapper.selectExpiredRecordsByDate(userId, carryExpiry);
        BigDecimal reopened = expiredRecords.stream()
                .map(r -> r.getDays().abs())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal realCarryRemaining = buckets.getOrDefault(carryExpiry, BigDecimal.ZERO).max(BigDecimal.ZERO);
        if (reopened.signum() > 0) {
            buckets.merge(carryExpiry, reopened, BigDecimal::add);
            log.info("↩️  Reopening {} expired day(s) of bucket {} for a retroactive leave on {}",
                    reopened, carryExpiry, startDate);
        }
        BigDecimal usedFromReopened = BigDecimal.ZERO;

        log.info("💰 Available balances by expiry: {}", buckets);

        BigDecimal remainingToAllocate = daysToDeduct;

        for (Map.Entry<LocalDate, BigDecimal> entry : buckets.entrySet()) {
            LocalDate expiryDate = entry.getKey();
            BigDecimal available = entry.getValue();

            if (expiryDate == null || available.compareTo(BigDecimal.ZERO) <= 0) {
                continue; // null 桶是债务; 非正数桶没有可用额度
            }
            if (remainingToAllocate.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }

            BigDecimal deduction = remainingToAllocate.min(available);
            if (reopened.signum() > 0 && carryExpiry.equals(expiryDate)) {
                // 桶里真实剩余的部分先用, 超出的才是从「还回去的作废」里拿的
                usedFromReopened = deduction.subtract(realCarryRemaining).max(BigDecimal.ZERO);
            }

            LeaveRecord usageRecord = new LeaveRecord();
            usageRecord.setUserId(userId);
            usageRecord.setStartDate(startDate);
            usageRecord.setEndDate(endDate);
            usageRecord.setDays(deduction.negate());
            usageRecord.setType(type);
            usageRecord.setExpiryDate(expiryDate);
            usageRecord.setRemarks(buildRemarks(remarksPrefix, type, expiryDate, year));
            usageRecord.setCreateTime(LocalDateTime.now());
            recordMapper.insertRecord(usageRecord);

            log.info("  ✅ Allocated {} days from balance expiring on {}", deduction, expiryDate);

            remainingToAllocate = remainingToAllocate.subtract(deduction);
        }

        if (usedFromReopened.signum() > 0) {
            shrinkExpiredRecords(expiredRecords, usedFromReopened, startDate);
        }

        // Check if we need to borrow (Overdraft)
        if (remainingToAllocate.compareTo(BigDecimal.ZERO) > 0) {
            log.warn("⚠️  Insufficient balance: {} days needed. Creating OVERDRAFT record.", remainingToAllocate);

            LeaveRecord borrowRecord = new LeaveRecord();
            borrowRecord.setUserId(userId);
            borrowRecord.setStartDate(startDate);
            borrowRecord.setEndDate(endDate);
            borrowRecord.setDays(remainingToAllocate.negate());
            borrowRecord.setType(type);

            // DEBT MANAGEMENT MODEL:
            // expiry_date = NULL 表示「浮动债务」: 不属于任何到期批次, 不会被过期清理作废,
            // 但会在后续扣减 (settleFloatingDebt) 与跨年结转时优先冲抵。
            borrowRecord.setExpiryDate(null);

            String note = remarksPrefix != null ? remarksPrefix : ("ANNUAL".equals(type) ? "员工请假" : "额度扣除");
            borrowRecord.setRemarks(String.format("%s (额度透支)", note));
            borrowRecord.setCreateTime(LocalDateTime.now());
            recordMapper.insertRecord(borrowRecord);

            log.info("  ✅ Created OVERDRAFT record for {} days (no expiry)", remainingToAllocate);
        }
    }

    /**
     * 补录的请假吃掉了已作废的结转: 把对应天数从 EXPIRED 流水里扣回来。
     *
     * <p>
     * 缩到 0 的流水软删除而不是留一条 0 天记录 (页面上会显示「过期作废 0 天」)。
     * 备注里写明缘由, 这条流水的变化才查得到。
     */
    private void shrinkExpiredRecords(List<LeaveRecord> expiredRecords, BigDecimal days, LocalDate leaveDate) {
        BigDecimal left = days;
        for (LeaveRecord expired : expiredRecords) {
            if (left.signum() <= 0) {
                break;
            }
            BigDecimal size = expired.getDays().abs();
            BigDecimal back = size.min(left);
            BigDecimal remaining = size.subtract(back);

            LeaveRecord update = new LeaveRecord();
            update.setId(expired.getId());
            update.setDays(remaining.negate());
            update.setRemarks(String.format("%s; 补录 %s 的请假冲回 %s 天", expired.getRemarks(), leaveDate,
                    back.stripTrailingZeros().toPlainString()));
            if (remaining.signum() == 0) {
                update.setDeleted(1);
            }
            recordMapper.updateRecord(update);

            log.info("  ↩️  Expired record {} shrunk by {} day(s) (retroactive leave on {})",
                    expired.getId(), back, leaveDate);
            left = left.subtract(back);
        }
    }

    private String buildRemarks(String remarksPrefix, String type, LocalDate expiryDate, int year) {
        String source = expiryDate.getYear() == year ? "结转额度" : "当年额度";
        String note = remarksPrefix;
        if (note == null || note.isEmpty()) {
            note = "ANNUAL".equals(type) ? "员工请假" : "额度扣除";
        }
        return String.format("%s (来自%s, 过期: %s)", note, source, expiryDate);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean settleYearQuota(Long userId, Integer year) {
        LeaveAccount account = accountMapper.selectAccountByUserIdAndYear(userId, year);
        if (account == null) {
            return false;
        }
        SysUser user = userMapper.selectUserById(userId);
        if (user == null) {
            return false;
        }

        boolean changed = recalcQuotaFields(account, user, year);
        if (changed) {
            accountMapper.updateAccount(account);
        }

        // 年终算定同样是「截至年底」的口径: 归位流水记的是该年度 12/31 的事实,
        // 不能把下一年度的消耗算进来, 否则延迟补跑的结果与准点跑不一致。
        BigDecimal settled = normalizeFloatingDebt(account, year, LocalDate.of(year, 1, 1),
                LocalDate.of(year, 12, 31));
        return changed || settled.compareTo(BigDecimal.ZERO) > 0;
    }

    /**
     * 历史透支归位。
     *
     * <p>
     * 按天累计的额度模型下, 年初请假必然产生 expiry_date 为 NULL 的透支流水;
     * 等额度累计上来之后这笔「债」其实早已不成立, 却会一直挂在账上 ——
     * 页面显示为「额度透支」, 跨年时还要参与结转冲抵, 容易重复计算。
     *
     * <p>
     * 这里在额度足以覆盖时写一对冲抵流水把它转正: 从最早到期的桶按额扣除,
     * 同时冲销等额浮动债务。总余额不变, 但债务清零、消耗落到正确的到期桶上。
     * 幂等: 归位后浮动债务为 0, 再次执行不会产生新流水。
     *
     * @return 本次实际归位的天数
     */
    private BigDecimal normalizeFloatingDebt(LeaveAccount account, int year, LocalDate asOfDate,
            LocalDate ledgerThrough) {
        TreeMap<LocalDate, BigDecimal> buckets = buildBuckets(account, year, asOfDate, ledgerThrough);

        // 欠账 = 所有负数桶之和 (浮动透支 + 被超额消耗的到期桶)
        BigDecimal debt = BigDecimal.ZERO;
        List<LocalDate> debtBuckets = new ArrayList<>();
        for (Map.Entry<LocalDate, BigDecimal> entry : buckets.entrySet()) {
            if (entry.getValue().compareTo(BigDecimal.ZERO) < 0) {
                debt = debt.add(entry.getValue().negate());
                debtBuckets.add(entry.getKey());
            }
        }
        if (debt.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal remaining = debt;
        // 流水日期不能直接用今天: 年终结算上年度时今天已经跨年了, 记到今天会落进新年度的账本。
        LocalDate today = quotaReferenceDate(year);
        Long userId = account.getUserId();
        List<LeaveRecord> offsets = new ArrayList<>();

        for (Map.Entry<LocalDate, BigDecimal> entry : buckets.entrySet()) {
            LocalDate expiry = entry.getKey();
            if (expiry == null || remaining.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal credit = entry.getValue();
            if (credit.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal take = credit.min(remaining);

            LeaveRecord deduct = new LeaveRecord();
            deduct.setUserId(userId);
            deduct.setStartDate(today);
            deduct.setEndDate(today);
            deduct.setDays(take.negate());
            deduct.setType("ADJUSTMENT_DEDUCT");
            deduct.setExpiryDate(expiry);
            deduct.setRemarks(String.format("透支归位: 由额度承接 (过期: %s)", expiry));
            deduct.setCreateTime(LocalDateTime.now());
            offsets.add(deduct);

            remaining = remaining.subtract(take);
        }

        BigDecimal settled = debt.subtract(remaining);
        if (settled.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }

        offsets.forEach(recordMapper::insertRecord);

        // 把冲抵额按欠账所在的桶写回, 让每个桶都回到非负
        BigDecimal toClear = settled;
        for (LocalDate debtBucket : debtBuckets) {
            if (toClear.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            BigDecimal owed = buckets.get(debtBucket).negate();
            BigDecimal clearAmount = owed.min(toClear);

            LeaveRecord clear = new LeaveRecord();
            clear.setUserId(userId);
            clear.setStartDate(today);
            clear.setEndDate(today);
            clear.setDays(clearAmount);
            clear.setType("ADJUSTMENT_ADD");
            clear.setExpiryDate(debtBucket);
            clear.setRemarks(debtBucket == null
                    ? String.format("透支归位: 冲销历史透支 %s 天", clearAmount.stripTrailingZeros().toPlainString())
                    : String.format("透支归位: 补回超额消耗的额度 (过期: %s)", debtBucket));
            clear.setCreateTime(LocalDateTime.now());
            recordMapper.insertRecord(clear);

            toClear = toClear.subtract(clearAmount);
        }

        log.info("♻️  Normalized {} day(s) of floating debt for user {} (year {})", settled, userId, year);
        return settled;
    }

    @Override
    public LeaveAccountDTO getAccount(Long userId, Integer year) {
        return fillAccountDTO(new LeaveAccountDTO(), userId, year);
    }

    @Override
    public List<LeaveAccountDTO> getAllAccounts(Integer year) {
        List<SysUser> users = userMapper.selectActiveUsers();
        String lastSyncTime = resolveLastSyncTime();
        return users.stream()
                .map(user -> fillAccountDTO(new LeaveAccountDTO(), user.getId(), year, lastSyncTime))
                .collect(Collectors.toList());
    }

    @Override
    public Page<LeaveAccountDTO> getAllAccountsPage(Integer year, int current, int size) {
        return getAllAccountsPage(year, current, size, false);
    }

    @Override
    public Page<LeaveAccountDTO> getAllAccountsPage(Integer year, int current, int size, boolean expiringOnly) {
        if (expiringOnly) {
            return expiringAccountsPage(year, current, size);
        }
        // Filter out resigned users by default (implemented in XML)
        Page<SysUser> userPage = userMapper.selectActiveUsersPage(new Page<>(current, size));
        Page<LeaveAccountDTO> resultPage = new Page<>(current, size);
        resultPage.setTotal(userPage.getTotal());

        String lastSyncTime = resolveLastSyncTime();
        List<LeaveAccountDTO> dtoList = userPage.getRecords().stream()
                .map(user -> fillAccountDTO(new LeaveAccountDTO(), user.getId(), year, lastSyncTime))
                .collect(Collectors.toList());

        resultPage.setRecords(dtoList);
        return resultPage;
    }

    /**
     * 「只看结转将作废的人」。这个条件取决于桶账本, 写不进 SQL, 只能先全员算一遍再在内存里分页。
     * 在职员工几十人的规模下开销可以接受: 筛选时每人只查账本流水, 明细只给当前页的人查。
     */
    private Page<LeaveAccountDTO> expiringAccountsPage(int year, int current, int size) {
        List<Long> userIds = new ArrayList<>(expiringCarryOver(year).keySet());
        // 分页参数来自请求: size <= 0 会让 subList 的下标倒挂, 页码乘以很大的 size 还会溢出 int
        int pageSize = Math.max(size, 1);
        Page<LeaveAccountDTO> page = new Page<>(current, pageSize);
        page.setTotal(userIds.size());

        long offset = (long) Math.max(current - 1, 0) * pageSize;
        int from = (int) Math.min(offset, userIds.size());
        int to = (int) Math.min((long) from + pageSize, userIds.size());
        String lastSyncTime = resolveLastSyncTime();
        page.setRecords(userIds.subList(from, to).stream()
                .map(id -> fillAccountDTO(new LeaveAccountDTO(), id, year, lastSyncTime))
                .collect(Collectors.toList()));
        return page;
    }

    @Override
    public CarryOverExpiryDTO getCarryOverExpiry(Integer year) {
        LocalDate expiry = LocalDate.of(year, 12, 31);
        Map<Long, BigDecimal> expiring = expiringCarryOver(year);

        CarryOverExpiryDTO dto = new CarryOverExpiryDTO();
        dto.setExpiryDate(expiry);
        dto.setDaysLeft(ChronoUnit.DAYS.between(LocalDate.now(), expiry));
        dto.setUserCount(expiring.size());
        dto.setTotalDays(expiring.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add));
        return dto;
    }

    /**
     * 在职员工里上年结转还有剩余的人: userId -> 剩余天数, 剩余多的排前面。
     *
     * <p>
     * 与 fillAccountDTO 共用 {@link #displayBuckets}, 所以页面上逐行显示的剩余加起来就是汇总数。
     * 这里不刷新当年额度: 欠账先吃最早到期的结转桶, 结转还剩多少与当年额度无关。
     */
    private LinkedHashMap<Long, BigDecimal> expiringCarryOver(int year) {
        Map<Long, LeaveAccount> accounts = accountMapper.selectAccountsByYear(year).stream()
                .collect(Collectors.toMap(LeaveAccount::getUserId, a -> a, (a, b) -> a));
        LocalDate carryOverExpiry = LocalDate.of(year, 12, 31);

        List<Map.Entry<Long, BigDecimal>> expiring = new ArrayList<>();
        for (SysUser user : userMapper.selectActiveUsers()) {
            LeaveAccount account = accounts.get(user.getId());
            if (account == null) {
                continue;
            }
            BigDecimal carry = displayBuckets(account, year).getOrDefault(carryOverExpiry, BigDecimal.ZERO);
            if (carry.compareTo(BigDecimal.ZERO) > 0) {
                expiring.add(Map.entry(user.getId(), carry));
            }
        }
        expiring.sort(Map.Entry.<Long, BigDecimal>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey()));

        LinkedHashMap<Long, BigDecimal> result = new LinkedHashMap<>();
        expiring.forEach(e -> result.put(e.getKey(), e.getValue()));
        return result;
    }

    private static final ZoneId BEIJING_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter SYNC_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 查询钉钉同步任务的上次执行时间 (统一转为北京时间)。列表接口按用户逐行填充 DTO,
     * 这个值对所有行都一样, 必须在循环外查一次 —— 旧实现每个用户都全表扫一遍 sys_job。
     *
     * <p>
     * 生产服务器 JVM 为 UTC, {@code sys_job.last_run_time} 落库的是服务器本地时间 (UTC);
     * 按服务器默认时区还原瞬间再转 {@code Asia/Shanghai}: 在 UTC 服务器上自动 +8 小时,
     * 在国内东八区开发机上保持原值, 不会重复加 8 小时。
     */
    private String resolveLastSyncTime() {
        try {
            List<SysJob> syncJobs = jobMapper.selectAllJobs().stream()
                    .filter(j -> j.getInvokeTarget() != null && j.getInvokeTarget().contains("syncLeaveData"))
                    .filter(j -> j.getLastRunTime() != null)
                    .collect(Collectors.toList());

            // 优先取启用中 (status == 0 或未设状态) 的同步任务中最新的一次, 兜底取全部同步任务中最新的
            Optional<LocalDateTime> latestActive = syncJobs.stream()
                    .filter(j -> j.getStatus() == null || j.getStatus() == 0)
                    .map(SysJob::getLastRunTime)
                    .max(Comparator.naturalOrder());

            Optional<LocalDateTime> latest = latestActive.isPresent()
                    ? latestActive
                    : syncJobs.stream().map(SysJob::getLastRunTime).max(Comparator.naturalOrder());

            return latest
                    .map(t -> formatSyncTimeBeijing(t, ZoneId.systemDefault()))
                    .orElse("暂无同步记录");
        } catch (Exception e) {
            log.error("Failed to fetch last sync time", e);
            return "获取失败";
        }
    }

    /** 将服务器默认时区的同步时间转换为北京时间字符串 (单独抽离便于单测覆盖 UTC 与 CST 两种环境) */
    public static String formatSyncTimeBeijing(LocalDateTime serverLocalTime, ZoneId serverZone) {
        return serverLocalTime.atZone(serverZone)
                .withZoneSameInstant(BEIJING_ZONE)
                .toLocalDateTime()
                .format(SYNC_TIME_FORMATTER);
    }

    private LeaveAccountDTO fillAccountDTO(LeaveAccountDTO dto, Long userId, Integer year) {
        return fillAccountDTO(dto, userId, year, resolveLastSyncTime());
    }

    private LeaveAccountDTO fillAccountDTO(LeaveAccountDTO dto, Long userId, Integer year, String lastSyncTime) {
        SysUser user = userMapper.selectUserById(userId);
        if (user == null) {
            return dto;
        }

        dto.setUserId(userId);
        dto.setUsername(user.getUsername());
        dto.setRealName(user.getRealName());
        dto.setEmployeeNumber(user.getEmployeeNumber());
        dto.setEntryDate(user.getEntryDate());
        dto.setYear(year);

        dto.setLastSyncTime(lastSyncTime);

        // Only query existing account, DO NOT auto-initialize
        // Initialization should only happen through scheduled tasks or manual execution
        LeaveAccount account = accountMapper.selectAccountByUserIdAndYear(userId, year);

        // 当年额度按天累计, 展示前先在内存里补算到今天。
        // 这里刻意不落库: 读接口不应该写数据库(列表一页就是 10 次写, 还没有事务)。
        // 库里的 actual_quota 因此对「今年还没请过假的人」是陈旧值, 由请假扣减
        // (deductLeaveDays) 和年终结算 (settleYearQuota) 负责算定。
        // 直接查库做报表会拿到偏小的数, 要取当前额度请走接口。
        if (account != null && year == LocalDate.now().getYear()) {
            recalcQuotaFields(account, user, year);
        }

        if (account != null) {
            dto.setId(account.getId());
            dto.setSocialSeniority(account.getSocialSeniority());
            dto.setStandardQuota(account.getStandardQuota());
            dto.setActualQuota(account.getActualQuota());
            dto.setYearEndQuota(projectYearEndQuota(account, user, year));
            dto.setLastYearBalance(account.getLastYearBalance());
            dto.setDaysEmployed(account.getDaysEmployed());

            // Get records for this year directly from DB to avoid fetching all history
            List<LeaveRecord> yearRecords = recordMapper.selectRecordsByYear(userId, year);

            dto.setRecords(yearRecords);

            // Calculate 'Used' (ANNUAL/LEAVE types) - these are stored as negative numbers
            BigDecimal calculatedUsed = yearRecords.stream()
                    .filter(r -> "ANNUAL".equals(r.getType()))
                    .map(LeaveRecord::getDays)
                    .filter(days -> days.compareTo(BigDecimal.ZERO) < 0) // Only count negative records as usage
                    .map(BigDecimal::abs)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            dto.setCurrentYearUsed(calculatedUsed);

            // 余额 = 桶账本各桶之和 (含浮动债务这个负数桶)。
            // 与 deductLeaveDays 共用 buildBuckets, 保证「页面显示的余额」和
            // 「扣减时判定的可用额度」永远是同一个数 —— 旧实现两边各算各的, 会对不上。
            TreeMap<LocalDate, BigDecimal> buckets = displayBuckets(account, year);
            dto.setTotalBalance(sumBuckets(buckets));
            fillBalanceBreakdown(dto, buckets, yearRecords, year);

        } else {
            // Account does not exist - return empty DTO instead of auto-creating
            dto.setSocialSeniority(0);
            dto.setStandardQuota(BigDecimal.ZERO);
            dto.setActualQuota(BigDecimal.ZERO);
            dto.setYearEndQuota(BigDecimal.ZERO);
            dto.setLastYearBalance(BigDecimal.ZERO);
            dto.setCurrentYearUsed(BigDecimal.ZERO);
            dto.setDaysEmployed(0);
            dto.setTotalBalance(BigDecimal.ZERO);
            dto.setCarryOverRemaining(BigDecimal.ZERO);
            dto.setCarryOverExpiry(LocalDate.of(year, 12, 31));
            dto.setCarryOverExpired(BigDecimal.ZERO);
            dto.setCurrentQuotaRemaining(BigDecimal.ZERO);
            dto.setFloatingDebt(BigDecimal.ZERO);
            dto.setRecords(java.util.Collections.emptyList());
        }

        return dto;
    }

    /**
     * 页面展示口径的桶账本: 冲抵欠账之后的各批次余额。
     *
     * <p>
     * 冲抵不改变总额, 但各桶的值变成了「此刻真正能用的」, 与扣减时的判定一致: 欠账先吃最早到期的桶。
     * 不冲抵的话, 还挂着透支的人会同时显示「结转有剩余」和「欠账」, 两个数都不是他此刻能休的。
     */
    private TreeMap<LocalDate, BigDecimal> displayBuckets(LeaveAccount account, int year) {
        TreeMap<LocalDate, BigDecimal> buckets = buildBuckets(account, year, LocalDate.of(year, 1, 1));
        settleNegativeBuckets(buckets);
        return buckets;
    }

    /**
     * 把余额按来源拆开: 上年结转剩多少、哪天作废、作废了多少, 今年额度剩多少, 还欠多少。
     *
     * <p>
     * 前端不要拿流水自己加减 —— 透支归位、欠账冲抵、手工调整都会让算出来的数和余额对不上。
     */
    private void fillBalanceBreakdown(LeaveAccountDTO dto, TreeMap<LocalDate, BigDecimal> buckets,
            List<LeaveRecord> yearRecords, int year) {
        LocalDate carryOverExpiry = LocalDate.of(year, 12, 31);
        BigDecimal carry = buckets.getOrDefault(carryOverExpiry, BigDecimal.ZERO);
        // 只有负数才是透支; null 桶里没配对的正数当作今年额度的一部分 (下面用减法得出, 三项之和不变)
        BigDecimal debt = buckets.getOrDefault(null, BigDecimal.ZERO).min(BigDecimal.ZERO);
        BigDecimal expired = yearRecords.stream()
                .filter(r -> "EXPIRED".equals(r.getType()) && carryOverExpiry.equals(r.getExpiryDate()))
                .map(LeaveRecord::getDays)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .negate();

        dto.setCarryOverExpiry(carryOverExpiry);
        dto.setCarryOverRemaining(carry);
        dto.setCarryOverExpired(expired.max(BigDecimal.ZERO));
        dto.setFloatingDebt(debt);
        // 其余的桶都归「今年额度」: 当年额度桶, 以及手工加假落在别的到期日上的零星批次。
        // 用减法得出, 保证三项相加恒等于 totalBalance。
        dto.setCurrentQuotaRemaining(sumBuckets(buckets).subtract(carry).subtract(debt));
    }

    @Override
    public List<LeaveRecord> getHistory(Long userId, Integer year) {
        return recordMapper.selectHistory(userId, year);
    }

    @Override
    @Transactional
    public void updateRecord(LeaveRecord record) {
        recordMapper.updateRecord(record);
    }

    @Override
    @Transactional
    public void addRecord(LeaveRecord record) {
        // 入参校验: 这些字段缺失会一路走到 deductLeaveDays 里空指针,
        // 而前端新增记录行的日期默认是空字符串, 很容易触发。
        if (record.getUserId() == null) {
            throw new BusinessException("请选择员工");
        }
        if (record.getType() == null || record.getType().isBlank()) {
            throw new BusinessException("请选择记录类型");
        }
        if (!ALLOWED_MANUAL_TYPES.contains(record.getType())) {
            throw new BusinessException("不支持的记录类型: " + record.getType());
        }
        if (record.getStartDate() == null) {
            throw new BusinessException("请填写开始日期");
        }
        if (record.getEndDate() == null) {
            record.setEndDate(record.getStartDate());
        }
        if (record.getEndDate().isBefore(record.getStartDate())) {
            throw new BusinessException("结束日期不能早于开始日期");
        }
        if (record.getDays() == null || record.getDays().compareTo(BigDecimal.ZERO) == 0) {
            throw new BusinessException("天数不能为空且不能为 0");
        }

        if (record.getCreateTime() == null) {
            record.setCreateTime(LocalDateTime.now());
        }

        // 天数一律按绝对值处理, 符号由类型决定 (页面上填的都是正数)
        BigDecimal absDays = record.getDays().abs();

        // 扣减类记录必须走优先级扣减逻辑, 才能正确落到到期桶上
        if ("ANNUAL".equals(record.getType()) || "ADJUSTMENT_DEDUCT".equals(record.getType())) {
            // Use priority deduction for ANY deduction type to ensure expiry_date is set
            log.info("🔄 Routing manual {} record to priority deduction logic. Days: {}", record.getType(), absDays);
            deductLeaveDays(record.getUserId(), absDays, record.getStartDate(), record.getEndDate(),
                    record.getType(), record.getRemarks());
            return;
        }

        // AUTO-SET EXPIRY DATE (if not already set)
        if (record.getExpiryDate() == null && record.getStartDate() != null) {
            String type = record.getType();
            if ("ADJUSTMENT_ADD".equals(type)) { // Only for ADD, since ANNUAL is handled above
                // Current year quota expires at end of next year (2-year validity)
                int recordYear = record.getStartDate().getYear();
                record.setExpiryDate(LocalDate.of(recordYear + 1, 12, 31));
                log.debug("Auto-set expiry date for {} record: {}", type, record.getExpiryDate());
            }
        }

        // AUTO-SIGN LOGIC:
        // Deductions (Negative): ADJUSTMENT_DEDUCT, EXPIRED (ANNUAL handled above)
        // Additions (Positive): ADJUSTMENT_ADD, CARRY_OVER
        String type = record.getType();
        if ("ADJUSTMENT_DEDUCT".equals(type) || "EXPIRED".equals(type)) {
            record.setDays(absDays.negate());
        } else {
            record.setDays(absDays);
        }

        recordMapper.insertRecord(record);
        log.info("Added record: userId={}, type={}, days={}, expiryDate={}",
                record.getUserId(), record.getType(), record.getDays(), record.getExpiryDate());
    }

    @Override
    @Transactional
    public void updateAccount(LeaveAccount account) {
        accountMapper.updateAccount(account);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void settleResignation(Long userId, LocalDate resignationDate) {
        LocalDate effective = resignationDate != null ? resignationDate : LocalDate.now();
        int year = effective.getYear();

        // 1. 算定离职当年的最终额度 (calculateDaysEmployed 会把区间截到离职日)
        settleYearQuota(userId, year);

        // 2. 只清理离职年度之后的账户。当年及历史年度保留:
        //    旧实现一刀切软删该员工所有年度, 结果既没有结算依据, 年终结算也扫不到他,
        //    连"这个人当年有多少天"都查不出来。
        accountMapper.deleteAccountsAfterYear(userId, year);
        log.info("Settled resignation for user {} (resigned {}), kept accounts up to year {}",
                userId, effective, year);
    }

    @Override
    public List<Integer> getAllAvailableYears() {
        return accountMapper.selectDistinctYears();
    }

}