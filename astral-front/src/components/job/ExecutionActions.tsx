/** 执行操作条：取消 / 重试（快照模式） / 立即核验 / 凭证据处置（§6.4–§6.6）。
 * UNKNOWN 只允许 CONFIRMED_SUCCESS / CONFIRMED_NOT_DONE + 停止证明 + 证据引用，
 * 不提供无条件清隔离重跑；服务端证据不足会保持 MANUAL，前端如实显示错误。 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useState } from 'react';
import { fetchDictOptions } from '@/api/dict';
import { jobApi, type JobExecution } from '@/api/job';
import { SectionCard } from '@/components/section-card';
import { Button } from '@/components/ui/button';
import { Textarea } from '@/components/ui/textarea';
import { useJobRead } from './JobReadTable';
import { JobConfirmAction } from './JobConfirmAction';
import { useJobCommand } from './useJobCommand';

const selectClass =
  'border-input bg-background h-9 max-w-full rounded-md border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

/** 取消对可取消状态才有意义；终态提供重试；UNKNOWN 提供核验与处置。 */
const CANCELLABLE = new Set([
  'READY',
  'SCHEDULED',
  'RUNNING',
  'RETRY_WAIT',
  'WAITING_AUTH',
  'BLOCKED',
]);
const RETRYABLE = new Set(['FAILED', 'TIMED_OUT', 'CANCELLED', 'SKIPPED']);
const EVIDENCE_REFERENCE =
  /^(?:artifact:[1-9]\d*|audit:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|remote:sha256:[0-9a-f]{64})$/;

export function ExecutionActions({
  execution,
  onChanged,
}: {
  execution: JobExecution;
  onChanged: () => void;
}) {
  const [resolution, setResolution] = useState<'CONFIRMED_SUCCESS' | 'CONFIRMED_NOT_DONE'>(
    'CONFIRMED_NOT_DONE',
  );
  const stopProof = execution.stopProof ?? '';
  const [evidenceText, setEvidenceText] = useState('');
  const [reason, setReason] = useState('');
  const evidenceRefs = evidenceText
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean);
  const [formError, setFormError] = useState('');
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_resolve_resolution']), []));

  const version = execution.version;
  const requireVersion = (): number => {
    if (typeof version !== 'number') throw new Error('执行版本缺失，请刷新后重试');
    return version;
  };

  const invalidVersion = typeof version !== 'number' || !Number.isInteger(version) || version < 1;
  const cancel = useJobCommand<Awaited<ReturnType<typeof jobApi.cancelExecution>>, [string]>({
    action: 'other',
    freezeIntent: true,
    run: async (requestId, signal, commandReason: string) =>
      jobApi.cancelExecution(
        execution.id,
        {
          requestId,
          expectedVersion: requireVersion(),
          ...(commandReason ? { reason: commandReason } : {}),
        },
        { signal },
      ),
    onSuccess: onChanged,
  });
  const retry = useJobCommand<Awaited<ReturnType<typeof jobApi.retryExecution>>, [string]>({
    action: 'other',
    freezeIntent: true,
    run: async (requestId, signal, commandReason: string) =>
      jobApi.retryExecution(
        execution.id,
        {
          requestId,
          expectedVersion: requireVersion(),
          snapshotMode: 'SOURCE',
          ...(commandReason ? { reason: commandReason } : {}),
        },
        { signal },
      ),
    onSuccess: onChanged,
  });
  const reconcile = useJobCommand<Awaited<ReturnType<typeof jobApi.reconcileExecution>>, [string]>({
    action: 'other',
    freezeIntent: true,
    run: async (requestId, signal, commandReason: string) =>
      jobApi.reconcileExecution(
        execution.id,
        {
          requestId,
          expectedVersion: requireVersion(),
          ...(commandReason ? { reason: commandReason } : {}),
        },
        { signal },
      ),
    onSuccess: onChanged,
  });

  const resolve = useJobCommand({
    action: 'other',
    freezeIntent: true,
    run: async (requestId, signal) =>
      jobApi.resolveExecution(
        execution.id,
        {
          requestId,
          expectedVersion: requireVersion(),
          resolution,
          stopProof,
          evidenceRefs,
          reason: reason.trim(),
        },
        { signal },
      ),
    onSuccess: () => {
      setEvidenceText('');
      setReason('');
      onChanged();
    },
  });

  return (
    <SectionCard
      title="执行操作"
      description="取消需要等待执行确认停止；结果不确定时可先核验，再依据证据处置。"
    >
      {(execution.cancelRequestedAt || cancel.done) && CANCELLABLE.has(execution.state) ? (
        <p role="status" className="text-muted-foreground mb-3 text-sm">
          取消已请求，正在等待停止确认；详情会自动刷新。
        </p>
      ) : null}
      <div className="flex flex-wrap items-center gap-2">
        {CANCELLABLE.has(execution.state) ? (
          <JobConfirmAction
            label="请求取消"
            title="请求取消执行"
            description="取消为两阶段：先标记取消请求，运行中的尝试到达停止窗口后停止；已到终态的执行无法取消。"
            confirmLabel="请求取消"
            danger
            disabled={invalidVersion || Boolean(execution.cancelRequestedAt) || cancel.done}
            retained={cancel.retained}
            errorMessage={cancel.error}
            onConfirm={cancel.submit}
          />
        ) : null}
        {RETRYABLE.has(execution.state) ? (
          <JobConfirmAction
            label="手动重试"
            title="重试原执行"
            description="沿用原业务日、工作流和参数创建一个新执行，过期的业务日不能重试。需要今天或最新配置时，请从任务定义发起人工执行。"
            confirmLabel="重试"
            disabled={invalidVersion}
            retained={retry.retained}
            errorMessage={retry.error}
            onConfirm={retry.submit}
          />
        ) : null}
        {execution.state === 'UNKNOWN' ? (
          <JobConfirmAction
            label="立即核验"
            title="触发一次核验"
            description="核验用于确认外部动作的实际结果；证据不足时保持待核验状态。"
            confirmLabel="核验"
            disabled={invalidVersion}
            retained={reconcile.retained}
            errorMessage={reconcile.error}
            onConfirm={reconcile.submit}
          />
        ) : null}
      </div>

      {execution.state === 'UNKNOWN' ? (
        <div className="mt-4 space-y-3 rounded-lg border p-3">
          <p className="text-sm">
            处置前须由系统确认旧执行已停止，再提交核验结论、证据引用和理由。
            处置不会自动重新执行任务。
          </p>
          <div className="grid gap-3 sm:grid-cols-2">
            <label className="space-y-1 text-sm">
              处置结论
              <SearchableNativeSelect
                className={selectClass}
                value={resolution}
                disabled={resolve.pending || resolve.retained}
                onChange={(event) =>
                  setResolution(
                    event.target.value === 'CONFIRMED_SUCCESS'
                      ? 'CONFIRMED_SUCCESS'
                      : 'CONFIRMED_NOT_DONE',
                  )
                }
              >
                {['CONFIRMED_NOT_DONE', 'CONFIRMED_SUCCESS'].map((value) => (
                  <option key={value} value={value}>
                    {dicts.data?.job_resolve_resolution?.find((option) => option.value === value)
                      ?.label ?? value}
                  </option>
                ))}
              </SearchableNativeSelect>
            </label>
            <div className="space-y-1 text-sm" role="status">
              <p>停止确认</p>
              <p className="text-muted-foreground">
                {stopProof
                  ? '已取得系统停止证明，提交时自动附带。'
                  : '尚未确认停止，请先核验并刷新执行详情。'}
              </p>
            </div>
          </div>
          <label className="block space-y-1 text-sm">
            证据引用（必填，每行一条，最多 20 条）
            <Textarea
              rows={2}
              value={evidenceText}
              disabled={resolve.pending || resolve.retained}
              onChange={(event) => setEvidenceText(event.target.value)}
              maxLength={3860}
              placeholder={'artifact:123\naudit:事件UUID 或 remote:sha256:回执内容的64位摘要'}
            />
          </label>
          <label className="block space-y-1 text-sm">
            处置理由（必填）
            <Textarea
              rows={2}
              maxLength={1000}
              value={reason}
              disabled={resolve.pending || resolve.retained}
              onChange={(event) => setReason(event.target.value)}
              placeholder="说明已核实的事实和所选结论的依据"
            />
          </label>
          {resolve.retained ? (
            <p className="text-muted-foreground text-sm" role="status">
              上次请求结果尚未确认；重试会提交原处置内容。
            </p>
          ) : null}
          <div className="flex items-center gap-3">
            <Button
              onClick={async () => {
                if (resolve.retained) {
                  await resolve.submit();
                  return;
                }
                if (!stopProof) {
                  setFormError('系统尚未确认停止，请先核验并刷新详情');
                  return;
                }
                if (
                  evidenceRefs.length < 1 ||
                  evidenceRefs.length > 20 ||
                  evidenceRefs.some((ref) => ref.length > 192 || !EVIDENCE_REFERENCE.test(ref))
                ) {
                  setFormError('请提供 1～20 条附件、审计事件或远端回执摘要引用');
                  return;
                }
                if (typeof version !== 'number' || !Number.isInteger(version) || version < 1) {
                  setFormError('执行版本缺失，请刷新后重试');
                  return;
                }
                if (!reason.trim()) {
                  setFormError('请填写处置理由');
                  return;
                }
                setFormError('');
                await resolve.submit();
              }}
              disabled={resolve.pending || (!stopProof && !resolve.retained)}
            >
              {resolve.pending ? '处置中…' : resolve.retained ? '重试同一处置' : '提交处置结论'}
            </Button>
            {resolve.error ? (
              <span className="text-destructive text-sm">{resolve.error}</span>
            ) : null}
            {formError ? <span className="text-destructive text-sm">{formError}</span> : null}
          </div>
        </div>
      ) : null}
    </SectionCard>
  );
}
