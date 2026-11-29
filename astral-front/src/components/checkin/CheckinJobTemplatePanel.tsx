/** 站点默认任务模板（§3.2/13.3）：模板编辑保存 -> 账号分页多选 -> 只读预览差异 -> 冻结应用。
 * 触发器按 job_trigger_type 字典六类型编辑，payload 按 type 白名单（无关字段不携带）；状态按
 * job_trigger_status 字典编辑且新触发器默认 PAUSED（与后端默认一致）；并发策略按
 * job_concurrency_policy 字典，未知值原样保留。policy：null=不设置（应用时保留账号当前覆盖），
 * JSON 对象=自定义覆盖，{}=应用时清空账号覆盖。
 * apply 使用 useJobCommand 的 freezeIntent：重试固定同一 requestId 与冻结的版本集合；冻结集合取预览
 * before.triggers 全量 id/version（含 ARCHIVED 行；快照残缺/重复行一律报错拒绝提交，须重新预览）；
 * 冲突整批回滚时保留预览快照，不自动重试。全部请求转发 AbortSignal。 */
'use client';

import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  applyJobTemplateTargets,
  checkinApi,
  jobTemplateTriggerInput,
  jobTemplateTriggerRowFromView,
  parseJobTemplatePolicyText,
  requireCheckinPage,
  strictOptionalInt,
  validateJobTemplateTriggerRow,
  JOB_TEMPLATE_CONCURRENCY_POLICIES,
  JOB_TEMPLATE_TRIGGER_STATUSES,
  JOB_TEMPLATE_TRIGGER_TYPES,
  type ApplyPreview,
  type ApplyResult,
  type CheckinAccount,
  type JobTemplateTriggerRow,
  type JobTemplateView,
} from '@/api/checkin';
import { fetchDictOptions, type DictOption } from '@/api/dict';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { SectionCard } from '@/components/section-card';
import { useJobRead } from '@/components/job/JobReadTable';
import { useJobCommand } from '@/components/job/useJobCommand';
import { TRIGGER_NAMES } from '@/components/job/job-presentation';

const selectClass =
  'border-input bg-background h-9 max-w-full rounded-md border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';
const textareaClass =
  'border-input bg-background min-h-32 w-full rounded-md border p-3 font-mono text-xs focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

/** 应用单批上限与账号分页大小。 */
const PAGE_SIZE = 100;

const ACTION_VARIANT: Record<string, 'default' | 'secondary' | 'destructive' | 'outline'> = {
  CREATE: 'default',
  KEEP: 'secondary',
  REPLACE: 'outline',
  REMOVE: 'destructive',
};

/** before/after 只渲染模板管辖的字段，未知字段不猜测。 */
const DIFF_FIELDS = ['priority', 'maxParallel', 'concurrencyPolicy'] as const;

function diffText(record: Record<string, unknown>, field: string): string {
  const value = record[field];
  return value === null || value === undefined ? '（不设置）' : String(value);
}

function TriggerInput(props: {
  label: string;
  value: string;
  placeholder?: string;
  inputMode?: 'numeric';
  onChange: (value: string) => void;
}) {
  return (
    <label className="block space-y-1 text-sm">
      {props.label}
      <Input
        value={props.value}
        inputMode={props.inputMode}
        placeholder={props.placeholder}
        onChange={(e) => props.onChange(e.target.value)}
      />
    </label>
  );
}

export function JobTemplatePanel({ siteId }: { siteId: string | number }) {
  const templateRead = useCallback(
    (signal: AbortSignal) =>
      checkinApi.jobTemplate(siteId, { signal }).then((result) => {
        if (!result.data) throw new Error('模板读取响应缺失');
        return result.data;
      }),
    [siteId],
  );
  const template = useJobRead<JobTemplateView>(templateRead);
  const view = template.data;

  /** 类型/状态/并发策略文案一律走字典（AGENTS §3）；字典不可用回退内置值，不新增文案映射。 */
  const dicts = useJobRead(
    useCallback(
      () => fetchDictOptions(['job_trigger_type', 'job_trigger_status', 'job_concurrency_policy']),
      [],
    ),
  );
  const dictPairs = (
    code: string,
    fallback: readonly string[],
  ): Array<{ value: string; label: string }> => {
    const fromDict = (dicts.data?.[code] ?? []).map((option: DictOption) => ({
      value: option.value,
      label: option.label,
    }));
    return fromDict.length > 0 ? fromDict : fallback.map((value) => ({ value, label: value }));
  };
  const typeOptions: Array<{ value: string; label: string }> = dictPairs(
    'job_trigger_type',
    JOB_TEMPLATE_TRIGGER_TYPES,
  );
  const optionsFor = (rowType: string): Array<{ value: string; label: string }> =>
    typeOptions.some((option) => option.value === rowType)
      ? typeOptions
      : [{ value: rowType, label: rowType + '（字典外类型，原样保存）' }, ...typeOptions];
  // 后端模板触发器只接受 ACTIVE/PAUSED：字典选项过滤到合法集；行上未知当前值原样保留可选。
  const statusOptions = dictPairs('job_trigger_status', JOB_TEMPLATE_TRIGGER_STATUSES).filter(
    (option) => (JOB_TEMPLATE_TRIGGER_STATUSES as readonly string[]).includes(option.value),
  );
  const concurrencyOptions = dictPairs('job_concurrency_policy', JOB_TEMPLATE_CONCURRENCY_POLICIES);
  const withCurrent = (
    options: Array<{ value: string; label: string }>,
    current: string,
  ): Array<{ value: string; label: string }> =>
    current && !options.some((option) => option.value === current)
      ? [{ value: current, label: current + '（当前值，原样保存）' }, ...options]
      : options;

  const [accountsPage, setAccountsPage] = useState(1);
  const accountsRead = useCallback(
    (signal: AbortSignal) =>
      checkinApi
        .accounts({ pageNum: accountsPage, pageSize: PAGE_SIZE, siteId }, { signal })
        .then((result) => requireCheckinPage<CheckinAccount>(result.data)),
    [siteId, accountsPage],
  );
  const accounts = useJobRead(accountsRead);

  const [priority, setPriority] = useState('');
  const [maxParallel, setMaxParallel] = useState('');
  const [concurrencyPolicy, setConcurrencyPolicy] = useState('');
  const [policyMode, setPolicyMode] = useState<'inherit' | 'custom'>('inherit');
  const [policyText, setPolicyText] = useState('');
  const [triggers, setTriggers] = useState<JobTemplateTriggerRow[]>([]);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [preview, setPreview] = useState<ApplyPreview | null>(null);
  const [applyReason, setApplyReason] = useState('');
  const [applied, setApplied] = useState<ApplyResult | null>(null);

  useEffect(() => {
    if (!view) return;
    setPriority(view.priority === null ? '' : String(view.priority));
    setMaxParallel(view.maxParallel === null ? '' : String(view.maxParallel));
    setConcurrencyPolicy(view.concurrencyPolicy ?? '');
    setPolicyMode(view.policy ? 'custom' : 'inherit');
    setPolicyText(view.policy ? JSON.stringify(view.policy, null, 2) : '');
    setTriggers(view.triggers.map(jobTemplateTriggerRowFromView));
    setPreview(null);
    setApplied(null);
  }, [view]);

  const updateTrigger = (index: number, patch: Partial<JobTemplateTriggerRow>) =>
    setTriggers((prev) => prev.map((item, i) => (i === index ? { ...item, ...patch } : item)));

  const save = useJobCommand<JobTemplateView, []>({
    action: 'update',
    run: async (_requestId, signal) => {
      if (!view) throw new Error('模板尚未加载');
      const names = triggers.map((row) => row.name.trim());
      if (names.some((name) => !name)) throw new Error('触发器名称必填');
      if (new Set(names).size !== names.length) throw new Error('触发器名称不能重复');
      for (const row of triggers) {
        const message = validateJobTemplateTriggerRow(row);
        if (message) throw new Error(message);
      }
      const policy = policyMode === 'custom' ? parseJobTemplatePolicyText(policyText) : null;
      const result = await checkinApi.saveJobTemplate(
        siteId,
        {
          expectedSiteVersion: view.siteVersion,
          priority: strictOptionalInt(priority, 0, 9, '优先级'),
          maxParallel: strictOptionalInt(maxParallel, 1, 1024, '最大并行'),
          concurrencyPolicy: concurrencyPolicy || null,
          policy,
          triggers: triggers.map(jobTemplateTriggerInput),
        },
        { signal },
      );
      if (!result.data) throw new Error('模板保存响应缺失');
      return result.data;
    },
    onSuccess: () => {
      setPreview(null);
      template.reload();
    },
  });

  const previewCommand = useJobCommand<ApplyPreview, [string[]]>({
    action: 'other',
    run: async (_requestId, signal, accountIds) => {
      if (accountIds.length === 0) throw new Error('请先选择至少一个账号');
      if (accountIds.length > PAGE_SIZE) throw new Error('单批最多 100 个账号');
      const result = await checkinApi.applyJobTemplatePreview(siteId, { accountIds }, { signal });
      if (!result.data) throw new Error('预览响应缺失');
      return result.data;
    },
    onSuccess: (data) => {
      setPreview(data);
      setApplied(null);
    },
  });

  const apply = useJobCommand<ApplyResult, [ApplyPreview, string]>({
    action: 'update',
    freezeIntent: true,
    run: async (requestId, signal, frozenPreview, reason) => {
      if (!reason.trim()) throw new Error('应用依据必填（审计与幂等重放共用，≤1000 字符）');
      const result = await checkinApi.applyJobTemplate(
        siteId,
        {
          expectedSiteVersion: frozenPreview.siteVersion,
          targets: applyJobTemplateTargets(frozenPreview),
          reason: reason.trim(),
          requestId,
        },
        { signal },
      );
      if (!result.data) throw new Error('应用响应缺失');
      return result.data;
    },
    onSuccess: (data) => {
      setApplied(data);
      setPreview(null);
      setApplyReason('');
      setSelected(new Set());
      template.reload();
      accounts.reload();
    },
  });

  const accountLabel = useMemo(() => {
    const map = new Map<string, string>();
    for (const account of accounts.data?.records ?? []) map.set(account.id, account.label);
    return (accountId: string) => map.get(accountId) ?? accountId;
  }, [accounts.data]);

  const totalPages = Math.max(1, Math.ceil((accounts.data?.total ?? 0) / PAGE_SIZE));

  const toggle = (accountId: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(accountId)) next.delete(accountId);
      else next.add(accountId);
      return next;
    });
  };

  const frozenCount = (target: ApplyPreview['targets'][number]) =>
    Array.isArray(target.before.triggers) ? target.before.triggers.length : 0;

  const policyValueText = (value: unknown): string =>
    value === null || value === undefined ? '（不设置）' : JSON.stringify(value);
  const policyDiff = (target: ApplyPreview['targets'][number]): string =>
    `策略覆盖：${policyValueText(target.before.policy)} → ${policyValueText(target.after.policy)}`;

  return (
    <div className="space-y-4">
      <SectionCard
        title="安排执行时间"
        description="先添加并保存执行计划，再在下方选择账号应用。保存计划不会立即运行任务。"
      >
        {template.error ? (
          <p className="text-destructive text-sm">
            {template.error}
            <Button variant="outline" size="sm" className="ml-2" onClick={template.reload}>
              重试
            </Button>
          </p>
        ) : !view ? (
          <p className="text-muted-foreground text-sm">模板读取中…</p>
        ) : (
          <div className="space-y-3">
            <details className="border-border rounded-lg border p-3">
              <summary className="cursor-pointer text-sm font-medium">
                高级选项：并发与执行策略
              </summary>
              <div className="mt-3 space-y-3">
                <div className="grid gap-3 sm:grid-cols-3">
                  <label className="block space-y-1 text-sm">
                    优先级（空 = 不设置）
                    <Input
                      inputMode="numeric"
                      value={priority}
                      onChange={(e) => setPriority(e.target.value)}
                      placeholder="如 5"
                    />
                  </label>
                  <label className="block space-y-1 text-sm">
                    最大并行（空 = 不设置）
                    <Input
                      inputMode="numeric"
                      value={maxParallel}
                      onChange={(e) => setMaxParallel(e.target.value)}
                      placeholder="如 4"
                    />
                  </label>
                  <label className="block space-y-1 text-sm">
                    并发策略（空 = 不设置）
                    <select
                      className={selectClass}
                      value={concurrencyPolicy}
                      onChange={(e) => setConcurrencyPolicy(e.target.value)}
                    >
                      <option value="">（不设置）</option>
                      {withCurrent(concurrencyOptions, concurrencyPolicy).map((option) => (
                        <option key={option.value} value={option.value}>
                          {option.label}
                        </option>
                      ))}
                    </select>
                  </label>
                </div>
                <div className="space-y-2">
                  <label className="block space-y-1 text-sm">
                    策略覆盖
                    <select
                      className={selectClass}
                      value={policyMode}
                      onChange={(e) => setPolicyMode(e.target.value as 'inherit' | 'custom')}
                    >
                      <option value="inherit">不设置（应用时保留账号当前覆盖）</option>
                      <option value="custom">自定义（JSON 对象）</option>
                    </select>
                  </label>
                  {policyMode === 'custom' ? (
                    <textarea
                      className={textareaClass}
                      rows={8}
                      value={policyText}
                      onChange={(e) => setPolicyText(e.target.value)}
                      placeholder='{"retry":{"maxAttempts":3}}'
                    />
                  ) : null}
                  <p className="text-muted-foreground text-xs">
                    不设置 = 应用时保留账号当前覆盖；自定义 JSON = 应用时下发该覆盖；空对象 {'{}'} =
                    应用时清空账号覆盖（恢复继承全局默认）。
                  </p>
                </div>
              </div>
            </details>
            <div className="space-y-2">
              {triggers.map((row, index) => (
                <div key={index} className="border-border space-y-2 rounded-lg border p-3">
                  <div className="flex flex-wrap items-center gap-2">
                    <Input
                      className="max-w-48"
                      value={row.name}
                      onChange={(e) => updateTrigger(index, { name: e.target.value })}
                      aria-label="计划名称"
                      placeholder="计划名称"
                    />
                    <select
                      aria-label="重复方式"
                      className={selectClass}
                      value={row.type}
                      onChange={(e) => updateTrigger(index, { type: e.target.value })}
                    >
                      {optionsFor(row.type).map((option) => (
                        <option key={option.value} value={option.value}>
                          {TRIGGER_NAMES[option.value] ?? option.label}
                        </option>
                      ))}
                    </select>
                    {(JOB_TEMPLATE_TRIGGER_TYPES as readonly string[]).includes(row.type) ? (
                      <select
                        className={selectClass}
                        value={row.status || 'PAUSED'}
                        onChange={(e) => updateTrigger(index, { status: e.target.value })}
                      >
                        {withCurrent(statusOptions, row.status || 'PAUSED').map((option) => (
                          <option key={option.value} value={option.value}>
                            {option.label}
                          </option>
                        ))}
                      </select>
                    ) : null}
                    <Button
                      variant="outline"
                      size="sm"
                      onClick={() => setTriggers((prev) => prev.filter((_, i) => i !== index))}
                    >
                      移除
                    </Button>
                  </div>
                  {row.type === 'CRON' ? (
                    <div className="space-y-3">
                      <div className="flex flex-wrap gap-2">
                        <Button
                          variant="outline"
                          size="sm"
                          onClick={() =>
                            updateTrigger(index, {
                              expression: '0 0 9 * * *',
                              timezone: 'Asia/Shanghai',
                            })
                          }
                        >
                          每天 09:00
                        </Button>
                        <Button
                          variant="outline"
                          size="sm"
                          onClick={() =>
                            updateTrigger(index, {
                              expression: '0 0 9 * * MON-FRI',
                              timezone: 'Asia/Shanghai',
                            })
                          }
                        >
                          工作日 09:00
                        </Button>
                        <Button
                          variant="outline"
                          size="sm"
                          onClick={() =>
                            updateTrigger(index, {
                              expression: '0 0 * * * *',
                              timezone: 'Asia/Shanghai',
                            })
                          }
                        >
                          每小时
                        </Button>
                      </div>
                      <div className="grid gap-2 sm:grid-cols-2">
                        <TriggerInput
                          label="CRON 表达式（6 段）"
                          value={row.expression}
                          placeholder="0 0 9 * * *"
                          onChange={(v) => updateTrigger(index, { expression: v })}
                        />
                        <TriggerInput
                          label="时区"
                          value={row.timezone}
                          placeholder="UTC"
                          onChange={(v) => updateTrigger(index, { timezone: v })}
                        />
                      </div>
                    </div>
                  ) : null}
                  {row.type === 'FIXED_RATE' || row.type === 'FIXED_DELAY' ? (
                    <div className="grid gap-2 sm:grid-cols-2">
                      <TriggerInput
                        label="间隔秒数"
                        value={row.intervalSeconds}
                        inputMode="numeric"
                        placeholder="如 3600"
                        onChange={(v) => updateTrigger(index, { intervalSeconds: v })}
                      />
                      <TriggerInput
                        label={
                          row.type === 'FIXED_RATE'
                            ? '锚点 anchorAt（留空 = 保持既有锚点）'
                            : '锚点 anchorAt（可选）'
                        }
                        value={row.anchorAt}
                        placeholder="2026-11-20T09:00:00Z"
                        onChange={(v) => updateTrigger(index, { anchorAt: v })}
                      />
                    </div>
                  ) : null}
                  {row.type === 'DAILY_WINDOW' ? (
                    <div className="grid gap-2 sm:grid-cols-3">
                      <TriggerInput
                        label="窗口开始（如 09:00）"
                        value={row.windowStart}
                        onChange={(v) => updateTrigger(index, { windowStart: v })}
                      />
                      <TriggerInput
                        label="窗口结束（如 18:00，不跨午夜）"
                        value={row.windowEnd}
                        onChange={(v) => updateTrigger(index, { windowEnd: v })}
                      />
                      <TriggerInput
                        label="时区"
                        value={row.timezone}
                        placeholder="UTC"
                        onChange={(v) => updateTrigger(index, { timezone: v })}
                      />
                    </div>
                  ) : null}
                  {row.type === 'ONCE' ? (
                    <TriggerInput
                      label="计划时刻 fireAt（ISO 时间）"
                      value={row.fireAt}
                      placeholder="2026-11-21T09:00:00Z"
                      onChange={(v) => updateTrigger(index, { fireAt: v })}
                    />
                  ) : null}
                  {row.type === 'DEPENDENCY' ? (
                    <div className="grid gap-2 sm:grid-cols-2">
                      <TriggerInput
                        label="上游任务 ID"
                        value={row.upstreamDefinitionId}
                        onChange={(v) => updateTrigger(index, { upstreamDefinitionId: v })}
                      />
                      <label className="block space-y-1 text-sm">
                        成功后触发 onOutcome
                        <select
                          className={selectClass}
                          value={row.onOutcome || 'SUCCESS'}
                          onChange={(e) => updateTrigger(index, { onOutcome: e.target.value })}
                        >
                          <option value="SUCCESS">SUCCESS</option>
                          <option value="SUCCEEDED">SUCCEEDED</option>
                        </select>
                      </label>
                    </div>
                  ) : null}
                  {(JOB_TEMPLATE_TRIGGER_TYPES as readonly string[]).includes(row.type) ? null : (
                    <p className="text-muted-foreground text-xs">
                      字典外类型：仅可改名，类型与字段原样保存，不改不丢。
                    </p>
                  )}
                  <details className="border-border rounded-md border p-3">
                    <summary className="cursor-pointer text-xs">限制计划生效日期（可选）</summary>
                    <div className="mt-3 grid gap-2 sm:grid-cols-2">
                      <TriggerInput
                        label="生效起点 startAt（可选，ISO 时间）"
                        value={row.startAt}
                        placeholder="2026-01-01T00:00:00Z"
                        onChange={(v) => updateTrigger(index, { startAt: v })}
                      />
                      <TriggerInput
                        label="生效终点 endAt（可选，ISO 时间）"
                        value={row.endAt}
                        placeholder="2027-01-01T00:00:00Z"
                        onChange={(v) => updateTrigger(index, { endAt: v })}
                      />
                    </div>
                  </details>
                </div>
              ))}
              <div className="flex items-center gap-3">
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() =>
                    setTriggers((prev) => [
                      ...prev,
                      jobTemplateTriggerRowFromView({
                        name: '每天上午执行',
                        type: 'CRON',
                        expression: '0 0 9 * * *',
                        timezone: 'Asia/Shanghai',
                        status: 'PAUSED',
                      }),
                    ])
                  }
                >
                  添加执行计划
                </Button>
                <Button onClick={() => save.submit()} disabled={save.pending}>
                  {save.pending ? '保存中…' : '保存计划'}
                </Button>
                {save.error ? <span className="text-destructive text-sm">{save.error}</span> : null}
              </div>
            </div>
          </div>
        )}
      </SectionCard>

      <SectionCard
        title="应用到账号"
        description="选择账号，预览变更后确认应用。若其他人同时修改了配置，请重新预览。"
      >
        {accounts.error ? (
          <p className="text-destructive text-sm">
            {accounts.error}
            <Button variant="outline" size="sm" className="ml-2" onClick={accounts.reload}>
              重试
            </Button>
          </p>
        ) : !accounts.data ? (
          <p className="text-muted-foreground text-sm">账号读取中…</p>
        ) : (
          <div className="space-y-3">
            <div className="flex flex-wrap items-center gap-2">
              <Button
                variant="outline"
                size="sm"
                onClick={() => setAccountsPage((page) => Math.max(1, page - 1))}
                disabled={accountsPage <= 1}
              >
                上一页
              </Button>
              <span className="text-muted-foreground text-xs">
                第 {accountsPage} / {totalPages} 页（每页 {PAGE_SIZE}）
              </span>
              <Button
                variant="outline"
                size="sm"
                onClick={() => setAccountsPage((page) => Math.min(totalPages, page + 1))}
                disabled={accountsPage >= totalPages}
              >
                下一页
              </Button>
              <span className="text-muted-foreground text-xs">
                已选 {selected.size}（单批上限 {PAGE_SIZE}）
              </span>
            </div>
            <div className="max-h-60 space-y-1 overflow-y-auto rounded-lg border p-2">
              {accounts.data.records.map((account) => (
                <label key={account.id} className="flex items-center gap-2 text-sm">
                  <input
                    type="checkbox"
                    checked={selected.has(account.id)}
                    onChange={() => toggle(account.id)}
                  />
                  <span>{account.label}</span>
                  {account.jobDefinitionId ? null : <Badge variant="outline">未绑定任务</Badge>}
                </label>
              ))}
              {accounts.data.records.length === 0 ? (
                <p className="text-muted-foreground text-sm">该站点暂无账号。</p>
              ) : null}
            </div>
            <div className="flex items-center gap-3">
              <Button
                variant="outline"
                onClick={() => previewCommand.submit([...selected])}
                disabled={previewCommand.pending || selected.size === 0}
              >
                {previewCommand.pending ? '预览中…' : '预览差异（已选 ' + selected.size + '）'}
              </Button>
              {previewCommand.error ? (
                <span className="text-destructive text-sm">{previewCommand.error}</span>
              ) : null}
            </div>
          </div>
        )}

        {preview ? (
          <div className="mt-3 space-y-2">
            <p className="text-sm font-medium">
              预览快照（站点版本 {preview.siteVersion}）— 应用将按以下冻结版本提交：
            </p>
            {preview.targets.map((target) => (
              <div key={target.accountId} className="space-y-2 rounded-lg border p-3">
                <div className="flex items-center gap-2 text-sm">
                  <span className="font-medium">{accountLabel(target.accountId)}</span>
                  {target.changed ? (
                    <Badge variant="default">将变更</Badge>
                  ) : (
                    <Badge variant="secondary">无变化</Badge>
                  )}
                </div>
                <div className="text-muted-foreground text-xs">
                  {DIFF_FIELDS.map((field) => (
                    <p key={field}>
                      {field}: {diffText(target.before, field)} → {diffText(target.after, field)}
                    </p>
                  ))}
                  <p>{policyDiff(target)}</p>
                  <p>冻结校验触发器 {frozenCount(target)} 项（含归档行）</p>
                </div>
                {target.triggerChanges.length > 0 ? (
                  <div className="space-y-1">
                    {target.triggerChanges.map((change, index) => (
                      <p key={index} className="text-xs">
                        <Badge variant={ACTION_VARIANT[change.action] ?? 'outline'}>
                          {change.action}
                        </Badge>{' '}
                        {change.input?.name ?? change.triggerId ?? ''}
                        {change.triggerId
                          ? '（触发器 #' +
                            change.triggerId +
                            ' v' +
                            (change.expectedVersion ?? '—') +
                            '）'
                          : ''}
                      </p>
                    ))}
                  </div>
                ) : null}
              </div>
            ))}
            <div className="flex items-center gap-3">
              <label className="block flex-1 space-y-1 text-sm">
                应用依据（必填）
                <Input
                  value={applyReason}
                  onChange={(e) => setApplyReason(e.target.value)}
                  placeholder="如：初次下发站点默认模板"
                />
              </label>
              <Button
                className="mt-5"
                onClick={() => apply.submit(preview, applyReason)}
                disabled={apply.pending || preview.targets.length === 0}
              >
                {apply.pending ? '应用中…' : '确认应用'}
              </Button>
            </div>
            {apply.error ? (
              <p className="text-destructive text-sm">
                {apply.error}
                <span className="text-muted-foreground">
                  {' '}
                  — 冲突时整批回滚，输入已保留；请重新预览后重试。
                </span>
              </p>
            ) : null}
          </div>
        ) : null}

        {applied ? (
          <div className="mt-3 space-y-1 rounded-lg border p-3 text-sm">
            <p>
              {applied.duplicate ? '重复请求：同一 requestId 已应用过，结果如下。' : '应用成功。'}
            </p>
            {applied.applied.map((target) => (
              <p key={target.accountId} className="text-xs">
                {accountLabel(target.accountId)}：任务版本 {target.newVersion}
                ，触发器变更 {target.appliedTriggers} 项。
              </p>
            ))}
          </div>
        ) : null}
      </SectionCard>
    </div>
  );
}
