package com.leave.system.service.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.JSONObject;

import com.dingtalk.api.DefaultDingTalkClient;
import com.dingtalk.api.request.OapiAttendanceGetleavetimebynamesRequest;
import com.dingtalk.api.request.OapiGettokenRequest;
import com.dingtalk.api.request.OapiMessageCorpconversationAsyncsendV2Request;
import com.dingtalk.api.response.OapiAttendanceGetleavetimebynamesResponse;
import com.dingtalk.api.response.OapiGettokenResponse;
import com.dingtalk.api.response.OapiMessageCorpconversationAsyncsendV2Response;
import com.leave.system.dto.LeaveAccountDTO;
import com.leave.system.entity.SysUser;
import com.leave.system.mapper.LeaveRecordMapper;
import com.leave.system.mapper.SysUserMapper;
import com.leave.system.service.DingTalkService;
import com.leave.system.config.DingTalkConfig;
import com.leave.system.config.DingTalkAppConfig;
import com.leave.system.service.LeaveNoticeText;
import com.leave.system.service.LeaveService;
import com.taobao.api.ApiException;
import com.taobao.api.internal.util.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.AbstractMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

@Service("dingTalkService")
public class DingTalkServiceImpl implements DingTalkService {

    private static final Logger log = LoggerFactory.getLogger(DingTalkServiceImpl.class);

    /**
     * 同步防重入锁: 防止定时任务、手动点击「立即执行」与 1 月 1 日年终结转前置同步并发撞车,
     * 导致同一天的请假被两个线程同时查到 diff > 0 而双倍扣假。
     */
    private final ReentrantLock syncLock = new ReentrantLock();

    @Autowired
    private DingTalkConfig dingTalkConfig;

    @Autowired
    private DingTalkAppConfig dingTalkAppConfig;

    @Autowired
    private SysUserMapper userMapper;

    @Autowired
    private LeaveRecordMapper leaveRecordMapper;

    @Autowired
    private LeaveService leaveService;

    @Autowired
    @Lazy
    private DingTalkServiceImpl self;

    private static final ZoneId BEIJING_ZONE = ZoneId.of("Asia/Shanghai");

    /** 当前日期 (按北京时间, 避免 UTC 服务器在凌晨 00:00~07:59 手动触发时日期少一天)。单独成方法, 便于测试里模拟 12 月 / 周一 */
    protected LocalDate today() {
        return LocalDate.now(BEIJING_ZONE);
    }

    /** 当天已发过到期提醒的日期, 防止同一天里周一手动同步 + 定时同步重复发。仅内存, 重启即清空。 */
    private volatile LocalDate lastExpiryReminderDate;

    @Override
    public void syncLeaveData() {
        syncLeaveData(true);
    }

    @Override
    public void syncLeaveData(boolean notify) {
        // 防重入保护:
        // - 常规/手动同步 (notify=true): 若已有同步在运行, 直接跳过, 避免连点或并发造成重复扣减;
        // - 年终结转前置同步 (notify=false): 等待在途同步完成后串行执行, 确保结转不读到半成品数据。
        if (notify) {
            if (!syncLock.tryLock()) {
                log.warn("⚠️ DingTalk leave data sync is already running, skipping duplicate trigger.");
                return;
            }
        } else {
            syncLock.lock();
        }

        try {
            doSyncLeaveData(notify);
        } finally {
            syncLock.unlock();
        }
    }

    private void doSyncLeaveData(boolean notify) {
        log.info("Starting DingTalk leave data sync (notify={})...", notify);
        // 本次同步实际新扣减的 用户 -> (日期 -> 天数)。只记录真正入账成功的差额,
        // 所以同一笔不会在下一次同步 (回看 27 天) 时被重复通知。
        Map<Long, TreeMap<LocalDate, BigDecimal>> appliedByUser = new HashMap<>();
        List<SysUser> users = Collections.emptyList();
        RuntimeException syncFailure = null;
        try {
            String accessToken = getAccessToken();
            log.info("AccessToken fetched successfully.");

            // 拉取区间截至昨日 23:59:59 (T+1), 避免员工当天请假审批后临时撤销/改签导致本地多扣不退。
            // 起始日按配置回看 N 天 (默认 27 天), 兜底补批请假和偶发失败, 且不增加 API 调用次数。
            LocalDate today = today();
            int lookbackDays = dingTalkConfig.getSyncLookbackDays();
            LocalDate toDate = today.minusDays(1);
            LocalDate fromDate = today.minusDays(Math.max(lookbackDays, 1));
            if (fromDate.isAfter(toDate)) {
                fromDate = toDate;
            }
            log.info("Sync lookback period: {} days (window {} to {})", lookbackDays, fromDate, toDate);

            String fromDateStr = fromDate.atStartOfDay().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String toDateStr = toDate.atTime(23, 59, 59).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            log.info("Syncing data from {} to {}", fromDateStr, toDateStr);

            // Get users with dingtalkUserId
            users = userMapper.selectUsersWithDingtalkId();
            if (users.isEmpty()) {
                log.info("No users with DingTalk ID found.");
                return;
            }
            log.info("Found {} users to sync.", users.size());

            // Sequential sync with a small delay to respect DingTalk QPS limits (max 20/s)
            int fetchedOk = 0;
            int fetchedFail = 0;
            for (SysUser user : users) {
                log.info("Fetching data for user: {} (DingTalk ID: {})", user.getUsername(), user.getDingtalkUserId());
                TreeMap<LocalDate, BigDecimal> applied = new TreeMap<>();
                if (fetchForSingleUser(accessToken, fromDateStr, toDateStr, user, applied)) {
                    fetchedOk++;
                } else {
                    fetchedFail++;
                }
                if (!applied.isEmpty()) {
                    appliedByUser.put(user.getId(), applied);
                }

                try {
                    // 50ms interval ensures we don't exceed 20 QPS (1000ms / 50ms = 20)
                    Thread.sleep(60);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }

            if (fetchedOk == 0 && fetchedFail > 0) {
                // 全员拉取失败 (典型: 钉钉免费额度 1 万次耗尽 90020 / IP 不在白名单 / 网络中断),
                // 不能静默算成功, 否则定时任务列表标绿且误刷新「上次同步时间」。
                throw new IllegalStateException("钉钉年假数据全员拉取失败 (" + fetchedFail
                        + " 人), 请检查钉钉月度调用额度、接口权限或网络, 详见日志");
            }

            log.info("DingTalk leave data sync completed (ok={}, failed={}).", fetchedOk, fetchedFail);
        } catch (Exception e) {
            log.error("Error syncing DingTalk data", e);
            // 顶层失败 (如获取 token 失败、数据库查询异常) 不能静默吞掉,
            // 否则定时任务列表会误判为「执行成功」并错误刷新「上次同步时间」。
            syncFailure = (e instanceof RuntimeException) ? (RuntimeException) e
                    : new RuntimeException("钉钉同步失败: " + e.getMessage(), e);
        }

        // 通知放在同步 try 块之外: 无论同步中途是否出错, 已经入账的扣减都应该通知到;
        // 若同步整体失败 (如全员拉取失败), 不发送未同步的到期提醒, 避免占位导致修复重跑后漏发。
        // 通知本身出任何问题也只记日志, 不能影响同步结果。
        if (notify && !users.isEmpty() && (syncFailure == null || !appliedByUser.isEmpty())) {
            try {
                LocalDate today = today();
                boolean testMode = isTestMode();
                boolean includeExpiry = syncFailure == null
                        && LeaveNoticeText.isExpiryReminderDay(today)
                        && (testMode || !today.equals(lastExpiryReminderDate));
                NoticeRun run = notifyUsers(users, appliedByUser, includeExpiry, false);
                // 只有真发了且没有失败才记「当天已发」: 全部失败 (如 IP 不在白名单) 时不能把重跑也堵死。
                // 试发 (白名单) 模式不记, 否则试发会把当天正式的提醒占掉。
                if (includeExpiry && !testMode && dingTalkConfig.isNotifyEnabled()
                        && run.sent > 0 && run.failed == 0) {
                    lastExpiryReminderDate = today;
                }
            } catch (Exception e) {
                log.error("Error sending leave notices after sync", e);
            }
        }

        if (syncFailure != null) {
            throw syncFailure;
        }
    }

    @Override
    public void sendExpiryReminders() {
        LocalDate today = today();
        // 试发 (配了白名单) 时绕过「工作日跳过」和「当天已发」两条规则: 试发可能在任意工作日做,
        // 也可能在 12/1 定时任务跑过之后做, 都得能真发出去; 并且不占用「当天已发」标记。
        boolean testMode = isTestMode();
        DayOfWeek dow = today.getDayOfWeek();
        boolean isWorkday = dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY;
        if (!testMode && isWorkday) {
            log.info("今天是工作日 ({}), 到期提醒已合并至 09:30 同步任务一并发送, 跳过单独提醒", dow);
            return;
        }
        if (!testMode && today.equals(lastExpiryReminderDate)) {
            log.info("今天已发过到期提醒, 跳过");
            return;
        }
        List<SysUser> users = userMapper.selectUsersWithDingtalkId();
        // 单独补发的提醒不是刚同步完发的, 要在末尾写明数据截至哪天, 否则同步之后请的假会让人误解
        NoticeRun run = notifyUsers(users, Collections.emptyMap(), true, true);
        if (!testMode && dingTalkConfig.isNotifyEnabled() && run.sent > 0 && run.failed == 0) {
            lastExpiryReminderDate = today;
        }
        if (run.sent == 0 && run.failed > 0) {
            // 一条都没发出去 (权限没开 / IP 不在白名单 / token 失败): 抛出去, 让任务列表显示失败。
            // 一条都没发成, 所以修好后重跑不会重复打扰任何人。
            throw new IllegalStateException("到期提醒全部发送失败 (" + run.failed
                    + " 人), 请检查钉钉应用的工作通知权限与服务器出口 IP 白名单, 详见日志");
        }
    }

    /** 配了白名单就是试发模式: 只发给名单里的人 */
    private boolean isTestMode() {
        return !dingTalkConfig.getNotifyTestUserids().isEmpty();
    }

    /** 一次通知过程的上下文: 复用同一个 access_token, 并统计结果 */
    static class NoticeRun {
        String token;
        boolean tokenFailed;
        boolean aborted;
        int sent;
        int failed;
        int dryRun;
    }

    /**
     * 按人汇总后发通知: 有扣减的发扣减通知 (到期提醒期内末尾追加结转作废提醒);
     * 没有扣减但处于到期提醒期、且上年结转还有剩余的发到期提醒。
     */
    NoticeRun notifyUsers(List<SysUser> users, Map<Long, TreeMap<LocalDate, BigDecimal>> appliedByUser,
            boolean includeExpiry, boolean showCutoff) {
        LocalDate today = today();
        NoticeRun run = new NoticeRun();
        List<String> whitelist = dingTalkConfig.getNotifyTestUserids();

        for (SysUser user : users) {
            if (run.aborted) {
                break;
            }
            TreeMap<LocalDate, BigDecimal> deductions = appliedByUser.get(user.getId());
            boolean hasDeduction = deductions != null && !deductions.isEmpty();
            if (!hasDeduction && !includeExpiry) {
                continue;
            }
            if (!whitelist.isEmpty() && !whitelist.contains(user.getDingtalkUserId())) {
                continue;
            }
            try {
                LeaveAccountDTO account = leaveService.getAccount(user.getId(), today.getYear());
                // 拉取区间截至同步日的前一天 (T+1), 故数据截止日为最近一次同步日期减 1 天
                LocalDate syncDate = LeaveNoticeText.parseSyncDate(account.getLastSyncTime());
                LocalDate cutoffDate = syncDate != null ? syncDate.minusDays(1) : null;
                LeaveNoticeText.Message message = LeaveNoticeText.compose(today, deductions,
                        account.getTotalBalance(), account.getCarryOverRemaining(), account.getCarryOverExpiry(),
                        includeExpiry, showCutoff, cutoffDate);
                if (message != null) {
                    deliver(run, user, message);
                }
            } catch (Exception e) {
                run.failed++;
                log.error("❌ Failed to prepare leave notice for user {}", user.getUsername(), e);
            }
        }
        log.info("📣 Leave notices done: sent={}, dry-run={}, failed={} (includeExpiry={}, enabled={})",
                run.sent, run.dryRun, run.failed, includeExpiry, dingTalkConfig.isNotifyEnabled());
        return run;
    }

    private void deliver(NoticeRun run, SysUser user, LeaveNoticeText.Message message) {
        if (!dingTalkConfig.isNotifyEnabled()) {
            run.dryRun++;
            log.info("📣 [演练, 未真正发送] {}:\n{}", user.getUsername(), message.text());
            return;
        }
        if (run.tokenFailed) {
            run.failed++;
            return;
        }
        try {
            sendWithRetry(run, user, message);
            run.sent++;
            // 与同步一样控制 QPS
            pause(60);
        } catch (InterruptedException e) {
            // 线程被中断 (应用关闭等): 停止后续发送, 不要在被中断的线程上继续打钉钉
            Thread.currentThread().interrupt();
            run.aborted = true;
        } catch (Exception e) {
            run.failed++;
            if (run.token == null) {
                run.tokenFailed = true;
            }
            log.error("❌ Failed to send leave notice to user {}", user.getUsername(), e);
        }
    }

    /** 被钉钉限流 (90002) 时最多试几次 (含第一次) */
    static final int RATE_LIMIT_MAX_ATTEMPTS = 5;

    /**
     * 发一条通知; 被钉钉限流时退避重试。
     *
     * <p>
     * 钉钉对工作通知接口有全平台的每秒总量限制 (subcode 90002), 整点那几秒所有应用一起调用,
     * 很容易撞上 (2026-12-01 10:00 的 12/1 提醒就因此丢了 5 个人)。限制 1 秒后解除,
     * 所以等一会再发就能成功。退避 1s、2s、3s、4s, 总共最多等 10 秒, 仍失败才算这个人失败。
     * 其它错误 (权限、IP 白名单、userid 无效等) 重试没有意义, 直接抛出。
     */
    private void sendWithRetry(NoticeRun run, SysUser user, LeaveNoticeText.Message message) throws Exception {
        for (int attempt = 1;; attempt++) {
            try {
                if (run.token == null) {
                    run.token = getAccessTokenForApp();
                }
                sendWorkNotice(run.token, user.getDingtalkUserId(), message);
                return;
            } catch (Exception e) {
                if (!isRateLimited(e) || attempt >= RATE_LIMIT_MAX_ATTEMPTS) {
                    throw e;
                }
                long waitMs = 1000L * attempt;
                log.warn("⏳ DingTalk rate limited while notifying {}, retry {}/{} in {}ms",
                        user.getUsername(), attempt, RATE_LIMIT_MAX_ATTEMPTS - 1, waitMs);
                pause(waitMs);
            }
        }
    }

    /** 钉钉限流的报错: subcode=90002「调用该接口次数过多, 超出最大 qps」 */
    static boolean isRateLimited(Throwable e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        return msg.contains("90002") || msg.contains("次数过多") || msg.toLowerCase().contains("qps");
    }

    /** 间隔等待; 单独成方法是为了测试里不用真睡 */
    protected void pause(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    /**
     * 发钉钉「工作通知」。需要应用开通工作通知接口权限, 并把服务器出口 IP 加进应用白名单。
     * 配了 notify-link 发带「查看年假」按钮的卡片, 没配发不带按钮的 Markdown 消息。
     */
    protected void sendWorkNotice(String accessToken, String dingtalkUserId, LeaveNoticeText.Message message)
            throws ApiException {
        DefaultDingTalkClient client = new DefaultDingTalkClient(
                "https://oapi.dingtalk.com/topapi/message/corpconversation/asyncsend_v2");
        client.setConnectTimeout(10000);
        client.setReadTimeout(15000);
        OapiMessageCorpconversationAsyncsendV2Request req = new OapiMessageCorpconversationAsyncsendV2Request();
        req.setAgentId(Long.valueOf(dingTalkAppConfig.getAgentId()));
        req.setUseridList(dingtalkUserId);
        req.setMsg(buildMsg(message, dingTalkConfig.getNotifyLink(), dingTalkConfig.getNotifyLinkTitle()));
        OapiMessageCorpconversationAsyncsendV2Response rsp = client.execute(req, accessToken);
        if (rsp.getErrcode() != 0) {
            throw new RuntimeException("DingTalk work notice failed: " + rsp.getErrcode() + " " + rsp.getErrmsg());
        }
    }

    /** 有跳转地址: action_card (Markdown 正文 + 按钮); 没有: markdown 消息 */
    static OapiMessageCorpconversationAsyncsendV2Request.Msg buildMsg(LeaveNoticeText.Message message,
            String link, String buttonTitle) {
        OapiMessageCorpconversationAsyncsendV2Request.Msg msg = new OapiMessageCorpconversationAsyncsendV2Request.Msg();
        if (link != null && !link.isBlank()) {
            OapiMessageCorpconversationAsyncsendV2Request.ActionCard card = new OapiMessageCorpconversationAsyncsendV2Request.ActionCard();
            card.setTitle(message.title());
            card.setMarkdown(message.markdown());
            card.setSingleTitle(buttonTitle == null || buttonTitle.isBlank() ? "查看年假" : buttonTitle);
            card.setSingleUrl(openInDingTalk(link));
            msg.setMsgtype("action_card");
            msg.setActionCard(card);
        } else {
            OapiMessageCorpconversationAsyncsendV2Request.Markdown md = new OapiMessageCorpconversationAsyncsendV2Request.Markdown();
            md.setTitle(message.title());
            md.setText(message.markdown());
            msg.setMsgtype("markdown");
            msg.setMarkdown(md);
        }
        return msg;
    }

    /**
     * 包成钉钉客户端的链接协议, 点开后在钉钉里打开 (手机内置浏览器, 电脑端侧边栏), 而不是跳到系统浏览器,
     * 这样 H5 应用的钉钉免登仍然可用。
     */
    static String openInDingTalk(String url) {
        return "dingtalk://dingtalkclient/page/link?url="
                + java.net.URLEncoder.encode(url, java.nio.charset.StandardCharsets.UTF_8) + "&pc_slide=true";
    }

    @Override
    public String getUseridByAuthCode(String authCode) {
        log.info("Exchanging authCode for DingTalk userid using App Config...");
        try {
            // Use DingTalkAppConfig instead of DingTalkConfig for SSO
            String accessToken = getAccessTokenForApp();
            DefaultDingTalkClient client = new DefaultDingTalkClient(
                    "https://oapi.dingtalk.com/topapi/v2/user/getuserinfo");
            client.setConnectTimeout(10000); // 10s
            client.setReadTimeout(15000); // 15s
            com.dingtalk.api.request.OapiV2UserGetuserinfoRequest req = new com.dingtalk.api.request.OapiV2UserGetuserinfoRequest();
            req.setCode(authCode);
            com.dingtalk.api.response.OapiV2UserGetuserinfoResponse rsp = client.execute(req, accessToken);

            if (rsp.getErrcode() == 0) {
                String userid = rsp.getResult().getUserid();
                log.info("Successfully fetched DingTalk userid: {}", userid);
                return userid;
            } else {
                log.error("Failed to get userid from authCode: {}", rsp.getErrmsg());
                throw new RuntimeException("DingTalk SSO failed: " + rsp.getErrmsg());
            }
        } catch (Exception e) {
            log.error("Error in DingTalk SSO exchange", e);
            throw new RuntimeException("DingTalk SSO error", e);
        }
    }

    protected String getAccessToken() throws ApiException {
        DefaultDingTalkClient client = new DefaultDingTalkClient("https://oapi.dingtalk.com/gettoken");
        client.setConnectTimeout(5000);
        client.setReadTimeout(10000);
        OapiGettokenRequest req = new OapiGettokenRequest();
        req.setAppkey(dingTalkConfig.getAppKey());
        req.setAppsecret(dingTalkConfig.getAppSecret());
        req.setHttpMethod("GET");
        OapiGettokenResponse rsp = client.execute(req);
        if (rsp.getErrcode() == 0) {
            return rsp.getAccessToken();
        } else {
            throw new RuntimeException("Sync Token fetch failed: " + rsp.getErrmsg());
        }
    }

    protected String getAccessTokenForApp() throws ApiException {
        DefaultDingTalkClient client = new DefaultDingTalkClient("https://oapi.dingtalk.com/gettoken");
        client.setConnectTimeout(5000);
        client.setReadTimeout(10000);
        OapiGettokenRequest req = new OapiGettokenRequest();
        req.setAppkey(dingTalkAppConfig.getAppKey());
        req.setAppsecret(dingTalkAppConfig.getAppSecret());
        req.setHttpMethod("GET");
        OapiGettokenResponse rsp = client.execute(req);
        if (rsp.getErrcode() == 0) {
            return rsp.getAccessToken();
        } else {
            throw new RuntimeException("App Token fetch failed: " + rsp.getErrmsg());
        }
    }

    // Helper to fetch for single user to ensure data integrity; returns true if API call succeeded
    private boolean fetchForSingleUser(String accessToken, String fromDateStr, String toDateStr, SysUser user,
            Map<LocalDate, BigDecimal> applied) {
        try {
            String body = fetchLeaveBody(accessToken, fromDateStr, toDateStr, user);
            if (body == null || body.trim().isEmpty()) {
                log.warn("Empty response body for user: {}", user.getUsername());
                return false;
            }

            processResponse(body, user, applied);
            return true;
        } catch (Exception e) {
            log.error("Error fetching for user " + user.getUsername(), e);
            return false;
        }
    }

    /** 调钉钉考勤接口取某人这段时间的「年假」明细原文; 接口报错返回 null。单独成方法便于测试替换。 */
    protected String fetchLeaveBody(String accessToken, String fromDateStr, String toDateStr, SysUser user)
            throws ApiException {
        DefaultDingTalkClient client = new DefaultDingTalkClient(
                "https://oapi.dingtalk.com/topapi/attendance/getleavetimebynames");
        client.setConnectTimeout(10000);
        client.setReadTimeout(20000); // Larger timeout for complex attendance query
        OapiAttendanceGetleavetimebynamesRequest req = new OapiAttendanceGetleavetimebynamesRequest();
        req.setUserid(user.getDingtalkUserId());
        req.setLeaveNames("年假");
        req.setFromDate(StringUtils.parseDateTime(fromDateStr));
        req.setToDate(StringUtils.parseDateTime(toDateStr));
        OapiAttendanceGetleavetimebynamesResponse rsp = client.execute(req, accessToken);

        if (rsp.getErrcode() != 0) {
            log.error("Failed to fetch for user {}: {}", user.getUsername(), rsp.getErrmsg());
            return null;
        }
        return rsp.getBody();
    }

    private void processResponse(String jsonBody, SysUser user, Map<LocalDate, BigDecimal> applied) {
        if (jsonBody == null)
            return;
        JSONObject root = JSON.parseObject(jsonBody);
        JSONObject result = root.getJSONObject("result");
        if (result == null)
            return;
        JSONArray columns = result.getJSONArray("columns");
        if (columns == null)
            return;

        log.info("Processing {} columns for user {}", columns.size(), user.getUsername());

        for (int i = 0; i < columns.size(); i++) {
            JSONObject columnItem = columns.getJSONObject(i);
            JSONObject columnVo = columnItem.getJSONObject("columnvo");

            if (columnVo != null && "年假".equals(columnVo.getString("name"))) {
                JSONArray columnVals = columnItem.getJSONArray("columnvals");
                if (columnVals != null) {
                    log.info("Found {} daily entries for Annual Leave", columnVals.size());
                    for (int j = 0; j < columnVals.size(); j++) {
                        JSONObject dailyData = columnVals.getJSONObject(j);
                        String dateStr = dailyData.getString("date");
                        String valueStr = dailyData.getString("value");

                        log.info("Processing entry: date={}, value={}", dateStr, valueStr);

                        try {
                            double value = Double.parseDouble(valueStr);
                            if (value > 0) {
                                Map.Entry<LocalDate, BigDecimal> done = self.saveLeaveRecord(user, dateStr, value);
                                if (done != null) {
                                    applied.merge(done.getKey(), done.getValue(), BigDecimal::add);
                                }
                            } else {
                                log.info("Skipping zero value entry");
                            }
                        } catch (Exception e) {
                            log.error("Error parsing value for date " + dateStr, e);
                        }
                    }
                }
            }
        }
    }

    @Transactional(rollbackFor = Exception.class)
    protected Map.Entry<LocalDate, BigDecimal> saveLeaveRecord(SysUser user, String dateStr, double days) {
        LocalDate date;
        try {
            // Try parsing as DateTime first (e.g., "2025-12-02 00:00:00")
            date = LocalDateTime.parse(dateStr, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).toLocalDate();
        } catch (Exception e) {
            // Fallback to standard Date parsing (e.g., "2025-12-02")
            date = LocalDate.parse(dateStr);
        }

        BigDecimal reportDays = BigDecimal.valueOf(days);

        // Delta Sync Logic: Compare total daily duration to handle fragmented or
        // duplicate-looking records
        // 1. Get sum of existing annual leave records for this user on this day (stored
        // as negative)
        BigDecimal localSum = leaveRecordMapper.sumAnnualLeaveUsage(user.getId(), date);
        BigDecimal localSumAbs = localSum.abs();

        // 2. Calculate the difference (Delta)
        // e.g., DingTalk Report = 1.0, Local = 0.5 -> diff = 0.5 (need to apply more)
        // e.g., DingTalk Report = 1.0, Local = 1.0 -> diff = 0 (perfect match, skip)
        BigDecimal diff = reportDays.subtract(localSumAbs);

        if (diff.compareTo(BigDecimal.ZERO) > 0) {
            log.info("📊 Delta detected for user {} on {}: Report={}, Local={}, Applying diff={}",
                    user.getUsername(), date, reportDays, localSumAbs, diff);
            try {
                // Apply the difference via priority deduction logic (automatically sets
                // expiry_date)
                leaveService.applyLeave(user.getId(), date, date, diff);
                log.info("✅ Applied delta for user {}: {} - {} days",
                        user.getUsername(), date, diff);
                // 只有真正入账成功才返回, 通知据此汇总
                return new AbstractMap.SimpleEntry<>(date, diff);
            } catch (Exception e) {
                log.error("❌ Failed to apply delta for user {}: {}", user.getUsername(), e.getMessage(), e);
            }
        } else if (diff.compareTo(BigDecimal.ZERO) < 0) {
            log.warn(
                    "⚠️ Local leave duration ({}) exceeds DingTalk report ({}) for user {} on {}. Manual check recommended.",
                    localSumAbs, reportDays, user.getUsername(), date);
        } else {
            log.info("⏭️ Data consistent for user {} on {}: {} days", user.getUsername(), date, reportDays);
        }
        return null;
    }
}
