/** 运行监控扩展面板：概览、队列诊断、熔断、审计与事件投递（§14 监控页）。
 * 队列只读，必须可见 blockedReason/availableAt/deadlineAt/leaseUntil/nextCheckAt（存在才渲染）；
 * UNKNOWN 独立样式“待核验”，绝不并入失败计数。概览聚合数字原样透传，前端不自行加减。 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useId, useState, type ReactNode } from 'react';
import { ChevronDown, RefreshCw, RotateCcw } from 'lucide-react';
import { dictLabel, fetchDictOptions } from '@/api/dict';
import {
  jobApi,
  requireJobPage,
  type JobCircuit,
  type JobEventDelivery,
  type JobId,
  type JobQueueRow,
} from '@/api/job';
import { JobToolbar } from './JobToolbar';
import { StatCard } from '@/components/stat-card';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { JobEnum, JobReadTable, useJobRead } from './JobReadTable';
import { JobConfirmAction } from './JobConfirmAction';
import { useJobCommand } from './useJobCommand';
import { scheduleTime } from './job-presentation';

function MonitorCommandAction({
  kind,
  row,
  onSuccess,
}: {
  kind: 'reset' | 'replay';
  row: { id: JobId; version?: number; canReplay?: boolean; replayBlockedReason?: string | null };
  onSuccess: () => void;
}) {
  const eligible = kind === 'reset' || row.canReplay === true;
  const command = useJobCommand<unknown, [reason: string]>({
    action: 'other',
    freezeIntent: true,
    run: (requestId, signal, reason: string) => {
      if (!Number.isSafeInteger(row.version) || (row.version ?? 0) < 1) {
        throw new Error('记录版本缺失，请刷新后重试');
      }
      const body = { requestId, expectedVersion: row.version!, reason };
      return kind === 'reset'
        ? jobApi.resetCircuit(row.id, body, { signal })
        : jobApi.replayEventDelivery(row.id, body, { signal });
    },
    onSuccess,
  });
  return (
    <JobConfirmAction
      label={kind === 'reset' ? '重置' : '重放'}
      icon={kind === 'reset' ? <RotateCcw className="size-4" /> : <RefreshCw className="size-4" />}
      title={kind === 'reset' ? '重置熔断器' : '重放该投递项'}
      description={
        kind === 'reset'
          ? '恢复任务执行并清零失败计数；确认上游故障已排除后再操作。'
          : '按服务端确认的资格重放此投递项；请确认上一次投递结果并填写依据。'
      }
      confirmLabel={kind === 'reset' ? '重置' : '重放'}
      requireReason
      retained={command.retained}
      errorMessage={command.error}
      disabled={
        command.pending ||
        (!command.retained &&
          (!eligible || !Number.isSafeInteger(row.version) || (row.version ?? 0) < 1))
      }
      onConfirm={command.submit}
    />
  );
}

const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

/** §5.1 执行状态值域：UNKNOWN 必须可单独筛选。 */
const EXECUTION_STATE_FALLBACK = [
  'SCHEDULED',
  'READY',
  'RUNNING',
  'RETRY_WAIT',
  'WAITING_AUTH',
  'BLOCKED',
  'UNKNOWN',
  'SUCCEEDED',
  'FAILED',
  'TIMED_OUT',
  'CANCELLED',
  'SKIPPED',
];

function OverviewSection() {
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_execution_state']), []));
  const overview = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.overview({ signal });
      if (!result.data || typeof result.data !== 'object') throw new Error('概览响应缺失');
      return result.data as Record<string, unknown>;
    }, []),
    true,
  );
  const primaryKeys = ['total', 'succeeded', 'failed', 'unknown'];
  const stateLabel = (key: string) =>
    key === 'total'
      ? '全部执行'
      : dictLabel(
          dicts.data?.job_execution_state,
          key.replace(/[A-Z]/g, (letter) => `_${letter}`).toUpperCase(),
        );
  const displayValue = (value: unknown) =>
    value === null || value === undefined
      ? '—'
      : typeof value === 'object'
        ? JSON.stringify(value)
        : String(value);
  return (
    <div className="space-y-4">
      <JobToolbar title="执行概览" description="自动更新 · 待核验的执行单独统计。" />
      <AdminLoadNotice
        error={overview.error}
        hasData={Boolean(overview.data)}
        onRetry={overview.reload}
      />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {overview.loading && !overview.data ? <AdminLoadingNotice /> : null}
      {overview.data ? (
        <>
          <div className="grid grid-cols-2 gap-3 sm:grid-cols-4">
            {Object.entries(overview.data)
              .filter(([key]) => primaryKeys.includes(key))
              .map(([key, value]) => (
                <StatCard
                  key={key}
                  size="compact"
                  className="min-w-0 rounded-lg shadow-none"
                  tone={key === 'unknown' && Number(value) > 0 ? 'warn' : 'normal'}
                  label={stateLabel(key)}
                  value={displayValue(value)}
                />
              ))}
          </div>
          <dl className="grid grid-cols-2 gap-x-6 gap-y-3 px-1 pb-2 text-sm sm:grid-cols-3">
            {Object.entries(overview.data)
              .filter(([key]) => !primaryKeys.includes(key))
              .map(([key, value]) => (
                <div key={key} className="flex items-center justify-between gap-3">
                  <dt className="text-muted-foreground">{stateLabel(key)}</dt>
                  <dd className="font-medium tabular-nums">{displayValue(value)}</dd>
                </div>
              ))}
          </dl>
        </>
      ) : null}
    </div>
  );
}

function QueueSection() {
  const [stateFilter, setStateFilter] = useState('');
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_execution_state']), []));
  const queue = useJobRead(
    useCallback(
      async (signal) => {
        const result = await jobApi.queue(
          { pageNum: 1, pageSize: 50, ...(stateFilter ? { state: stateFilter } : {}) },
          { signal },
        );
        return requireJobPage(result.data).records;
      },
      [stateFilter],
    ),
    true,
  );
  const stateOptions = dicts.data?.job_execution_state?.length
    ? dicts.data.job_execution_state.map((option) => ({
        value: option.value,
        label: option.label,
      }))
    : EXECUTION_STATE_FALLBACK.map((value) => ({ value, label: value }));
  return (
    <div>
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <div className="mb-3 flex flex-wrap items-end gap-3">
        <label className="w-48 text-sm">
          状态筛选
          <SearchableNativeSelect
            className={selectClass}
            value={stateFilter}
            onChange={(event) => setStateFilter(event.target.value)}
          >
            <option value="">全部状态</option>
            {stateOptions.map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </SearchableNativeSelect>
        </label>
      </div>
      <JobReadTable<JobQueueRow>
        rowKey="id"
        dataSource={queue.data ?? undefined}
        loading={queue.loading}
        error={queue.error}
        onRetry={queue.reload}
        emptyText="当前队列没有匹配的执行。"
        columns={[
          {
            title: '执行',
            dataIndex: 'executionKey',
            render: (_, row) => (
              <span className="font-mono text-xs">{String(row.executionKey ?? row.id)}</span>
            ),
          },
          {
            title: '状态',
            render: (_, row) => (
              <span
                className={row.state === 'UNKNOWN' ? 'text-destructive font-medium' : undefined}
              >
                <JobEnum value={row.state} options={dicts.data?.job_execution_state} />
                {row.state === 'UNKNOWN' ? '（待核验，勿重复执行）' : ''}
              </span>
            ),
          },
          { title: '阻挡原因', dataIndex: 'blockedReason' },
          { title: '原因码', dataIndex: 'reasonCode' },
          {
            title: '可用时刻',
            render: (_, row) => (row.availableAt ? scheduleTime(row.availableAt) : '—'),
          },
          {
            title: '截止时刻',
            render: (_, row) => (row.deadlineAt ? scheduleTime(row.deadlineAt) : '—'),
          },
          {
            title: '租约到期',
            render: (_, row) => (row.leaseUntil ? scheduleTime(row.leaseUntil) : '—'),
          },
          {
            title: '下次检查',
            render: (_, row) => (row.nextCheckAt ? scheduleTime(row.nextCheckAt) : '—'),
          },
        ]}
      />
    </div>
  );
}

function CircuitSection() {
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_circuit_state']), []));
  const circuits = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.circuits({ pageNum: 1, pageSize: 50 }, { signal });
      return requireJobPage(result.data).records;
    }, []),
    true,
  );
  return (
    <div>
      <JobReadTable<JobCircuit>
        rowKey="id"
        dataSource={circuits.data ?? undefined}
        loading={circuits.loading}
        error={circuits.error}
        onRetry={circuits.reload}
        emptyText="暂无熔断记录。"
        columns={[
          { title: '熔断对象', dataIndex: 'circuitKey' },
          {
            title: '状态',
            render: (_, row) => (
              <JobEnum value={row.state} options={dicts.data?.job_circuit_state} />
            ),
          },
          { title: '失败计数', dataIndex: 'failureCount', align: 'right' },
          { title: '阈值', dataIndex: 'failureThreshold', align: 'right' },
          { title: '下次探测', dataIndex: 'nextProbeAt' },
          {
            title: '操作',
            width: 64,
            render: (_, row) => (
              <MonitorCommandAction kind="reset" row={row} onSuccess={circuits.reload} />
            ),
          },
        ]}
      />
    </div>
  );
}

function AuditSection() {
  const events = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.auditEvents({ pageNum: 1, pageSize: 50 }, { signal });
      return requireJobPage(result.data).records;
    }, []),
    true,
  );
  return (
    <div>
      <JobReadTable
        rowKey="id"
        dataSource={events.data ?? undefined}
        loading={events.loading}
        error={events.error}
        onRetry={events.reload}
        emptyText="暂无审计事件。"
        columns={[
          { title: '时间', render: (_, row) => scheduleTime(row.occurredAt) },
          { title: '动作', dataIndex: 'action' },
          { title: '对象类型', dataIndex: 'objectType' },
          { title: '对象', dataIndex: 'objectId' },
          { title: '操作者', dataIndex: 'actorId' },
          {
            title: '版本',
            render: (_, row) => (
              <span>
                {row.oldVersion ?? '—'} → {row.newVersion ?? '—'}
              </span>
            ),
          },
          {
            title: '摘要',
            render: (_, row) =>
              row.summary ? (
                <details className="max-w-sm text-xs">
                  <summary className="text-primary cursor-pointer">查看详情</summary>
                  <pre className="text-muted-foreground mt-2 break-all whitespace-pre-wrap">
                    {row.summary}
                  </pre>
                </details>
              ) : (
                '—'
              ),
          },
        ]}
      />
    </div>
  );
}

function DeliverySection() {
  const dicts = useJobRead(
    useCallback(
      () => fetchDictOptions(['job_event_delivery_kind', 'job_event_delivery_state']),
      [],
    ),
  );
  const deliveries = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.eventDeliveries({ pageNum: 1, pageSize: 50 }, { signal });
      return requireJobPage(result.data).records;
    }, []),
    true,
  );
  return (
    <div>
      <JobReadTable<JobEventDelivery>
        rowKey="id"
        dataSource={deliveries.data ?? undefined}
        loading={deliveries.loading}
        error={deliveries.error}
        onRetry={deliveries.reload}
        emptyText="暂无投递记录。"
        columns={[
          { title: '事件', dataIndex: 'eventId' },
          {
            title: '类型',
            render: (_, row) => (
              <JobEnum value={row.kind} options={dicts.data?.job_event_delivery_kind} />
            ),
          },
          {
            title: '状态',
            render: (_, row) => (
              <JobEnum value={row.state} options={dicts.data?.job_event_delivery_state} />
            ),
          },
          { title: '目标', dataIndex: 'targetKey' },
          { title: '尝试次数', dataIndex: 'attempts', align: 'right' },
          { title: '下次尝试', dataIndex: 'nextAttemptAt' },
          { title: '终结时间', dataIndex: 'finishedAt' },
          {
            title: '操作',
            render: (_, row) => (
              <div>
                <MonitorCommandAction kind="replay" row={row} onSuccess={deliveries.reload} />
                {row.canReplay !== true ? (
                  <p className="text-muted-foreground text-xs">
                    {row.replayBlockedReason ?? '尚未取得重放资格，请刷新或核实投递结果'}
                  </p>
                ) : null}
              </div>
            ),
          },
        ]}
      />
    </div>
  );
}

function MonitorSection({
  title,
  description,
  children,
  defaultOpen = false,
}: {
  title: string;
  description: string;
  children: ReactNode;
  defaultOpen?: boolean;
}) {
  const [expanded, setExpanded] = useState(defaultOpen);
  const [visited, setVisited] = useState(defaultOpen);
  const contentId = useId();
  return (
    <section className="border-border bg-card rounded-xl border">
      <h3>
        <button
          type="button"
          aria-label={title}
          aria-expanded={expanded}
          aria-controls={contentId}
          className="focus-visible:outline-ring flex w-full items-center justify-between gap-4 rounded-xl p-5 text-left"
          onClick={() => {
            setExpanded(!expanded);
            setVisited(true);
          }}
        >
          <span>
            <span className="block text-sm font-semibold">{title}</span>
            <span className="text-muted-foreground mt-1 block text-xs leading-5 font-normal">
              {description}
            </span>
          </span>
          <ChevronDown
            aria-hidden
            className={`size-4 shrink-0 transition-transform ${expanded ? 'rotate-180' : ''}`}
          />
        </button>
      </h3>
      <div id={contentId} hidden={!expanded} className="px-5 pb-5">
        {visited ? children : null}
      </div>
    </section>
  );
}

export function JobMonitorPanel({ nodes }: { nodes?: ReactNode } = {}) {
  return (
    <div className="space-y-3">
      <OverviewSection />
      {nodes ? (
        <MonitorSection title="执行节点" description="查看节点状态与最近心跳。" defaultOpen>
          {nodes}
        </MonitorSection>
      ) : null}
      <MonitorSection title="执行队列" description="查看等待中的任务与阻挡原因。">
        <QueueSection />
      </MonitorSection>
      <MonitorSection title="失败保护" description="连续失败时暂停执行；排除故障后可重置。">
        <CircuitSection />
      </MonitorSection>
      <MonitorSection title="操作审计" description="查询配置修改与人工操作记录。">
        <AuditSection />
      </MonitorSection>
      <MonitorSection title="事件投递" description="查看投递结果，按需重放符合条件的事件。">
        <DeliverySection />
      </MonitorSection>
    </div>
  );
}
