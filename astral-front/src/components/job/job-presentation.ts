import type { JobDefinition, JobTriggerInput } from '@/api/job';

const HANDLER_NAMES: Record<string, string> = {
  SYSTEM_RETENTION: '历史数据清理',
  CHECKIN: '网站任务 · 接口执行',
  CHECKIN_BROWSER: '网站任务 · 浏览器执行',
  CHECKIN_DAILY_SUMMARY: '网站每日结果汇总',
};

export const TRIGGER_NAMES: Record<string, string> = {
  CRON: '按日历重复',
  FIXED_RATE: '每隔一段时间',
  FIXED_DELAY: '完成后再等待',
  DAILY_WINDOW: '每天时段内随机一次',
  ONCE: '只执行一次',
  DEPENDENCY: '其他任务结束后',
};

export function handlerName(type: string, fallback?: string) {
  return HANDLER_NAMES[type] ?? fallback ?? type;
}

export function taskName(task: JobDefinition) {
  return task.jobCode === 'system:retention' && task.name === 'System retention'
    ? '历史数据清理'
    : task.name;
}

export function scheduleTime(value: string | null | undefined, timezone = 'Asia/Shanghai') {
  if (!value) return '尚未安排';
  try {
    return new Intl.DateTimeFormat('zh-CN', {
      timeZone: timezone,
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
    }).format(new Date(value.replace(/\[[^\]]+\]$/, '')));
  } catch {
    return value;
  }
}

export function scheduleSummary(trigger: JobTriggerInput) {
  if (trigger.type === 'CRON' && trigger.expression) {
    const parts = trigger.expression.trim().split(/\s+/);
    const normalized = parts.length === 5 ? ['0', ...parts] : parts;
    const [second, minute, hour, day, month, weekday] = normalized;
    if (second === '0' && /^\d+$/.test(minute) && /^\d+$/.test(hour) && month === '*') {
      const time = `${hour.padStart(2, '0')}:${minute.padStart(2, '0')}`;
      if (day === '*' && weekday === '*') return `每天 ${time}`;
      if (day === '*' && weekday === 'MON-FRI') return `周一至周五 ${time}`;
      if (day === 'L' && weekday === '*') return `每月最后一天 ${time}`;
    }
    return `自定义时间：${trigger.expression}`;
  }
  if (trigger.type === 'FIXED_RATE') return `每隔 ${trigger.intervalSeconds} 秒`;
  if (trigger.type === 'FIXED_DELAY') return `完成后等待 ${trigger.intervalSeconds} 秒`;
  if (trigger.type === 'DAILY_WINDOW')
    return `每天 ${trigger.windowStart}–${trigger.windowEnd} 内随机一次`;
  if (trigger.type === 'ONCE') return `仅一次：${trigger.fireAt}`;
  return TRIGGER_NAMES[trigger.type] ?? trigger.type;
}
