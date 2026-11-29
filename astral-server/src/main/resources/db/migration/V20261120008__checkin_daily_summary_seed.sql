-- Astral v5.1 签到每日汇总（statistics 域）：checkinDailySummary 事件 EMAIL 模板种子。
-- 事件已在宿主 NotifyEventRegistry 登记（CHECKIN_DAILY_SUMMARY，sender=checkin）；本迁移只种
-- EMAIL 渠道模板（scene=checkinDailySummary），不建规则、不写死主键。
-- 取号契约（lead 审查修正）：sys_mail_template 为序列供号表（IdType=INPUT，业务键
-- sys_mail_template_id），COALESCE(MAX(id),0)+1 仅在预留段内安全——存量 MAX(id) 过百万后该取法
-- 会落进运行时发号区间且不抬升 sequence_segment.max_value（V20261001005 撞主键同型红线）。
-- 改用与 V20261120009 同口径的段行锁高水位取号：FOR UPDATE 锁 sys_mail_template_id 段行，
-- v_id = GREATEST(current_max_value, max_value, MAX(表内已用 id)) + 1，同一 DO 块（同事务）内
-- 抬升 current_max_value 与 max_value，杜绝种子插入旧段。段行缺失时按项目惯例自愈预留
-- [1,1000000]（宿主基线迁移已建段行，此处为幂等兜底）。
-- 变量列表仅使用 NotifyEventRegistry 已注册字段（jobEvent 通用 payload 16 字段子集，
-- 模板写路径 MAIL010 同口径校验）。2026-11-20 browser review：原 siteName/siteCode/
-- executedTotal/coverageRate 等 18 个未注册 key 会被写路径拒绝，scene=checkinDailySummary
-- 经 NotifyEventRegistry.L73 确认正确保留。
DO $seed$
DECLARE
    v_cur BIGINT;
    v_max BIGINT;
    v_row BIGINT;
    v_id BIGINT;
BEGIN
    IF EXISTS (SELECT 1 FROM sys_mail_template WHERE template_code = 'checkinDailySummaryEmail') THEN
        RETURN;
    END IF;
    INSERT INTO sequence_segment (biz_key, min_value, max_value, current_max_value, step)
    SELECT 'sys_mail_template_id', 1, 1000000, 1000000, 100
     WHERE NOT EXISTS (SELECT 1 FROM sequence_segment WHERE biz_key = 'sys_mail_template_id');
    SELECT COALESCE(current_max_value, 0), COALESCE(max_value, 0) INTO v_cur, v_max
      FROM sequence_segment WHERE biz_key = 'sys_mail_template_id' FOR UPDATE;
    SELECT COALESCE(MAX(id), 0) INTO v_row FROM sys_mail_template;
    v_id := GREATEST(v_cur, v_max, v_row) + 1;
    UPDATE sequence_segment
       SET current_max_value = v_id,
           max_value = GREATEST(COALESCE(max_value, 0), v_id),
           version = COALESCE(version, 0) + 1,
           update_time = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
     WHERE biz_key = 'sys_mail_template_id';
    INSERT INTO sys_mail_template (id, template_code, template_name, subject, content, variables, scene, channel, remark)
    VALUES (v_id, 'checkinDailySummaryEmail', '签到每日汇总邮件',
    '【Astral】${siteLabel} ${businessDate} 签到日报',
    '站点「${siteLabel}」${businessDate} 签到日报：
- 结果 ${result}（发生于 ${occurredAt}）
- 成功 ${successCount}，失败 ${failedCount}，待授权 ${waitingAuthCount}，漏签 ${missedCount}，抑制 ${suppressedCount}
- 原因 ${reason}
- 认证版本 ${credentialVersion}
- 详情 ${detailUrl}',
    '["siteLabel","businessDate","result","occurredAt","successCount","failedCount","waitingAuthCount","missedCount","suppressedCount","reason","credentialVersion","detailUrl"]',
    'checkinDailySummary', 'EMAIL',
    'checkin 插件签到每日汇总（前一完整业务日，CHECKIN_DAILY_SUMMARY 触发器到期经 outbox 可靠投递）');
END
$seed$;
