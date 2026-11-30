package com.leave.system.service;

public interface DingTalkService {
    /**
     * Sync leave data from DingTalk for the last week.
     * 同步入账后会按人汇总, 给本次实际被扣减的人发钉钉工作通知 (定时任务与手动触发都走这里)。
     */
    void syncLeaveData();

    /**
     * 同步钉钉请假数据。
     *
     * @param notify 是否在入账后发通知。年终结转前的同步传 false (跨年了, 提醒没有意义)
     */
    void syncLeaveData(boolean notify);

    /**
     * 12 月 1 日的单独到期提醒: 给上年结转还有剩余的人发一条。
     * 12 月的周一由每周同步顺带发送, 所以当天是周一则跳过, 避免重复。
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
