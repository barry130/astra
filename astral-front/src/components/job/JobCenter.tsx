'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useState } from 'react';
import { useRouter, useSearchParams } from 'next/navigation';
import dynamic from 'next/dynamic';
import { Eye, Settings2 } from 'lucide-react';
import { usePerm } from '@/lib/perm';
import { fetchDictOptions } from '@/api/dict';
import {
  jobApi,
  newRequestId,
  requireJobPage,
  type JobDefinition,
  type JobExecution,
  type JobId,
} from '@/api/job';
import { PageHeader } from '@/components/page-header';
import { ActionIcon } from '@/components/action-icon';
import { InfoList, InfoRow } from '@/components/info-list';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { JobEnum, JobReadAction, JobReadTable, useJobRead } from './JobReadTable';
import { ExecutionDetail } from './ExecutionDetail';
import { JobEditDialog } from './JobEditDialog';
import { JobConfirmAction } from './JobConfirmAction';
import { JobSettingsPanel } from './JobSettingsPanel';
import { JobMonitorPanel } from './JobMonitorPanel';
import { CalendarManager } from './CalendarManager';
import { JobToolbar } from './JobToolbar';
import { TaskMoreActions } from './TaskMoreActions';
import { handlerName, scheduleSummary, scheduleTime, taskName } from './job-presentation';

const CheckinManagement = dynamic(() => import('@/components/checkin/CheckinManagement'), {
  loading: () => <AdminLoadingNotice label="正在加载网站配置…" />,
});

const DICTIONARIES = [
  'job_definition_status',
  'job_execution_state',
  'job_trigger_type',
  'job_trigger_status',
  'job_concurrency_policy',
  'job_node_state',
  'enable_status',
];
const selectClass =
  'border-input bg-background block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

export default function JobCenter() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const hasPerm = usePerm();
  const canReadSettings = hasPerm('admin:job:config:view');
  const canCreateSystem =
    hasPerm('admin:job:definition:edit') && hasPerm('admin:job:definition:view');
  const canReadSites = hasPerm('admin:checkin:site:view');
  const sections = [
    { value: 'definitions', label: '任务列表', visible: hasPerm('admin:job:definition:view') },
    { value: 'sites', label: '网站与账号', visible: canReadSites },
    { value: 'executions', label: '执行记录', visible: hasPerm('admin:job:execution:view') },
    { value: 'calendars', label: '排除日期', visible: hasPerm('admin:job:calendar:view') },
    { value: 'monitor', label: '运行监控', visible: hasPerm('admin:job:monitor:view') },
    { value: 'settings', label: '调度设置', visible: canReadSettings },
  ].filter((section) => section.visible);
  const requestedTab = searchParams.get('tab');
  const tab =
    sections.find((section) => section.value === requestedTab)?.value ?? sections[0]?.value;
  const [creating, setCreating] = useState<'choose' | 'system' | null>(null);
  const [definitionsRevision, setDefinitionsRevision] = useState(0);
  const settings = useJobRead(
    useCallback(
      async (signal) => {
        if (!canReadSettings) return null;
        const result = await jobApi.settings({ signal });
        if (!result.data) throw new Error('调度状态读取失败');
        return result.data;
      },
      [canReadSettings],
    ),
  );
  const dispatcherEnabled = settings.data?.engine?.dispatcherEnabled;
  const selectTab = (next: string) => {
    router.replace(`/dashboard/job?tab=${next}`, { scroll: false });
    settings.reload();
  };
  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <PageHeader
        className="shrink-0"
        title="定时任务"
        description="统一管理网站任务与系统任务的执行计划。"
        actions={
          canCreateSystem || canReadSites ? (
            <Button onClick={() => setCreating('choose')}>新建任务</Button>
          ) : null
        }
      />
      {canReadSettings ? (
        <>
          <div className="bg-muted/40 flex shrink-0 flex-wrap items-center justify-between gap-x-4 gap-y-1 rounded-lg px-3 py-1.5">
            <div className="flex min-w-0 items-center gap-2">
              <span
                className={`size-1.5 shrink-0 rounded-full ${settings.error ? 'bg-destructive' : dispatcherEnabled === true ? 'bg-primary' : 'bg-muted-foreground'}`}
                aria-hidden
              />
              <span className="text-xs font-medium">
                {dispatcherEnabled === true
                  ? '自动调度已开启'
                  : dispatcherEnabled === false
                    ? '自动调度未开启'
                    : settings.error
                      ? '调度状态读取失败'
                      : '正在读取调度状态'}
              </span>
              {dispatcherEnabled !== undefined ? (
                <span className="text-muted-foreground hidden text-xs sm:inline">
                  {dispatcherEnabled
                    ? '· 已启用任务将按计划运行'
                    : '· 任务排队中，配置完成后可开启'}
                </span>
              ) : null}
            </div>
            <Button
              variant="ghost"
              size="sm"
              className="h-7 text-xs"
              onClick={() => selectTab('settings')}
            >
              调度设置
            </Button>
          </div>
          <AdminLoadNotice
            error={settings.error}
            hasData={Boolean(settings.data)}
            onRetry={settings.reload}
          />
        </>
      ) : null}
      <Tabs value={tab} onValueChange={selectTab} className="gap-3 md:min-h-0 md:flex-1">
        <TabsList aria-label="定时任务分区" className="shrink-0">
          {sections.map((section) => (
            <TabsTrigger key={section.value} value={section.value}>
              {section.label}
            </TabsTrigger>
          ))}
        </TabsList>
        <TabsContent value="definitions" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          {tab === 'definitions' ? (
            <Definitions
              key={definitionsRevision}
              onCreate={canCreateSystem || canReadSites ? () => setCreating('choose') : undefined}
            />
          ) : null}
        </TabsContent>
        <TabsContent value="sites" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          {tab === 'sites' ? <CheckinManagement /> : null}
        </TabsContent>
        <TabsContent value="executions" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          {tab === 'executions' ? <Executions /> : null}
        </TabsContent>
        <TabsContent value="calendars" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          {tab === 'calendars' ? <Calendars /> : null}
        </TabsContent>
        <TabsContent value="monitor" className="md:min-h-0 md:flex-1 md:overflow-y-auto">
          {tab === 'monitor' ? <JobMonitorPanel nodes={<Nodes />} /> : null}
        </TabsContent>
        <TabsContent value="settings" className="md:min-h-0 md:flex-1 md:overflow-y-auto">
          {tab === 'settings' ? <JobSettingsPanel onSaved={settings.reload} /> : null}
        </TabsContent>
      </Tabs>
      {!sections.length ? (
        <p className="text-muted-foreground text-sm">当前账号没有定时任务或网站配置的查看权限。</p>
      ) : null}
      <Dialog
        open={creating === 'choose'}
        onOpenChange={(open) => {
          if (!open) setCreating(null);
        }}
      >
        <DialogContent className="sm:max-w-xl">
          <DialogHeader>
            <DialogTitle>新建任务</DialogTitle>
            <DialogDescription>先选择要做的事，再配置内容和执行时间。</DialogDescription>
          </DialogHeader>
          <div className="grid gap-3">
            {canReadSites ? (
              <Button
                variant="outline"
                className="h-auto flex-col items-start gap-2 p-4 text-left whitespace-normal"
                onClick={() => {
                  setCreating(null);
                  selectTab('sites');
                }}
              >
                <span className="text-base font-semibold">网站任务</span>
                <span className="text-muted-foreground text-sm leading-relaxed font-normal">
                  配置网站、账号和操作流程，再安排执行时间。
                </span>
              </Button>
            ) : null}
            {canCreateSystem ? (
              <Button
                variant="outline"
                className="h-auto flex-col items-start gap-2 p-4 text-left whitespace-normal"
                onClick={() => setCreating('system')}
              >
                <span className="text-base font-semibold">系统任务</span>
                <span className="text-muted-foreground text-sm leading-relaxed font-normal">
                  定期清理历史数据等系统维护操作。
                </span>
              </Button>
            ) : null}
          </div>
        </DialogContent>
      </Dialog>
      <JobEditDialog
        open={creating === 'system'}
        onClose={() => setCreating(null)}
        definitionId={null}
        onSaved={() => {
          setCreating(null);
          setDefinitionsRevision((revision) => revision + 1);
          selectTab('definitions');
        }}
      />
    </div>
  );
}

function Definitions({ onCreate }: { onCreate?: () => void }) {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [draft, setDraft] = useState({
    ownerNamespace: '',
    status: '',
    handlerType: '',
  });
  const [filters, setFilters] = useState(draft);
  const [selected, setSelected] = useState<JobId | null>(null);
  const [editing, setEditing] = useState<JobId | null>(null);
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const handlers = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.handlers({ signal });
      if (!Array.isArray(result.data)) throw new Error('任务类型读取失败，请重试');
      return result.data;
    }, []),
  );
  const rows = useJobRead(
    useCallback(
      async (signal) => {
        const result = await jobApi.definitions({ ...page, ...filters }, { signal });
        return requireJobPage(result.data);
      },
      [page, filters],
    ),
  );
  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <JobToolbar
        actions={
          <div className="flex gap-2">
            <Button variant="ghost" onClick={rows.reload} disabled={rows.loading}>
              刷新
            </Button>
          </div>
        }
      >
        <form
          className="grid min-w-0 flex-1 grid-cols-2 items-end gap-3 sm:flex sm:flex-wrap"
          onSubmit={(event) => {
            event.preventDefault();
            setPage((value) => ({ ...value, pageNum: 1 }));
            setFilters({ ...draft });
          }}
        >
          <Input
            aria-label="所属模块"
            className="sm:w-40"
            value={draft.ownerNamespace}
            placeholder="所属模块（全部）"
            onChange={(event) => setDraft({ ...draft, ownerNamespace: event.target.value })}
          />
          <SearchableNativeSelect
            aria-label="任务状态"
            className={`${selectClass} sm:w-32`}
            value={draft.status}
            onChange={(event) => setDraft({ ...draft, status: event.target.value })}
          >
            <option value="">全部状态</option>
            {dicts.data?.job_definition_status?.map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </SearchableNativeSelect>
          <SearchableNativeSelect
            aria-label="任务类型"
            className={`${selectClass} sm:w-48`}
            value={draft.handlerType}
            onChange={(event) => setDraft({ ...draft, handlerType: event.target.value })}
          >
            <option value="">全部类型</option>
            {handlers.data?.map((handler) => (
              <option key={handler.handlerType} value={handler.handlerType}>
                {handlerName(handler.handlerType, handler.displayName)}
              </option>
            ))}
          </SearchableNativeSelect>
          <Button type="submit" variant="outline" className="justify-self-start">
            查询
          </Button>
        </form>
      </JobToolbar>
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <AdminLoadNotice
        error={handlers.error}
        hasData={Boolean(handlers.data)}
        onRetry={handlers.reload}
      />
      <JobReadTable<JobDefinition>
        rowKey="id"
        className="max-sm:[&_col:nth-child(2)]:hidden max-sm:[&_th:nth-child(2)]:hidden"
        dataSource={rows.data?.records}
        loading={rows.loading}
        error={rows.error}
        onRetry={rows.reload}
        emptyText={Object.values(filters).some(Boolean) ? '没有匹配的任务' : '创建你的第一个任务'}
        emptyHint={
          Object.values(filters).some(Boolean)
            ? '试试其他筛选条件。'
            : '选择要执行的操作，再安排执行时间。'
        }
        emptyAction={
          onCreate && !Object.values(filters).some(Boolean) ? (
            <Button onClick={onCreate}>创建任务</Button>
          ) : null
        }
        columns={[
          {
            title: '任务',
            dataIndex: 'name',
            className: 'whitespace-normal',
            render: (_, row) => (
              <div className="min-w-0">
                <button
                  className="text-primary focus-visible:outline-ring text-left font-medium break-words hover:underline focus-visible:outline-2"
                  onClick={() => setSelected(row.id)}
                >
                  {taskName(row)}
                </button>
                <p className="text-muted-foreground mt-1 text-xs">{handlerName(row.handlerType)}</p>
                <div className="mt-2 sm:hidden">
                  <JobEnum value={row.status} options={dicts.data?.job_definition_status} />
                </div>
              </div>
            ),
          },
          {
            title: '状态',
            className: 'hidden sm:table-cell',
            render: (_, row) => (
              <JobEnum value={row.status} options={dicts.data?.job_definition_status} />
            ),
          },
          {
            title: '操作',
            render: (_, row) => (
              <div className="flex items-center justify-end gap-1 whitespace-nowrap">
                <ActionIcon
                  label="配置"
                  icon={<Settings2 className="size-4" />}
                  onClick={() => setEditing(row.id)}
                  disabled={row.status === 'ARCHIVED'}
                />
                <TaskMoreActions label={taskName(row)}>
                  <JobReadAction onClick={() => setSelected(row.id)}>查看计划与结果</JobReadAction>
                  {row.status === 'ACTIVE' ? (
                    <JobConfirmAction
                      label="执行"
                      title="手动执行一次"
                      description="将任务加入执行队列。自动调度关闭时会等待，请在执行记录中查看最终结果。"
                      confirmLabel="执行"
                      onConfirm={async (reason) => {
                        await jobApi.dispatch(row.id, {
                          expectedVersion: row.version,
                          requestId: newRequestId(),
                          reason: (reason ?? '').trim() || '手动触发',
                        });
                        return true;
                      }}
                    />
                  ) : null}
                  {row.status === 'ACTIVE' ? (
                    <JobConfirmAction
                      label="暂停"
                      title="暂停任务"
                      description="暂停后不再生成新的执行计划，正在进行的任务会继续完成。"
                      confirmLabel="暂停"
                      onConfirm={async (reason) => {
                        await jobApi.definitionAction(row.id, 'pause', {
                          expectedVersion: row.version,
                          ...(reason ? { reason } : {}),
                        });
                        rows.reload();
                        return true;
                      }}
                    />
                  ) : null}
                  {row.status === 'PAUSED' || row.status === 'DRAFT' ? (
                    <JobConfirmAction
                      label={row.status === 'DRAFT' ? '启用' : '恢复'}
                      title={row.status === 'DRAFT' ? '启用任务' : '恢复任务'}
                      description="任务将按已保存的执行计划运行。请确认自动调度已开启；没有执行计划的任务仍需手动执行。"
                      confirmLabel={row.status === 'DRAFT' ? '启用' : '恢复'}
                      onConfirm={async (reason) => {
                        await jobApi.definitionAction(
                          row.id,
                          row.status === 'DRAFT' ? 'enable' : 'resume',
                          {
                            expectedVersion: row.version,
                            ...(reason ? { reason } : {}),
                          },
                        );
                        rows.reload();
                        return true;
                      }}
                    />
                  ) : null}
                  {row.status !== 'ARCHIVED' ? (
                    <JobConfirmAction
                      label="归档"
                      title="归档任务"
                      description="归档后不能再运行。请先暂停任务，并等待正在进行和排队中的执行全部结束。"
                      confirmLabel="归档"
                      requireReason
                      danger
                      onConfirm={async (reason) => {
                        await jobApi.definitionAction(row.id, 'archive', {
                          expectedVersion: row.version,
                          reason,
                        });
                        rows.reload();
                        return true;
                      }}
                    />
                  ) : null}
                </TaskMoreActions>
              </div>
            ),
          },
        ]}
        pagination={{
          current: page.pageNum,
          pageSize: page.pageSize,
          total: rows.data?.total ?? 0,
          onChange: (pageNum, pageSize) => setPage({ pageNum, pageSize }),
        }}
      />
      <Dialog
        open={selected !== null}
        onOpenChange={(open) => {
          if (!open) setSelected(null);
        }}
      >
        <DialogContent className="max-h-[85dvh] overflow-y-auto sm:max-w-3xl">
          <DialogHeader>
            <DialogTitle>任务配置与计划</DialogTitle>
            <DialogDescription>读取已保存配置，不触发任务执行。</DialogDescription>
          </DialogHeader>
          {selected !== null ? <DefinitionDetail key={String(selected)} id={selected} /> : null}
        </DialogContent>
      </Dialog>
      <JobEditDialog
        open={editing !== null}
        onClose={() => setEditing(null)}
        definitionId={editing}
        onSaved={() => {
          setEditing(null);
          rows.reload();
        }}
      />
    </div>
  );
}

function DefinitionDetail({ id }: { id: JobId }) {
  const details = useJobRead(
    useCallback(
      async (signal) => {
        const [definition, triggers, recent] = await Promise.all([
          jobApi.definition(id, { signal }),
          jobApi.triggers(id, { signal }),
          jobApi.executions({ pageNum: 1, pageSize: 1, definitionId: id }, { signal }),
        ]);
        if (!definition.data || !Array.isArray(triggers.data)) throw new Error('任务详情响应缺失');
        return {
          definition: definition.data,
          triggers: triggers.data,
          recent: requireJobPage(recent.data).records[0],
        };
      },
      [id],
    ),
  );
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  return (
    <div className="space-y-4">
      <AdminLoadNotice
        error={details.error}
        hasData={Boolean(details.data)}
        onRetry={details.reload}
      />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {details.data ? (
        <>
          <InfoList>
            <InfoRow label="任务">{taskName(details.data.definition)}</InfoRow>
            <InfoRow label="任务类型">{handlerName(details.data.definition.handlerType)}</InfoRow>
            <InfoRow label="最近结果">
              {details.data.recent ? (
                <JobEnum
                  value={details.data.recent?.state}
                  options={dicts.data?.job_execution_state}
                />
              ) : (
                '尚未执行'
              )}
            </InfoRow>
          </InfoList>
          <div className="border-border divide-border divide-y rounded-lg border">
            {details.data.triggers.length ? (
              details.data.triggers.map((trigger) => (
                <div key={trigger.id} className="space-y-2 p-4">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <p className="font-medium">{trigger.name}</p>
                    <JobEnum value={trigger.status} options={dicts.data?.job_trigger_status} />
                  </div>
                  <p className="text-sm">{scheduleSummary(trigger)}</p>
                  <p className="text-muted-foreground text-xs">
                    下次计划：{scheduleTime(trigger.nextFireAt, trigger.timezone)} ·{' '}
                    {trigger.timezone}
                  </p>
                </div>
              ))
            ) : (
              <p className="text-muted-foreground p-4 text-sm">
                尚未安排执行时间，可在“配置”中添加计划。
              </p>
            )}
          </div>
          <details className="border-border rounded-lg border p-3 text-sm">
            <summary className="cursor-pointer">查看技术配置</summary>
            <div className="mt-3">
              <InfoList>
                <InfoRow label="业务编码">{details.data.definition.jobCode}</InfoRow>
                <InfoRow label="并发策略">
                  <JobEnum
                    value={details.data.definition.concurrencyPolicy}
                    options={dicts.data?.job_concurrency_policy}
                  />
                </InfoRow>
                <InfoRow label="最大并行数">{details.data.definition.maxParallel}</InfoRow>
              </InfoList>
              {details.data.triggers.map((trigger) => (
                <p key={trigger.id} className="text-muted-foreground mt-2 break-all">
                  {trigger.name} · {trigger.expression || trigger.type} · 随机延迟{' '}
                  {trigger.jitterSeconds} 秒
                </p>
              ))}
            </div>
          </details>
        </>
      ) : details.loading ? (
        <p role="status">正在读取任务详情…</p>
      ) : null}
    </div>
  );
}

export function Executions({ definitionId }: { definitionId?: JobId }) {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [state, setState] = useState('');
  const [selected, setSelected] = useState<JobId | null>(null);
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_execution_state']), []));
  const rows = useJobRead(
    useCallback(
      async (signal) =>
        requireJobPage(
          (await jobApi.executions({ ...page, definitionId, state }, { signal })).data,
        ),
      [page, definitionId, state],
    ),
  );
  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <JobToolbar
        actions={
          <Button variant="ghost" onClick={rows.reload} disabled={rows.loading}>
            刷新
          </Button>
        }
      >
        <SearchableNativeSelect
          aria-label="执行状态"
          className={`${selectClass} w-44 max-w-full`}
          value={state}
          onChange={(event) => {
            setState(event.target.value);
            setPage((value) => ({ ...value, pageNum: 1 }));
          }}
        >
          <option value="">全部执行状态</option>
          {dicts.data?.job_execution_state?.map((option) => (
            <option key={option.value} value={option.value}>
              {option.label}
            </option>
          ))}
        </SearchableNativeSelect>
      </JobToolbar>
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable<JobExecution>
        rowKey="id"
        dataSource={rows.data?.records}
        loading={rows.loading}
        error={rows.error}
        onRetry={rows.reload}
        emptyText={state ? '没有匹配的执行记录' : '还没有执行记录'}
        emptyHint={state ? '试试其他执行状态。' : '任务运行后，可在这里查看进度与结果。'}
        columns={[
          { title: '执行 ID', dataIndex: 'id' },
          { title: '任务 ID', dataIndex: 'definitionId' },
          {
            title: '状态',
            render: (_, row) => (
              <div className="space-y-1">
                <JobEnum value={row.state} options={dicts.data?.job_execution_state} />
                {row.state === 'UNKNOWN' ? (
                  <p className="text-destructive text-xs">待核验，勿重复执行</p>
                ) : null}
              </div>
            ),
          },
          { title: '业务日期', dataIndex: 'businessDate' },
          { title: '计划时刻', render: (_, row) => scheduleTime(row.scheduledFor) },
          { title: '尝试次数', dataIndex: 'attemptCount', align: 'right' },
          {
            title: '有效优先级',
            dataIndex: 'effectivePriority',
            align: 'right',
          },
          {
            title: '操作',
            render: (_, row) => (
              <ActionIcon
                label="执行详情"
                icon={<Eye className="size-4" />}
                onClick={() => setSelected(row.id)}
              />
            ),
          },
        ]}
        pagination={{
          current: page.pageNum,
          pageSize: page.pageSize,
          total: rows.data?.total ?? 0,
          onChange: (pageNum, pageSize) => setPage({ pageNum, pageSize }),
        }}
      />
      <Dialog
        open={selected !== null}
        onOpenChange={(open) => {
          if (!open) setSelected(null);
        }}
      >
        <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-4xl">
          <DialogHeader>
            <DialogTitle>执行详情</DialogTitle>
            <DialogDescription>
              计划、尝试和最终结果分别展示，成功入队不代表业务成功。
            </DialogDescription>
          </DialogHeader>
          {selected !== null ? <ExecutionDetail key={String(selected)} id={selected} /> : null}
        </DialogContent>
      </Dialog>
    </div>
  );
}

function Calendars() {
  return <CalendarManager />;
}

function Nodes() {
  const rows = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.nodes({ signal, silent: true });
      if (!Array.isArray(result.data)) throw new Error('节点响应缺失');
      return result.data;
    }, []),
    true,
  );
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['job_node_state']), []));
  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <div className="flex shrink-0 justify-end">
        <Button variant="outline" onClick={rows.reload}>
          刷新
        </Button>
      </div>
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable
        rowKey="nodeId"
        dataSource={rows.data ?? undefined}
        loading={rows.loading}
        error={rows.error}
        onRetry={rows.reload}
        pagination={false}
        columns={[
          {
            title: '节点',
            render: (_, row) => (
              <div className="min-w-0">
                <p>{row.hostLabel || '执行节点'}</p>
                <p
                  className="text-muted-foreground mt-1 max-w-60 truncate font-mono text-xs"
                  title={row.nodeId}
                >
                  {row.nodeId}
                </p>
              </div>
            ),
          },
          {
            title: '状态',
            render: (_, row) => (
              <JobEnum
                value={row.observedState ?? row.state}
                options={dicts.data?.job_node_state}
              />
            ),
          },
          { title: '最近心跳', render: (_, row) => scheduleTime(row.heartbeatAt) },
          { title: '版本', dataIndex: 'buildVersion' },
        ]}
      />
    </div>
  );
}
