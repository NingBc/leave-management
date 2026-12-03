package com.leave.system.service;

public interface DingTalkService {
    /**
     * Sync leave data from DingTalk (through yesterday 23:59:59).
     * 同步入账后会按人汇总, 给本次实际被扣减的人发钉钉工作通知 (定时任务与手动触发都走这里);
     * 12 月 1 日 (工作日) 及 12 月每周一会合并发送上年结转到期提醒。
     */
    void syncLeaveData();

    /**
     * 同步钉钉请假数据。
     *
     * @param notify 是否在入账后发通知。年终结转前的同步传 false (跨年了, 提醒没有意义)
     */
    void syncLeaveData(boolean notify);

    /**
     * 单独补发「上年结转年底作废」提醒 (兼容保留接口)。
     * 工作日 (周一~周五) 已合并至 09:30 同步任务一并发送, 工作日调用时自动跳过 (试发白名单模式除外)。
     */
    void sendExpiryReminders();

    /**
     * Get DingTalk userid by auth code (SSO).
     *
     * @param authCode The temporary auth code from frontend JSAPI
     * @return DingTalk userid
     */
    String getUseridByAuthCode(String authCode);
}
