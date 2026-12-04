'use client';

import { useEffect, useState, type ReactNode } from 'react';
import { DataTable } from '@/components/data-table/DataTable';
import type { DataTableProps } from '@/components/data-table/types';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { useAdminLoader } from '@/components/admin/use-admin-task';
import { Button } from '@/components/ui/button';
import { Badge } from '@/components/ui/badge';
import { dictLabel, type DictOption } from '@/api/dict';
import { EmptyState } from '@/components/EmptyState';

/** 复用现有 latest 读取代际；切换查询立即隐藏旧快照，卸载取消在途请求。
 * 轮询等待上一轮完成，可见时 3 秒，隐藏时 30 秒，不产生重叠请求。
 */
export function useJobRead<T>(read: (signal: AbortSignal) => Promise<T>, poll = false) {
  const [revision, setRevision] = useState(0);
  const [snapshot, setSnapshot] = useState<{ read: typeof read; value: T } | null>(null);
  const { run, invalidate, loading, error } = useAdminLoader('读取失败，请检查后端接口后重试');
  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const refresh = async () => {
      await run(
        () => read(controller.signal),
        (value) => setSnapshot({ read, value }),
      );
      if (poll && !controller.signal.aborted) {
        timer = setTimeout(refresh, document.hidden ? 30_000 : 3_000);
      }
    };
    void refresh();
    return () => {
      controller.abort();
      if (timer) clearTimeout(timer);
      invalidate();
    };
  }, [read, revision, poll, run, invalidate]);
  return {
    data: snapshot?.read === read ? snapshot.value : null,
    loading,
    error,
    reload: () => setRevision((value) => value + 1),
  };
}

export interface JobReadTableProps<T extends object> extends DataTableProps<T> {
  error: string;
  onRetry: () => void;
  footer?: ReactNode;
  emptyHint?: ReactNode;
  emptyAction?: ReactNode;
}

/** 任务/签到分区的读取反馈一致，失败绝不显示“空列表”。 */
export function JobReadTable<T extends object>({
  error,
  onRetry,
  dataSource,
  loading,
  footer,
  emptyText = '暂无记录',
  emptyHint,
  emptyAction,
  pagination,
  ...props
}: JobReadTableProps<T>) {
  const hasRows = Boolean(dataSource?.length);
  const busy = typeof loading === 'object' ? loading.spinning : loading;
  const needsPagination =
    pagination && ((pagination.total ?? 0) > 0 || (pagination.current ?? 1) > 1);
  const showEmpty = dataSource !== undefined && !hasRows && !busy && !error && !needsPagination;
  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <AdminLoadNotice error={error} hasData={hasRows} onRetry={onRetry} />
      {!hasRows && !error && (busy || dataSource === undefined) ? <AdminLoadingNotice /> : null}
      {showEmpty ? (
        <div className="border-border bg-card rounded-xl border px-5">
          <EmptyState padding={48} description={emptyText} hint={emptyHint} action={emptyAction} />
        </div>
      ) : null}
      {hasRows || (!error && !busy && needsPagination) ? (
        <DataTable
          {...props}
          dataSource={dataSource}
          loading={loading}
          emptyText={emptyText}
          pagination={
            pagination ? { hideOnSinglePage: (pagination.current ?? 1) <= 1, ...pagination } : false
          }
        />
      ) : null}
      {footer}
    </div>
  );
}

export interface JobEnumProps {
  value: string | number | boolean | null | undefined;
  options?: DictOption[];
}

export function JobEnum({ value, options }: JobEnumProps) {
  const raw = typeof value === 'boolean' ? (value ? '1' : '0') : value;
  return <Badge variant="outline">{dictLabel(options, raw)}</Badge>;
}

export interface JobIntegrationNoticeProps {
  title?: string;
  children?: ReactNode;
}

export function JobIntegrationNotice({ title = '调度说明', children }: JobIntegrationNoticeProps) {
  return (
    <div role="note" className="border-border bg-muted/40 rounded-lg border px-4 py-3 text-sm">
      <p className="font-medium">{title}</p>
      <p className="text-muted-foreground mt-1 leading-relaxed">
        {children ??
          '在“设置”中启用调度器后，已启用的任务与触发器才会按计划运行。手动执行会先进入队列，请在“执行记录”中确认最终结果。'}
      </p>
    </div>
  );
}

export interface JobReadActionProps {
  onClick: () => void;
  disabled?: boolean;
  children: ReactNode;
}

export function JobReadAction({ onClick, disabled, children }: JobReadActionProps) {
  return (
    <Button variant="ghost" size="sm" onClick={onClick} disabled={disabled}>
      {children}
    </Button>
  );
}
