'use client';

import { useState } from 'react';
import { jobApi, type JobTrigger, type JobTriggerReplayReceipt } from '@/api/job';
import { Button } from '@/components/ui/button';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { JobConfirmAction } from './JobConfirmAction';
import { useJobCommand } from './useJobCommand';

const RESET_TYPES = new Set(['CRON', 'FIXED_RATE', 'FIXED_DELAY', 'DAILY_WINDOW']);

/** Trigger-scoped actions use the trigger and definition versions; replay never dispatches a definition. */
export function TriggerActions({
  trigger,
  definitionVersion,
  onChanged,
}: {
  trigger: JobTrigger;
  definitionVersion?: number;
  onChanged: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [eventId, setEventId] = useState('');
  const [reason, setReason] = useState('');
  const [receipt, setReceipt] = useState<JobTriggerReplayReceipt | null>(null);
  const validVersion = Number.isSafeInteger(trigger.version) && (trigger.version ?? 0) > 0;
  const replay = useJobCommand<Awaited<ReturnType<typeof jobApi.replayTrigger>>, [string, string]>({
    action: 'other',
    freezeIntent: true,
    run: (requestId, signal, sourceEvent, commandReason) =>
      jobApi.replayTrigger(
        trigger.id,
        {
          requestId,
          expectedVersion: trigger.version!,
          expectedDefinitionVersion: definitionVersion!,
          eventId: sourceEvent,
          ...(commandReason ? { reason: commandReason } : {}),
        },
        { signal },
      ),
    onSuccess: (result) => {
      setReceipt(result.data);
      onChanged();
    },
  });
  const reset = useJobCommand<unknown, [string]>({
    action: 'other',
    freezeIntent: true,
    run: (requestId, signal, commandReason) =>
      jobApi.triggerAction(
        trigger.id,
        'reset-anchor',
        {
          expectedVersion: trigger.version!,
          requestId,
          ...(commandReason ? { reason: commandReason } : {}),
        },
        { signal },
      ),
    onSuccess: onChanged,
  });
  return (
    <>
      {RESET_TYPES.has(trigger.type) ? (
        <JobConfirmAction
          label="重置锚点"
          title="重置触发器锚点"
          description="重新计算后续计划时刻；历史执行保持原归属。请先确认需要调整调度起点。"
          disabled={!validVersion || reset.pending}
          retained={reset.retained}
          errorMessage={reset.error}
          onConfirm={reset.submit}
        />
      ) : null}
      {trigger.type === 'DEPENDENCY' ? (
        <>
          <Button
            variant="ghost"
            size="sm"
            disabled={
              !validVersion ||
              !Number.isSafeInteger(definitionVersion) ||
              (definitionVersion ?? 0) < 1
            }
            onClick={() => setOpen(true)}
          >
            回放依赖事件
          </Button>
          <Dialog
            open={open}
            onOpenChange={(next) => {
              if (!replay.pending) setOpen(next);
            }}
          >
            <DialogContent>
              <DialogHeader>
                <DialogTitle>回放依赖触发器事件</DialogTitle>
                <DialogDescription>
                  填写保留的上游执行成功事件 ID；服务端会核对事件、订阅及任务版本。
                </DialogDescription>
              </DialogHeader>
              <label className="space-y-1 text-sm">
                上游事件 ID（必填）
                <Input
                  maxLength={128}
                  value={eventId}
                  disabled={replay.pending || replay.retained}
                  onChange={(e) => setEventId(e.target.value)}
                />
              </label>
              <label className="space-y-1 text-sm">
                原因（可选）
                <Input
                  maxLength={1000}
                  value={reason}
                  disabled={replay.pending || replay.retained}
                  onChange={(e) => setReason(e.target.value)}
                />
              </label>
              {replay.retained ? (
                <p role="status" className="text-muted-foreground text-sm">
                  结果尚未确认，重试保留原事件、版本、原因和请求身份。
                </p>
              ) : null}
              {replay.error ? (
                <p role="alert" className="text-destructive text-sm">
                  {replay.error} 版本冲突请刷新任务后重新回放。
                </p>
              ) : null}
              <Button
                disabled={replay.pending || (!replay.retained && !eventId.trim())}
                onClick={() => replay.submit(eventId.trim(), reason.trim())}
              >
                {replay.pending ? '回放中…' : replay.retained ? '重试同一请求' : '确认回放'}
              </Button>
              {receipt ? (
                <div role="status" className="space-y-1 rounded-md border p-3 text-sm">
                  <p>
                    执行 {receipt.executionId} · 事件 {receipt.eventId}
                  </p>
                  <p>执行键 {receipt.executionKey}</p>
                  <p>
                    {receipt.duplicateRequest ? '重复请求，返回原执行' : '已创建执行'} · 去重保护：
                    {receipt.dedupProtected ? '是' : '否'} · 详情保留：
                    {receipt.detailsRetained ? '是' : '否'}
                  </p>
                  <p>去重到期：{receipt.dedupExpiresAt ?? '永久'}</p>
                </div>
              ) : null}
            </DialogContent>
          </Dialog>
        </>
      ) : null}
    </>
  );
}
