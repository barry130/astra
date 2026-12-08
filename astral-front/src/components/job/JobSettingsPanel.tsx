/** 全局默认策略编辑（设置页签）：GET /settings 读取，PUT 完整保存（job.settings.v1）。
 * 完整回传全部组、禁止 null 继承：PUT 体 = GET 原组内容（含未知字段）合并编辑值，
 * 未编辑的组与字段原样保留；引擎参数（engine 组）同表单编辑。 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useState } from 'react';
import { jobApi, type JobEngineSettings, type JobPolicyPatch, type JobSettings } from '@/api/job';
import { fetchDictOptions } from '@/api/dict';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { SectionCard } from '@/components/section-card';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { useJobRead } from './JobReadTable';
import { useJobCommand } from './useJobCommand';

const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

interface FieldDef {
  key: string;
  label: string;
  placeholder: string;
  boolean?: boolean;
}

interface JobSettingsDraft {
  [key: string]: string;
}

const GROUPS: Array<{
  name: string;
  title: string;
  description: string;
  fields: FieldDef[];
}> = [
  {
    name: 'retry',
    title: '重试',
    description: '失败后的尝试次数与等待时间。',
    fields: [
      {
        key: 'retry.maxAttempts',
        label: '最大尝试数（含首次）',
        placeholder: '3',
      },
      {
        key: 'retry.strategy',
        label: '重试等待方式',
        placeholder: 'EXPONENTIAL',
      },
      { key: 'retry.baseSeconds', label: '退避基数秒', placeholder: '30' },
      { key: 'retry.maxSeconds', label: '退避上限秒', placeholder: '600' },
    ],
  },
  {
    name: 'timeout',
    title: '超时',
    description: '单次尝试超时与执行记录有效期。',
    fields: [
      {
        key: 'timeout.attemptSeconds',
        label: '单次尝试超时秒',
        placeholder: '300',
      },
      {
        key: 'timeout.executionTtlSeconds',
        label: '执行有效期秒',
        placeholder: '86400',
      },
    ],
  },
  {
    name: 'circuit',
    title: '熔断',
    description: '连续失败时暂停执行，冷却后尝试恢复。',
    fields: [
      {
        key: 'circuit.enabled',
        label: '连续失败保护',
        placeholder: 'true',
        boolean: true,
      },
      { key: 'circuit.failureThreshold', label: '失败阈值', placeholder: '5' },
      { key: 'circuit.cooldownSeconds', label: '冷却秒数', placeholder: '300' },
      {
        key: 'circuit.halfOpenPermits',
        label: '半开探测额度',
        placeholder: '1',
      },
      {
        key: 'circuit.recoverySuccesses',
        label: '恢复成功次数',
        placeholder: '2',
      },
    ],
  },
  {
    name: 'retention',
    title: '数据保留',
    description: '设置记录保留时间，由维护任务定期清理。',
    fields: [
      {
        key: 'retention.executionDays',
        label: '执行记录保留天数',
        placeholder: '90',
      },
      { key: 'retention.logDays', label: '日志保留天数', placeholder: '30' },
      {
        key: 'retention.artifactDays',
        label: '产物保留天数',
        placeholder: '30',
      },
      {
        key: 'retention.dailyResultDays',
        label: '每日结果保留天数',
        placeholder: '180',
      },
      {
        key: 'retention.dedupDays',
        label: '去重记录保留天数',
        placeholder: '7',
      },
      { key: 'retention.auditDays', label: '审计保留天数', placeholder: '365' },
    ],
  },
  {
    name: 'notification',
    title: '通知窗口',
    description: '通知聚合窗口秒数；0 表示关闭聚合，正数取 60-86400。',
    fields: [
      {
        key: 'notification.windowSeconds',
        label: '聚合窗口秒',
        placeholder: '1800',
      },
    ],
  },
  {
    name: 'engine',
    title: '高级运行参数',
    description: '并发数、心跳与检查频率，通常保持默认即可。',
    fields: [
      {
        key: 'engine.dispatcherEnabled',
        label: '自动调度',
        placeholder: 'false',
        boolean: true,
      },
      {
        key: 'engine.nodeHttpConcurrency',
        label: '节点 HTTP 并发',
        placeholder: '4',
      },
      {
        key: 'engine.nodeBrowserConcurrency',
        label: '节点浏览器并发',
        placeholder: '2',
      },
      { key: 'engine.leaseSeconds', label: '租约秒数', placeholder: '60' },
      { key: 'engine.heartbeatSeconds', label: '心跳秒数', placeholder: '10' },
      { key: 'engine.scanSeconds', label: '扫描间隔秒', placeholder: '1' },
      { key: 'engine.scanBatch', label: '扫描批量', placeholder: '100' },
      {
        key: 'engine.maintenanceSeconds',
        label: '维护间隔秒',
        placeholder: '5',
      },
      {
        key: 'engine.reconcileSeconds',
        label: '核验间隔秒',
        placeholder: '15',
      },
      {
        key: 'engine.reconcileMaxAttempts',
        label: '核验预算次数（1-100）',
        placeholder: '8',
      },
      {
        key: 'engine.reconcileWindowHours',
        label: '核验窗口小时（1-168）',
        placeholder: '24',
      },
      {
        key: 'engine.agingSeconds',
        label: '老化检查间隔秒',
        placeholder: '60',
      },
    ],
  },
];

function groupOf(settings: JobSettings | null, name: string): Record<string, unknown> {
  const raw = settings?.[name as keyof JobSettings];
  return raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : {};
}

function toDraft(settings: JobSettings): JobSettingsDraft {
  const draft: JobSettingsDraft = {};
  for (const group of GROUPS) {
    const values = groupOf(settings, group.name);
    for (const field of group.fields) {
      const key = field.key.slice(group.name.length + 1);
      const raw = values[key];
      draft[field.key] = raw === undefined || raw === null ? '' : String(raw);
    }
  }
  return draft;
}

export function JobSettingsPanel({ onSaved }: { onSaved?: () => void } = {}) {
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_retry_strategy']), []));
  const settings = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.settings({ signal });
      if (!result.data) throw new Error('配置响应缺失');
      return result.data;
    }, []),
  );
  const [draft, setDraft] = useState<JobSettingsDraft | null>(null);
  const currentDraft = draft ?? (settings.data ? toDraft(settings.data) : null);
  const retryStrategies = dicts.data?.job_retry_strategy ?? [];

  const save = useJobCommand<JobSettings, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const raw = settings.data;
      if (!raw) throw new Error('配置尚未加载完成');
      if (raw.version === undefined || raw.version === null)
        throw new Error('配置版本缺失，请刷新后重试');
      const d = currentDraft;
      if (!d) throw new Error('配置表单尚未初始化');
      // 完整保存：以 GET 原组为底，仅覆盖被编辑字段；未知字段与未知组原样保留。
      const merge = (name: string): Record<string, unknown> => {
        const base = groupOf(raw, name);
        const merged: Record<string, unknown> = { ...base };
        for (const field of GROUPS.find((g) => g.name === name)?.fields ?? []) {
          const key = field.key.slice(name.length + 1);
          const input = d[field.key] ?? '';
          if (field.boolean) {
            if (input === 'true' || input === 'false') merged[key] = input === 'true';
          } else if (input.trim()) {
            merged[key] = input;
          } else if (base[key] === undefined || base[key] === null) {
            merged[key] = undefined;
          } else {
            merged[key] = base[key];
          }
        }
        // 非布尔/策略字段以外的数字字段统一按数字提交。
        for (const [key, value] of Object.entries(merged)) {
          if (typeof value === 'string' && /^-?\d+$/.test(value)) merged[key] = Number(value);
        }
        return merged;
      };
      const result = await jobApi.saveSettings({
        expectedVersion: raw.version,
        retry: merge('retry') as NonNullable<JobPolicyPatch['retry']>,
        timeout: merge('timeout') as NonNullable<JobPolicyPatch['timeout']>,
        circuit: merge('circuit') as NonNullable<JobPolicyPatch['circuit']>,
        retention: merge('retention') as NonNullable<JobPolicyPatch['retention']>,
        notification: merge('notification') as NonNullable<JobPolicyPatch['notification']>,
        engine: merge('engine') as JobEngineSettings,
      });
      if (!result.data) throw new Error('保存响应缺失');
      return result.data;
    },
    onSuccess: () => {
      setDraft(null);
      settings.reload();
      onSaved?.();
    },
  });

  return (
    <div className="space-y-4">
      <AdminLoadNotice
        error={settings.error}
        hasData={Boolean(settings.data)}
        onRetry={settings.reload}
      />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {!currentDraft && settings.loading ? <AdminLoadingNotice /> : null}
      {currentDraft ? (
        <SectionCard
          title="自动调度"
          description="管理调度开关与所有任务的默认策略。"
          className="shadow-none"
          headerClassName="flex-wrap"
          actions={
            <div className="flex flex-wrap gap-2">
              <Button
                variant="ghost"
                onClick={() => setDraft(null)}
                disabled={save.pending || !draft}
              >
                撤销修改
              </Button>
              <Button onClick={() => save.submit()} disabled={save.pending}>
                {save.pending ? '保存中…' : '保存设置'}
              </Button>
            </div>
          }
        >
          <div>
            <div className="border-border flex flex-wrap items-center justify-between gap-4 border-b pb-5">
              <div className="min-w-0 flex-1">
                <p className="text-sm font-medium">按计划运行任务</p>
                <p className="text-muted-foreground mt-1 max-w-lg text-sm leading-6">
                  关闭时，手动提交的任务也会排队等待。修改后保存生效。
                </p>
              </div>
              <label className="w-28 shrink-0 text-sm">
                <span className="sr-only">自动调度</span>
                <SearchableNativeSelect
                  className={selectClass}
                  value={currentDraft['engine.dispatcherEnabled'] || ''}
                  onChange={(event) =>
                    setDraft({
                      ...currentDraft,
                      'engine.dispatcherEnabled': event.target.value,
                    })
                  }
                >
                  <option value="" disabled>
                    尚未配置
                  </option>
                  <option value="false">关闭</option>
                  <option value="true">开启</option>
                </SearchableNativeSelect>
              </label>
            </div>
            <p className="text-muted-foreground py-4 text-xs">
              默认策略 · 按需展开调整，单个任务可使用独立配置。
            </p>
            {GROUPS.map((group) => (
              <details key={group.name} className="border-border group border-t">
                <summary className="focus-visible:outline-ring cursor-pointer py-3.5 text-sm font-medium">
                  {group.title}
                  <span className="text-muted-foreground ml-3 font-normal max-sm:hidden">
                    {group.description}
                  </span>
                </summary>
                <p className="text-muted-foreground mb-3 text-xs sm:hidden">{group.description}</p>
                <div className="grid gap-4 pb-5 sm:grid-cols-2 lg:grid-cols-3">
                  {group.fields
                    .filter((field) => field.key !== 'engine.dispatcherEnabled')
                    .map((field) =>
                      field.boolean ? (
                        <label key={field.key} className="space-y-1 text-sm">
                          {field.label}
                          <SearchableNativeSelect
                            className={selectClass}
                            value={currentDraft[field.key] || ''}
                            onChange={(event) =>
                              setDraft({
                                ...currentDraft,
                                [field.key]: event.target.value,
                              })
                            }
                          >
                            <option value="" disabled>
                              尚未配置
                            </option>
                            <option value="true">开启</option>
                            <option value="false">关闭</option>
                          </SearchableNativeSelect>
                        </label>
                      ) : field.key === 'retry.strategy' ? (
                        <label key={field.key} className="space-y-1 text-sm">
                          {field.label}
                          <SearchableNativeSelect
                            className={selectClass}
                            value={currentDraft[field.key] || ''}
                            onChange={(event) =>
                              setDraft({
                                ...currentDraft,
                                [field.key]: event.target.value,
                              })
                            }
                          >
                            <option value="" disabled>
                              请选择
                            </option>
                            {retryStrategies.map((option) => (
                              <option key={option.value} value={option.value}>
                                {option.label}
                              </option>
                            ))}
                            {currentDraft[field.key] &&
                            !retryStrategies.some(
                              (option) => option.value === currentDraft[field.key],
                            ) ? (
                              <option value={currentDraft[field.key]}>
                                {currentDraft[field.key]}
                              </option>
                            ) : null}
                          </SearchableNativeSelect>
                        </label>
                      ) : (
                        <label key={field.key} className="space-y-1 text-sm">
                          {field.label}
                          <Input
                            value={currentDraft[field.key] ?? ''}
                            placeholder={field.placeholder}
                            onChange={(event) =>
                              setDraft({
                                ...currentDraft,
                                [field.key]: event.target.value,
                              })
                            }
                          />
                        </label>
                      ),
                    )}
                </div>
              </details>
            ))}
            <div
              className="border-border flex flex-wrap items-center gap-3 border-t pt-4"
              role="status"
            >
              {draft ? <span className="text-muted-foreground text-sm">有未保存的修改</span> : null}
              {save.done ? (
                <span className="text-sm text-[var(--color-success)]">已保存</span>
              ) : null}
              {save.error ? (
                <span role="alert" className="text-destructive text-sm">
                  {save.error}
                </span>
              ) : null}
            </div>
          </div>
        </SectionCard>
      ) : null}
    </div>
  );
}
