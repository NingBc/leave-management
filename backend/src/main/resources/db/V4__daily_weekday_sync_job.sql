-- =============================================================================
-- V4: 钉钉年假同步改为工作日每日 09:30 执行, 并将 12 月 1 日到期提醒合并为同一任务
--
-- 背景
--   1) 原同步任务为每周一北京时间 10:00 (UTC 02:00), 调整为工作日 (周一至周五)
--      北京时间 09:30 (UTC 01:30), 避开钉钉整点全平台限流 (90002), 并拉取截至
--      前一日 23:59:59 的年假数据 (T+1), 减少当天请假后临时撤销导致的多扣风险。
--   2) 12 月 1 日的结转到期提醒已合并进同步任务:
--      - 12/1 为工作日 (周一~周五): 当天 09:30 同步直接合并发送 (扣减+到期提醒合为一条);
--      - 12/1 为周末 (周六/周日): 不在周末打扰员工, 顺延至 12 月首个周一 09:30 随同步发送;
--      - 12 月其余每周一 09:30 照常提醒。
--      因此独立的「年假到期提醒(12月1日)」任务不再需要, 予以停用 (保留记录便于追溯)。
--
-- 时区注意
--   服务器 JVM 为 UTC, cron 按 UTC 解释:
--   `0 30 1 ? * MON-FRI` = 北京时间周一至周五 09:30。
--
-- 环境: MySQL 5.7 (幂等, 可重复执行)
-- =============================================================================

USE leave_system;

-- 1) 更新钉钉同步任务为工作日北京时间 09:30 (UTC 01:30)
UPDATE sys_job
SET cron_expression = '0 30 1 ? * MON-FRI',
    remark = '工作日(周一至周五)北京时间09:30(服务器UTC 01:30)自动从钉钉同步截至前一日的年假数据; 12月1日及12月每周一合并发送年假到期提醒',
    update_time = NOW()
WHERE invoke_target = 'dingTalkService.syncLeaveData()'
  AND deleted = 0;

-- 2) 停用独立的 12 月 1 日到期提醒任务 (已合并至上述同步任务)
UPDATE sys_job
SET status = 1,
    remark = CASE
        WHEN COALESCE(remark, '') LIKE '%已合并至工作日09:30同步任务%' THEN remark
        ELSE CONCAT(COALESCE(remark, ''), ' [已停用: 12月1日到期提醒已合并至工作日09:30同步任务]')
    END,
    update_time = NOW()
WHERE invoke_target = 'dingTalkService.sendExpiryReminders()'
  AND status = 0
  AND deleted = 0;

-- =============================================================================
-- 回滚 (如需)
--   UPDATE sys_job
--   SET cron_expression = '0 0 2 ? * MON',
--       remark = '每周一上午10点自动从钉钉同步年假数据'
--   WHERE invoke_target = 'dingTalkService.syncLeaveData()' AND deleted = 0;
--   UPDATE sys_job
--   SET status = 0
--   WHERE invoke_target = 'dingTalkService.sendExpiryReminders()' AND deleted = 0;
-- =============================================================================
