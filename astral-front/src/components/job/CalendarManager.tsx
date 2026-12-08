/** 调度日历管理：创建/编辑、星期规则、日期例外导入（预览+确认）、影响实例取消（预览+确认）。
 * 所有写操作携带 expectedVersion；预览结果按后端合同宽容渲染，未知结构退化为键值/JSON，绝不编造。 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useRef, useState } from 'react';
import { Ban, CalendarDays, Pencil } from 'lucide-react';
import { fetchDictOptions } from '@/api/dict';
import {
  jobApi,
  requireJobPage,
  type JobCalendar,
  type JobCalendarDatesPreview,
  type JobCalendarCancelPreview,
} from '@/api/job';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { JobToolbar } from './JobToolbar';
import { Button } from '@/components/ui/button';
import { ActionIcon } from '@/components/action-icon';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { JobEnum, JobReadTable, useJobRead } from './JobReadTable';
import { JobConfirmAction } from './JobConfirmAction';
import { useJobCommand } from './useJobCommand';

const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

const WEEKDAYS = [
  { value: 1, label: '一' },
  { value: 2, label: '二' },
  { value: 3, label: '三' },
  { value: 4, label: '四' },
  { value: 5, label: '五' },
  { value: 6, label: '六' },
  { value: 7, label: '日' },
];

const DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;

interface CalendarDraft {
  name: string;
  timezone: string;
  description: string;
  weekdays: number[];
  enabled: boolean;
}

function toDraft(calendar: JobCalendar | null): CalendarDraft {
  return {
    name: calendar?.name ?? '',
    timezone: calendar?.timezone ?? 'Asia/Shanghai',
    description: calendar?.description ?? '',
    weekdays: calendar?.weekdayRule ?? [],
    enabled: calendar?.enabled ?? true,
  };
}

function CalendarEditDialog({
  calendar,
  onClose,
  onSaved,
}: {
  calendar: JobCalendar | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const editing = calendar !== null;
  const [draft, setDraft] = useState<CalendarDraft>(() => toDraft(calendar));
  const save = useJobCommand<JobCalendar, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const trimmedName = draft.name.trim();
      const timezone = draft.timezone.trim();
      if (!trimmedName) throw new Error('日历名称必填');
      if (!timezone) throw new Error('时区必填（IANA 名称，如 Asia/Shanghai）');
      const weekdayRule =
        draft.weekdays.length > 0 ? [...draft.weekdays].sort((a, b) => a - b) : null;
      const description = draft.description.trim() ? draft.description.trim() : undefined;
      if (editing) {
        if (calendar === null || calendar.version === undefined)
          throw new Error('日历版本缺失，请刷新后重试');
        const result = await jobApi.saveCalendar(calendar.id, {
          expectedVersion: calendar.version,
          name: trimmedName,
          timezone,
          enabled: draft.enabled,
          ...(description !== undefined ? { description } : {}),
          weekdayRule,
        });
        if (!result.data) throw new Error('保存响应缺失');
        return result.data;
      }
      const result = await jobApi.createCalendar({
        name: trimmedName,
        timezone,
        ...(description !== undefined ? { description } : {}),
        weekdayRule,
      });
      if (!result.data) throw new Error('创建响应缺失');
      return result.data;
    },
    onSuccess: () => {
      onSaved();
      onClose();
    },
  });

  const toggleWeekday = (value: number) => {
    setDraft({
      ...draft,
      weekdays: draft.weekdays.includes(value)
        ? draft.weekdays.filter((item) => item !== value)
        : [...draft.weekdays, value],
    });
  };

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="max-w-xl">
        <DialogHeader>
          <DialogTitle>{editing ? '编辑日历' : '新建日历'}</DialogTitle>
        </DialogHeader>
        {editing ? (
          <p className="text-muted-foreground text-xs">
            若日历已被其他管理员修改，保存会保留草稿并提示重新核对。
          </p>
        ) : null}
        <div className="space-y-3">
          <label className="block space-y-1 text-sm">
            名称
            <Input
              value={draft.name}
              onChange={(event) => setDraft({ ...draft, name: event.target.value })}
              placeholder="例如：中国大陆工作日历"
            />
          </label>
          <label className="block space-y-1 text-sm">
            时区（IANA）
            <Input
              value={draft.timezone}
              onChange={(event) => setDraft({ ...draft, timezone: event.target.value })}
              placeholder="Asia/Shanghai"
            />
          </label>
          <label className="block space-y-1 text-sm">
            说明
            <Input
              value={draft.description}
              onChange={(event) => setDraft({ ...draft, description: event.target.value })}
              placeholder="可空"
            />
          </label>
          <fieldset className="space-y-2">
            <legend className="text-sm">排除的星期</legend>
            <p className="text-muted-foreground text-xs">
              勾选的星期默认不执行；不勾选则每天允许。指定日期的放行例外可覆盖星期排除。
            </p>
            <div className="flex flex-wrap gap-3">
              {WEEKDAYS.map((day) => (
                <label key={day.value} className="flex items-center gap-1 text-sm">
                  <input
                    type="checkbox"
                    checked={draft.weekdays.includes(day.value)}
                    onChange={() => toggleWeekday(day.value)}
                  />
                  周{day.label}
                </label>
              ))}
            </div>
          </fieldset>
          {editing ? (
            <label className="block space-y-1 text-sm">
              启用状态
              <SearchableNativeSelect
                className={selectClass}
                value={draft.enabled ? 'true' : 'false'}
                onChange={(event) => setDraft({ ...draft, enabled: event.target.value === 'true' })}
              >
                <option value="true">启用</option>
                <option value="false">停用</option>
              </SearchableNativeSelect>
            </label>
          ) : null}
          <div className="border-border flex flex-wrap items-center justify-end gap-3 border-t pt-4">
            {save.error ? (
              <span role="alert" className="text-destructive mr-auto text-sm">
                {save.error}
              </span>
            ) : null}
            <Button variant="outline" onClick={onClose} disabled={save.pending}>
              取消
            </Button>
            <Button onClick={() => save.submit()} disabled={save.pending}>
              {save.pending ? '保存中…' : editing ? '保存日历' : '创建日历'}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

type CalendarPreviewSnapshot = {
  epoch: number;
  request: { dates: string[]; action: 'ALLOW' | 'DENY' };
  result: JobCalendarDatesPreview;
};

function ExceptionsDialog({
  calendar,
  onClose,
  onSaved,
}: {
  calendar: JobCalendar;
  onClose: () => void;
  onSaved: () => void;
}) {
  const [datesText, setDatesText] = useState('');
  const [action, setAction] = useState('DENY');
  const [reason, setReason] = useState('');
  const previewEpoch = useRef(0);
  const [preview, setPreview] = useState<CalendarPreviewSnapshot | null>(null);
  const invalidatePreview = () => {
    previewEpoch.current += 1;
    setPreview(null);
  };
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_calendar_date_action']), []));
  const actionOptions = dicts.data?.job_calendar_date_action ?? [
    { value: 'DENY', label: 'DENY' },
    { value: 'ALLOW', label: 'ALLOW' },
  ];

  const parseDates = (): { dates: string[]; error: string } => {
    const dates: string[] = [];
    for (const raw of datesText.split(/[\s,;，；]+/)) {
      const value = raw.trim();
      if (!value) continue;
      if (!DATE_PATTERN.test(value))
        return { dates: [], error: '日期格式应为 YYYY-MM-DD：' + value };
      dates.push(value);
    }
    if (dates.length === 0) return { dates: [], error: '请至少填写一个日期' };
    if (dates.length > 3660) return { dates: [], error: '单次导入最多 3660 个日期' };
    return { dates, error: '' };
  };

  const previewCmd = useJobCommand<CalendarPreviewSnapshot | null, []>({
    action: 'other',
    run: async (_requestId, signal) => {
      const { dates, error } = parseDates();
      if (error) throw new Error(error);
      const epoch = previewEpoch.current;
      const request = {
        dates,
        action: action === 'ALLOW' ? ('ALLOW' as const) : ('DENY' as const),
      };
      try {
        const { data } = await jobApi.previewCalendarDates(calendar.id, request, { signal });
        if (epoch !== previewEpoch.current || signal.aborted) return null;
        if (
          !data ||
          !Number.isInteger(data.version) ||
          data.version < 1 ||
          !/^[0-9a-f]{64}$/.test(data.contentHash) ||
          !Array.isArray(data.duplicates) ||
          !data.duplicates.every((date) => typeof date === 'string') ||
          !Array.isArray(data.changes)
        ) {
          throw new Error('日期预览响应缺失，请重新预览');
        }
        return { epoch, request, result: data };
      } catch (failure) {
        if (epoch !== previewEpoch.current || signal.aborted) return null;
        throw failure;
      }
    },
    onSuccess: (result) => {
      if (result && result.epoch === previewEpoch.current) setPreview(result);
    },
  });
  const importCmd = useJobCommand<JobCalendar, []>({
    action: 'update',
    freezeIntent: true,
    run: async (_requestId, signal) => {
      if (!preview || preview.epoch !== previewEpoch.current) {
        throw Object.assign(new Error('请先预览当前日期列表'), { errorCode: 'COMMON002' });
      }
      if (preview.result.duplicates.length > 0) {
        throw Object.assign(new Error('日期列表存在重复，请修正后重新预览'), {
          errorCode: 'COMMON002',
        });
      }
      const result = await jobApi.importCalendarDates(
        calendar.id,
        {
          expectedVersion: preview.result.version,
          ...preview.request,
          contentHash: preview.result.contentHash,
          ...(reason.trim() ? { reason: reason.trim() } : {}),
        },
        { signal },
      );
      if (!result.data) throw new Error('导入响应缺失');
      return result.data;
    },
    onSuccess: () => {
      invalidatePreview();
      setDatesText('');
      setReason('');
      onSaved();
    },
  });

  const exceptions = calendar.dateExceptions ?? [];

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="max-w-2xl">
        <DialogHeader>
          <DialogTitle>日期例外 — {calendar.name}</DialogTitle>
        </DialogHeader>
        <p className="text-muted-foreground text-xs">
          排除日期会跳过当天候选；放行日期仍需满足触发规则。先预览再整批导入，修改动作或日期后须重新预览。
        </p>
        <div className="space-y-3">
          <div className="grid gap-3 sm:grid-cols-2">
            <label className="space-y-1 text-sm">
              动作
              <SearchableNativeSelect
                className={selectClass}
                value={action}
                disabled={importCmd.pending || importCmd.retained}
                onChange={(event) => {
                  setAction(event.target.value);
                  invalidatePreview();
                }}
              >
                {actionOptions.map((option) => (
                  <option key={option.value} value={option.value}>
                    {option.label}
                  </option>
                ))}
              </SearchableNativeSelect>
            </label>
            <label className="space-y-1 text-sm">
              原因（可选）
              <Input
                value={reason}
                maxLength={1000}
                disabled={importCmd.pending || importCmd.retained}
                onChange={(event) => setReason(event.target.value)}
                placeholder="例如：国庆节"
              />
            </label>
          </div>
          <label className="block space-y-1 text-sm">
            日期列表（每行一个，YYYY-MM-DD，最多 3660 个）
            <Textarea
              rows={5}
              value={datesText}
              disabled={importCmd.pending || importCmd.retained}
              onChange={(event) => {
                setDatesText(event.target.value);
                invalidatePreview();
              }}
              placeholder={'2027-01-01\n2027-02-17'}
            />
          </label>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              onClick={() => previewCmd.submit()}
              disabled={previewCmd.pending || importCmd.pending || importCmd.retained}
            >
              {previewCmd.pending ? '预览中…' : '预览影响'}
            </Button>
            <Button
              onClick={() => importCmd.submit()}
              disabled={
                importCmd.pending ||
                previewCmd.pending ||
                !preview ||
                preview.result.duplicates.length > 0
              }
            >
              {importCmd.pending ? '导入中…' : importCmd.retained ? '重试同一导入' : '确认导入'}
            </Button>
            {previewCmd.error || importCmd.error ? (
              <span className="text-destructive text-sm">
                {previewCmd.error || importCmd.error}
              </span>
            ) : null}
          </div>
          {importCmd.retained ? (
            <p className="text-muted-foreground text-sm" role="status">
              上次导入结果尚未确认；重试会提交原日期列表和原因。
            </p>
          ) : null}
          {preview ? (
            <div className="rounded-lg border p-3">
              <p className="mb-2 text-sm font-medium">预览结果</p>
              {preview.result.duplicates.length > 0 ? (
                <p className="text-destructive text-sm" role="alert">
                  存在重复日期：{preview.result.duplicates.join('、')}，请修正后重新预览。
                </p>
              ) : null}
              <p className="text-muted-foreground mb-2 text-sm">
                共 {preview.result.changes.length} 个日期
              </p>
              <ul className="max-h-60 space-y-2 overflow-auto text-sm" aria-label="日期变更预览">
                {preview.result.changes.map((change) => (
                  <li key={change.date} className="flex flex-wrap items-center gap-2">
                    <span className="font-mono">{change.date}</span>
                    {change.previousAction ? (
                      <JobEnum
                        value={change.previousAction}
                        options={dicts.data?.job_calendar_date_action}
                      />
                    ) : (
                      <span className="text-muted-foreground">未设置例外</span>
                    )}
                    <span aria-label="变更为">→</span>
                    <JobEnum value={change.action} options={dicts.data?.job_calendar_date_action} />
                  </li>
                ))}
              </ul>
            </div>
          ) : null}
          <div className="rounded-lg border p-3">
            <p className="mb-2 text-sm font-medium">已登记例外（{exceptions.length}）</p>
            {exceptions.length === 0 ? (
              <p className="text-muted-foreground text-sm">暂无日期例外。</p>
            ) : (
              <ul className="max-h-40 space-y-1 overflow-auto text-sm">
                {exceptions.map((item) => (
                  <li key={item.date} className="flex items-center gap-2">
                    <span className="font-mono">{item.date}</span>
                    <JobEnum value={item.action} options={dicts.data?.job_calendar_date_action} />
                    {item.reason ? (
                      <span className="text-muted-foreground">{item.reason}</span>
                    ) : null}
                  </li>
                ))}
              </ul>
            )}
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

function CancelDialog({
  calendar,
  onClose,
  onDone,
}: {
  calendar: JobCalendar;
  onClose: () => void;
  onDone: () => void;
}) {
  const [previewData, setPreviewData] = useState<JobCalendarCancelPreview | null>(null);
  const [receipt, setReceipt] = useState<{ cancelled: number; skipped: number } | null>(null);
  const previewCmd = useJobCommand<JobCalendarCancelPreview, []>({
    action: 'other',
    run: async (_requestId, signal) => {
      const result = await jobApi.previewCalendarCancel(calendar.id, { signal });
      if (!result.data) throw new Error('取消预览响应缺失');
      return result.data;
    },
    onSuccess: (data) => setPreviewData(data),
  });
  const cancelCmd = useJobCommand<
    Awaited<ReturnType<typeof jobApi.cancelCalendarExecutions>>,
    [string]
  >({
    action: 'other',
    freezeIntent: true,
    run: async (requestId, signal, reason) => {
      if (!previewData) throw new Error('请先预览受影响执行');
      try {
        return await jobApi.cancelCalendarExecutions(
          calendar.id,
          {
            requestId,
            calendarVersion: previewData.calendarVersion,
            contentHash: previewData.contentHash,
            ...(reason ? { reason } : {}),
          },
          { signal },
        );
      } catch (failure) {
        if (
          !signal.aborted &&
          failure instanceof Error &&
          'errorCode' in failure &&
          (failure.errorCode === 'JOB_VERSION_CONFLICT' ||
            failure.errorCode === 'JOB_REQUEST_ID_CONFLICT')
        ) {
          setPreviewData(null);
        }
        throw failure;
      }
    },
    onSuccess: (result) => {
      setReceipt(result.data);
      setPreviewData(null);
      onDone();
    },
  });
  const busy = previewCmd.pending || cancelCmd.pending;
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open && !busy) onClose();
      }}
    >
      <DialogContent className="max-w-xl">
        <DialogHeader>
          <DialogTitle>取消该日历的未来执行</DialogTitle>
        </DialogHeader>
        <p className="text-muted-foreground text-sm">
          先核对预览再确认取消；日历或受影响执行发生变化时，需重新预览。运行中的执行会等待停止确认。
        </p>
        <Button
          variant="outline"
          disabled={busy || cancelCmd.retained}
          onClick={async () => {
            setPreviewData(null);
            setReceipt(null);
            await previewCmd.submit();
          }}
        >
          {previewCmd.pending ? '预览中…' : '预览受影响执行'}
        </Button>
        {previewCmd.error || cancelCmd.error ? (
          <p role="alert" className="text-destructive text-sm">
            {previewCmd.error || cancelCmd.error} 请核对后重试；版本冲突请重新预览。
          </p>
        ) : null}
        {previewData ? (
          <div className="space-y-2 rounded-lg border p-3">
            <p className="text-sm">
              将影响 {previewData.total} 项执行
              {previewData.truncated ? '（仅展示前 100 项，确认作用于全部预览范围）' : ''}
            </p>
            <ul className="max-h-52 space-y-1 overflow-auto text-sm">
              {previewData.affected.map((item) => (
                <li key={String(item.executionId)}>
                  执行 {item.executionId} · 任务 {item.definitionId} · {item.state} ·{' '}
                  {item.businessDate ?? '—'} · {item.scheduledFor}
                </li>
              ))}
            </ul>
          </div>
        ) : null}
        <JobConfirmAction
          label="确认取消"
          title="取消预览范围内的执行"
          description="确认后取消本次预览范围内的执行，运行中的执行等待停止确认。"
          confirmLabel="取消执行"
          danger
          disabled={busy || (!cancelCmd.retained && (!previewData || previewData.total === 0))}
          retained={cancelCmd.retained}
          errorMessage={cancelCmd.error}
          onConfirm={cancelCmd.submit}
        />
        {receipt ? (
          <p role="status" className="text-sm">
            已请求取消 {receipt.cancelled} 项，跳过 {receipt.skipped} 项。
          </p>
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

type DialogTarget =
  | { kind: 'create' }
  | { kind: 'edit'; calendar: JobCalendar }
  | { kind: 'exceptions'; calendar: JobCalendar }
  | { kind: 'cancel'; calendar: JobCalendar };

function CalendarRowActions({
  calendar,
  onOpen,
}: {
  calendar: JobCalendar;
  onOpen: (target: DialogTarget) => void;
}) {
  return (
    <div className="flex items-center justify-end gap-0.5">
      <ActionIcon
        label="编辑"
        icon={<Pencil className="size-4" />}
        onClick={() => onOpen({ kind: 'edit', calendar })}
      />
      <ActionIcon
        label="日期例外"
        icon={<CalendarDays className="size-4" />}
        onClick={() => onOpen({ kind: 'exceptions', calendar })}
      />
      <ActionIcon
        label="取消未来执行"
        icon={<Ban className="size-4" />}
        destructive
        onClick={() => onOpen({ kind: 'cancel', calendar })}
      />
    </div>
  );
}

export function CalendarManager() {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [dialog, setDialog] = useState<DialogTarget | null>(null);
  const rows = useJobRead(
    useCallback(
      async (signal) => requireJobPage((await jobApi.calendars(page, { signal })).data),
      [page],
    ),
  );
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['enable_status']), []));
  const closeDialog = () => setDialog(null);
  const reload = () => rows.reload();
  return (
    <div className="space-y-4">
      <JobToolbar
        title="日历规则"
        description="设置不执行任务的星期和日期，再关联到执行计划。"
        actions={
          <div className="flex gap-2">
            <Button variant="ghost" onClick={reload} disabled={rows.loading}>
              刷新
            </Button>
            {rows.data?.total !== 0 ? (
              <Button onClick={() => setDialog({ kind: 'create' })}>新建日历</Button>
            ) : null}
          </div>
        }
      />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable<JobCalendar>
        rowKey="id"
        dataSource={rows.data?.records}
        loading={rows.loading}
        error={rows.error}
        onRetry={reload}
        emptyText="还没有日历规则"
        emptyHint="需要跳过周末或节假日时，创建一份日历即可复用。"
        emptyAction={<Button onClick={() => setDialog({ kind: 'create' })}>新建日历</Button>}
        columns={[
          { title: '名称', dataIndex: 'name' },
          { title: '时区', dataIndex: 'timezone' },
          {
            title: '状态',
            render: (_, row) => <JobEnum value={row.enabled} options={dicts.data?.enable_status} />,
          },
          { title: '版本', dataIndex: 'version' },
          { title: '说明', dataIndex: 'description' },
          {
            title: '操作',
            render: (_, row) => <CalendarRowActions calendar={row} onOpen={setDialog} />,
          },
        ]}
        pagination={{
          current: page.pageNum,
          pageSize: page.pageSize,
          total: rows.data?.total ?? 0,
          onChange: (pageNum, pageSize) => setPage({ pageNum, pageSize }),
        }}
      />
      {dialog?.kind === 'create' ? (
        <CalendarEditDialog calendar={null} onClose={closeDialog} onSaved={reload} />
      ) : null}
      {dialog?.kind === 'edit' ? (
        <CalendarEditDialog
          key={dialog.calendar.id}
          calendar={dialog.calendar}
          onClose={closeDialog}
          onSaved={reload}
        />
      ) : null}
      {dialog?.kind === 'exceptions' ? (
        <ExceptionsDialog
          key={dialog.calendar.id}
          calendar={dialog.calendar}
          onClose={closeDialog}
          onSaved={reload}
        />
      ) : null}
      {dialog?.kind === 'cancel' ? (
        <CancelDialog
          key={dialog.calendar.id}
          calendar={dialog.calendar}
          onClose={closeDialog}
          onDone={reload}
        />
      ) : null}
    </div>
  );
}
