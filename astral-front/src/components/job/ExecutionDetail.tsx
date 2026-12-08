'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useState } from 'react';
import { fetchDictOptions } from '@/api/dict';
import { jobApi, type JobId } from '@/api/job';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { InfoList, InfoRow } from '@/components/info-list';
import { SectionCard } from '@/components/section-card';
import { Button } from '@/components/ui/button';
import { JobEnum, JobReadTable, useJobRead } from './JobReadTable';
import { ExecutionActions } from './ExecutionActions';

export interface ExecutionDetailProps {
  id: JobId;
}

const DICTIONARIES = [
  'job_execution_state',
  'job_attempt_state',
  'job_attempt_kind',
  'job_log_state',
];

export function ExecutionDetail({ id }: ExecutionDetailProps) {
  const [cursor, setCursor] = useState(0);
  const [attemptId, setAttemptId] = useState('');
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const details = useJobRead(
    useCallback(
      async (signal) => {
        const [execution, attempts] = await Promise.all([
          jobApi.execution(id, { signal, silent: true }),
          jobApi.attempts(id, { signal, silent: true }),
        ]);
        if (!execution.data || !Array.isArray(attempts.data)) throw new Error('执行详情响应缺失');
        return { execution: execution.data, attempts: attempts.data };
      },
      [id],
    ),
    true,
  );
  const logs = useJobRead(
    useCallback(
      async (signal) => {
        const result = await jobApi.logs(id, cursor, { signal, silent: true });
        if (
          !result.data ||
          !Array.isArray(result.data.records) ||
          !Number.isFinite(result.data.nextSequence)
        ) {
          throw new Error('日志游标响应缺失');
        }
        return result.data;
      },
      [id, cursor],
    ),
    true,
  );
  const execution = details.data?.execution;
  const logRows = logs.data?.records.filter(
    (row) => !attemptId || String(row.attemptId) === attemptId,
  );
  return (
    <div className="space-y-4">
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <AdminLoadNotice
        error={details.error}
        hasData={Boolean(details.data)}
        onRetry={details.reload}
      />
      {execution?.state === 'UNKNOWN' ? (
        <div
          role="status"
          className="border-destructive/40 bg-destructive/5 rounded-lg border p-4 text-sm"
        >
          <p className="text-destructive font-semibold">待核验</p>
          <p className="mt-1">外部动作可能已经成功。请先核验已有结果，不要重复执行签到。</p>
          <InfoList className="mt-3" gap="sm">
            <InfoRow label="核验原因">
              {execution.reconcileReason ?? execution.reasonCode ?? '—'}
            </InfoRow>
            <InfoRow label="已核验次数">{execution.reconcileAttempts ?? '—'}</InfoRow>
            <InfoRow label="下次核验">{execution.nextReconcileAt ?? '—'}</InfoRow>
          </InfoList>
        </div>
      ) : null}
      {!execution && details.loading ? <p role="status">正在读取执行时间线…</p> : null}
      {execution ? (
        <div className="grid gap-4 md:grid-cols-2">
          <SectionCard title="计划与排队">
            <InfoList gap="sm">
              <InfoRow label="执行 ID">{execution.id}</InfoRow>
              <InfoRow label="业务日期">{execution.businessDate ?? '—'}</InfoRow>
              <InfoRow label="计划时刻">{execution.scheduledFor}</InfoRow>
              <InfoRow label="可领取时刻">{execution.availableAt}</InfoRow>
              <InfoRow label="冻结定义版本">{execution.definitionVersion}</InfoRow>
              <InfoRow label="冻结调度版本">{execution.scheduleVersion ?? '—'}</InfoRow>
            </InfoList>
          </SectionCard>
          <SectionCard title="领取与重试">
            <InfoList gap="sm">
              <InfoRow label="开始时刻">{execution.startedAt ?? '尚未开始'}</InfoRow>
              <InfoRow label="尝试次数">{execution.attemptCount}</InfoRow>
              <InfoRow label="重试次数">{execution.retryCount}</InfoRow>
              <InfoRow label="有效优先级">{execution.effectivePriority}</InfoRow>
              <InfoRow label="取消请求">{execution.cancelRequestedAt ?? '未请求'}</InfoRow>
            </InfoList>
          </SectionCard>
          <SectionCard
            title="业务步骤"
            className="md:col-span-2"
            description="切换尝试只筛选当前日志页；所有时间使用后端返回的带偏移时刻。"
          >
            <label className="mb-3 flex flex-wrap items-center gap-2 text-sm">
              当前尝试
              <SearchableNativeSelect
                aria-label="切换执行尝试"
                className="border-input bg-background focus-visible:ring-ring h-9 max-w-full rounded-md border px-3 focus-visible:ring-2"
                value={attemptId}
                onChange={(event) => setAttemptId(event.target.value)}
              >
                <option value="">全部尝试</option>
                {details.data?.attempts.map((attempt) => (
                  <option key={attempt.id} value={String(attempt.id)}>
                    #{attempt.attemptNo} · {attempt.state}
                  </option>
                ))}
              </SearchableNativeSelect>
            </label>
            <JobReadTable
              rowKey="id"
              dataSource={details.data?.attempts}
              error=""
              onRetry={details.reload}
              pagination={false}
              size="small"
              emptyText="尚无执行尝试。"
              columns={[
                { title: '尝试', dataIndex: 'attemptNo', align: 'right' },
                {
                  title: '类型',
                  render: (_, row) => (
                    <JobEnum value={row.kind} options={dicts.data?.job_attempt_kind} />
                  ),
                },
                {
                  title: '状态',
                  render: (_, row) => (
                    <JobEnum value={row.state} options={dicts.data?.job_attempt_state} />
                  ),
                },
                { title: '开始', dataIndex: 'startedAt' },
                { title: '结束', dataIndex: 'finishedAt' },
                { title: '错误码', dataIndex: 'errorCode' },
              ]}
            />
          </SectionCard>
          <SectionCard title="最终结果" className="md:col-span-2">
            <InfoList gap="sm">
              <InfoRow label="执行状态">
                <JobEnum value={execution.state} options={dicts.data?.job_execution_state} />
              </InfoRow>
              <InfoRow label="结束时刻">{execution.finishedAt ?? '尚未结束'}</InfoRow>
              <InfoRow label="原因码">{execution.reasonCode ?? '—'}</InfoRow>
              <InfoRow label="日志状态">
                <JobEnum
                  value={logs.data?.logState ?? execution.logState}
                  options={dicts.data?.job_log_state}
                />
              </InfoRow>
            </InfoList>
          </SectionCard>
        </div>
      ) : null}
      {execution ? (
        <ExecutionActions key={execution.id} execution={execution} onChanged={details.reload} />
      ) : null}
      <SectionCard
        title="游标日志"
        description={`按 sequenceNo 排序，每页最多 500 条；当前读取游标 ${cursor}。只展示事件码，不回显执行配置及认证内容。`}
      >
        {logs.data?.logState === 'INCOMPLETE' || (logs.data?.incompleteRanges?.length ?? 0) > 0 ? (
          <p role="status" className="text-destructive mb-3 text-sm">
            日志存在缺口，不能据此推断完整业务过程；缺失范围以服务端记录为准。
          </p>
        ) : null}
        {logs.data?.incompleteRanges?.length ? (
          <ul aria-label="日志缺失范围" className="mb-3 space-y-2 rounded-md border p-3 text-sm">
            {logs.data.incompleteRanges.map((range, index) => (
              <li key={index} className="flex flex-wrap gap-x-4 gap-y-1">
                <span>尝试 {range.attemptId ?? '未关联'}</span>
                <span>
                  时间 {range.from ?? '未知'} 至 {range.to}
                </span>
                <span>
                  丢失条数：{typeof range.droppedCount === 'number' ? range.droppedCount : '未知'}
                </span>
              </li>
            ))}
          </ul>
        ) : null}
        <JobReadTable
          rowKey="sequenceNo"
          dataSource={logRows}
          loading={logs.loading}
          error={logs.error}
          onRetry={logs.reload}
          pagination={false}
          size="small"
          emptyText="当前日志页没有匹配事件；运行中将继续刷新。"
          columns={[
            { title: '序号', dataIndex: 'sequenceNo', align: 'right' },
            { title: '发生时刻', dataIndex: 'occurredAt' },
            { title: '步骤', dataIndex: 'stepId' },
            { title: '事件码', dataIndex: 'eventCode', className: 'break-all whitespace-normal' },
            { title: '耗时（毫秒）', dataIndex: 'elapsedMs', align: 'right' },
          ]}
          footer={
            <div className="flex flex-wrap items-center gap-2">
              <Button
                variant="outline"
                size="sm"
                disabled={cursor === 0 || logs.loading}
                onClick={() => setCursor(0)}
              >
                返回首批
              </Button>
              <Button
                variant="outline"
                size="sm"
                disabled={logs.loading || !logs.data?.hasMore || logs.data.nextSequence <= cursor}
                onClick={() => {
                  if (logs.data) setCursor(logs.data.nextSequence);
                }}
              >
                读取后续日志
              </Button>
              <span className="text-muted-foreground text-xs">
                轮询在当前页刷新；仅使用已提交的 nextSequence 续读。
              </span>
            </div>
          }
        />
      </SectionCard>
    </div>
  );
}
