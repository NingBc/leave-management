-- =============================================================================
-- V3: 年假到期提醒 —— 12 月 1 日补发任务
--
-- 背景
--   年假通知挂在每周一的钉钉同步上: 本次被扣减的人收到扣减通知, 12 月的周一再追加
--   「上年结转 12-31 作废」的提醒 (没请假但有结转的人也会收到)。
--   12 月 1 日如果不是周一, 当周同步还没到, 所以另加一个任务在 12/1 补发一次。
--   12/1 恰好是周一时, 任务自己会跳过 (由当天的同步任务发), 不会重复。
--
-- 上线步骤
--   1) 执行本脚本 (幂等, 重复执行不会插入第二行)
--   2) 配置 dingtalk.notify-enabled=true 之前, 通知只会在日志里演练, 不会真发
--   3) 先配 dingtalk.notify-test-userids=<你自己的钉钉 userid> 试发, 再放开
--
-- 时区注意
--   服务器 JVM 是 UTC, cron 按 UTC 解释: `0 0 2 1 12 ?` = 北京时间 12 月 1 日 10:00。
--   (现有的周一同步任务 `0 00 02 ? * MON` 同理, 也是北京时间周一 10:00)
--
-- 环境: MySQL 5.7
-- =============================================================================

USE leave_system;

INSERT INTO sys_job (job_name, job_group, invoke_target, cron_expression, status, remark)
SELECT '年假到期提醒(12月1日)', 'DEFAULT', 'dingTalkService.sendExpiryReminders()', '0 0 2 1 12 ?', 0,
       '每年 12 月 1 日北京时间上午10点 (服务器为 UTC, cron 写 02:00), 提醒上年结转还有剩余的人在年底前休完; 12/1 是周一时由每周同步任务代发, 本任务跳过'
FROM DUAL
WHERE NOT EXISTS (
    SELECT 1 FROM sys_job
    WHERE invoke_target = 'dingTalkService.sendExpiryReminders()' AND deleted = 0
);

-- =============================================================================
-- 回滚 (如需)
--   UPDATE sys_job SET deleted = 1 WHERE invoke_target = 'dingTalkService.sendExpiryReminders()';
-- =============================================================================
