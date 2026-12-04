'use client';

import Link from 'next/link';
import { useCallback, useRef, useState } from 'react';
import {
  Archive,
  Clock3,
  Eye,
  FileDown,
  Globe2,
  History,
  KeyRound,
  Pencil,
  Plus,
  Power,
  PowerOff,
  Radar,
  RefreshCw,
  Server,
  Settings2,
  Trash2,
} from 'lucide-react';
import {
  checkinApi,
  requireCheckinPage,
  type CheckinAccount,
  type CheckinExecutionReceipt,
  type CheckinProxyGroup,
  type CheckinProxyNode,
  type CheckinSite,
  type ProxyGroupProbeResult,
  type ProxyUnhealthyDeleteResult,
} from '@/api/checkin';
import { dictLabel, fetchDictOptions } from '@/api/dict';
import type { JobId } from '@/api/job';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { EmptyState } from '@/components/EmptyState';
import { SectionCard } from '@/components/section-card';
import { FilterBar } from '@/components/filter-bar';
import { InfoList, InfoRow } from '@/components/info-list';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { TablePagination } from '@/components/data-table/TablePagination';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Executions } from '@/components/job/JobCenter';
import { JobEnum, JobReadAction, JobReadTable, useJobRead } from '@/components/job/JobReadTable';
import { JobConfirmAction } from '@/components/job/JobConfirmAction';
import { ActionIcon } from '@/components/action-icon';
import { useJobCommand } from '@/components/job/useJobCommand';
import { SetupSteps } from '@/components/job/SetupSteps';
import { TaskMoreActions } from '@/components/job/TaskMoreActions';
import { JobToolbar } from '@/components/job/JobToolbar';
import {
  AccountEditorDialog,
  CookieImportDialog,
  DeviceCodeDialog,
  SiteEditorDialog,
} from './CheckinEditors';
import { CheckinProviderManagement } from './CheckinProviderManagement';
import { JobTemplatePanel } from './CheckinJobTemplatePanel';
import { CheckinDailySummaryPanel } from './CheckinDailySummaryPanel';
import { CheckinStatisticsPanel } from './CheckinStatisticsPanel';
import { ProxySubscriptionDialog } from './ProxySubscriptionDialog';
import {
  ProxyGroupEditorDialog,
  ProxyNodeEditorDialog,
  WorkflowActions,
  WorkflowEditorDialog,
} from './CheckinWorkflowEditors';

const DICTIONARIES = [
  'enable_status',
  'checkin_auth_type',
  'checkin_session_health',
  'checkin_executor_type',
  'checkin_template_type',
  'checkin_workflow_state',
  'checkin_daily_result_status',
  'checkin_proxy_health_state',
  'checkin_proxy_strategy',
  'checkin_proxy_sticky_scope',
];

export default function CheckinManagement() {
  const [tab, setTab] = useState('sites');
  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <Tabs value={tab} onValueChange={setTab} className="gap-3 md:min-h-0 md:flex-1">
        <div className="shrink-0 overflow-x-auto">
          <TabsList variant="segmented" aria-label="网站配置分区">
            {[
              { value: 'sites', label: '站点列表' },
              { value: 'providers', label: '授权服务' },
              { value: 'proxies', label: '代理池' },
              { value: 'statistics', label: '成果统计' },
            ].map((section) => (
              <TabsTrigger key={section.value} value={section.value}>
                {section.label}
              </TabsTrigger>
            ))}
          </TabsList>
        </div>
        <TabsContent value="sites" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          {tab === 'sites' ? <Sites /> : null}
        </TabsContent>
        <TabsContent value="providers" className="md:min-h-0 md:flex-1 md:overflow-y-auto">
          {tab === 'providers' ? <CheckinProviderManagement /> : null}
        </TabsContent>
        <TabsContent value="proxies" className="md:min-h-0 md:flex-1 md:overflow-y-auto">
          {tab === 'proxies' ? <ProxyPools /> : null}
        </TabsContent>
        <TabsContent value="statistics" className="md:min-h-0 md:flex-1 md:overflow-y-auto">
          {tab === 'statistics' ? (
            <CheckinStatisticsPanel onConfigure={() => setTab('sites')} />
          ) : null}
        </TabsContent>
      </Tabs>
    </div>
  );
}

function Sites() {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [selected, setSelected] = useState<JobId | null>(null);
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<CheckinSite | null>(null);
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const rows = useJobRead(
    useCallback(
      async (signal) => requireCheckinPage((await checkinApi.sites(page, { signal })).data),
      [page],
    ),
  );
  const reloadAndNotice = async () => {
    await rows.reload();
  };
  const showTable = Boolean(rows.data && (rows.data.total > 0 || rows.data.records.length > 0));
  const showEmptyState =
    rows.data?.total === 0 && rows.data.records.length === 0 && !rows.loading && !rows.error;
  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {showEmptyState ? (
        <SectionCard className="py-0 shadow-none">
          <EmptyState
            padding={48}
            ariaLabel="添加第一个站点"
            image={
              <div
                aria-hidden
                className="border-border bg-muted/40 relative mb-2 flex size-18 items-center justify-center rounded-2xl border"
              >
                <Globe2 className="text-muted-foreground size-8" strokeWidth={1.25} />
                <span className="border-card bg-primary text-primary-foreground absolute -right-2 -bottom-1 flex size-8 items-center justify-center rounded-full border-4">
                  <Clock3 className="size-4" />
                </span>
              </div>
            }
            description={
              <h2 className="text-foreground text-lg font-semibold tracking-tight">
                添加第一个站点
              </h2>
            }
            hint={
              <p className="text-muted-foreground mx-auto mt-2 max-w-xs text-sm leading-6">
                从你想自动操作的网站开始，添加后再配置账号、操作流程和执行时间。
              </p>
            }
            action={
              <Button className="mt-2 gap-2 px-5" onClick={() => setCreating(true)}>
                <Plus className="size-4" aria-hidden />
                添加站点
              </Button>
            }
          />
        </SectionCard>
      ) : null}
      {!showTable ? (
        <>
          <AdminLoadNotice error={rows.error} hasData={false} onRetry={rows.reload} />
          {rows.loading ? <AdminLoadingNotice label="正在加载站点…" /> : null}
        </>
      ) : (
        <>
          <div className="flex flex-wrap items-center justify-between gap-3">
            <p className="text-muted-foreground text-sm">共 {rows.data?.total} 个站点</p>
            <div className="flex items-center gap-2">
              <Button variant="ghost" onClick={rows.reload} disabled={rows.loading}>
                <RefreshCw className="size-4" aria-hidden />
                刷新
              </Button>
              <Button onClick={() => setCreating(true)}>
                <Plus className="size-4" aria-hidden />
                添加站点
              </Button>
            </div>
          </div>
          <JobReadTable<CheckinSite>
            rowKey="id"
            dataSource={rows.data?.records}
            loading={rows.loading}
            error={rows.error}
            onRetry={rows.reload}
            emptyText="当前页没有站点，请返回上一页。"
            columns={[
              {
                title: '站点',
                dataIndex: 'name',
                render: (_, row) => (
                  <JobReadAction onClick={() => setSelected(row.id)}>{row.name}</JobReadAction>
                ),
              },
              {
                title: '状态',
                render: (_, row) => (
                  <JobEnum value={row.enabled} options={dicts.data?.enable_status} />
                ),
              },
              {
                title: '模板',
                render: (_, row) => (
                  <JobEnum value={row.templateType} options={dicts.data?.checkin_template_type} />
                ),
              },
              {
                title: '执行器',
                render: (_, row) => (
                  <JobEnum value={row.executorType} options={dicts.data?.checkin_executor_type} />
                ),
              },
              {
                title: '操作',
                width: 124,
                render: (_, row) => (
                  <div className="flex flex-wrap items-center gap-0.5">
                    <ActionIcon
                      label="配置"
                      icon={<Settings2 className="size-4" />}
                      onClick={() => setSelected(row.id)}
                    />
                    <TaskMoreActions label={row.name}>
                      <JobReadAction onClick={() => setEditing(row)}>编辑</JobReadAction>
                      <JobConfirmAction
                        label={row.enabled ? '停用' : '启用'}
                        title={row.enabled ? '停用站点' : '启用站点'}
                        description={
                          '将站点切换为 ' +
                          (row.enabled ? '停用' : '启用') +
                          '。启用前请确认操作流程和账号授权已配置。'
                        }
                        confirmLabel={row.enabled ? '停用' : '启用'}
                        danger={row.enabled}
                        onConfirm={async () => {
                          if (row.version === undefined)
                            throw new Error('站点版本缺失，请刷新后重试');
                          const result = await checkinApi.patchSite(row.id, {
                            expectedVersion: row.version,
                            enabled: !row.enabled,
                          });
                          if (!result.data) throw new Error('切换响应缺失');
                          await reloadAndNotice();
                          return true;
                        }}
                      />
                    </TaskMoreActions>
                    <JobConfirmAction
                      label="归档"
                      icon={<Archive className="size-4" />}
                      title="归档站点"
                      description="归档后站点不可再执行任务；关联账号需先另行处理。"
                      confirmLabel="归档"
                      danger
                      onConfirm={async () => {
                        if (row.version === undefined)
                          throw new Error('站点版本缺失，请刷新后重试');
                        const result = await checkinApi.archiveSite(row.id, {
                          expectedVersion: row.version,
                        });
                        if (!result.data) throw new Error('归档响应缺失');
                        await reloadAndNotice();
                        return true;
                      }}
                    />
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
        </>
      )}
      <Dialog
        open={selected !== null}
        onOpenChange={(open) => {
          if (!open) setSelected(null);
        }}
      >
        <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-5xl">
          <DialogHeader>
            <DialogTitle>站点详情</DialogTitle>
            <DialogDescription>账号会话与任务执行状态分别查看。</DialogDescription>
          </DialogHeader>
          {selected !== null ? (
            <SiteDetail key={String(selected)} id={selected} onChanged={rows.reload} />
          ) : null}
        </DialogContent>
      </Dialog>
      {creating ? (
        <SiteEditorDialog
          site={null}
          onClose={() => setCreating(false)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
      {editing !== null ? (
        <SiteEditorDialog
          site={editing}
          onClose={() => setEditing(null)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
    </div>
  );
}

function SiteDetail({ id, onChanged }: { id: JobId; onChanged: () => void }) {
  const [tab, setTab] = useState('basic');
  const site = useJobRead(
    useCallback(
      async (signal) => {
        const result = await checkinApi.site(id, { signal });
        if (!result.data) throw new Error('站点详情响应缺失');
        return result.data;
      },
      [id],
    ),
  );
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  return (
    <div className="space-y-4">
      <AdminLoadNotice error={site.error} hasData={Boolean(site.data)} onRetry={site.reload} />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {site.data ? (
        <>
          <p className="text-lg font-semibold">{site.data.name}</p>
          <div className="bg-muted/40 rounded-lg p-4">
            <SetupSteps
              steps={[
                {
                  title: '操作流程',
                  description: site.data.publishedWorkflowId
                    ? '已发布，可查看或更新。'
                    : '尚未发布，先定义任务如何操作网站。',
                  onClick: () => setTab('workflows'),
                },
                {
                  title: '账号授权',
                  description: '添加账号并导入登录状态或完成授权。',
                  onClick: () => setTab('accounts'),
                },
                {
                  title: '执行计划',
                  description: '选择时间，再应用到需要执行的账号。',
                  onClick: () => setTab('policies'),
                },
              ]}
            />
          </div>
          <Tabs value={tab} onValueChange={setTab}>
            <div className="overflow-x-auto">
              <TabsList variant="segmented" aria-label="站点详情分区">
                <TabsTrigger value="basic">基本信息</TabsTrigger>
                <TabsTrigger value="accounts">账号</TabsTrigger>
                <TabsTrigger value="workflows">操作流程</TabsTrigger>
                <TabsTrigger value="policies">执行计划</TabsTrigger>
                <TabsTrigger value="executions">运行记录</TabsTrigger>
                <TabsTrigger value="results">成果日历</TabsTrigger>
              </TabsList>
            </div>
            <TabsContent value="basic">
              <InfoList>
                <InfoRow label="站点编码">{site.data.siteCode}</InfoRow>
                <InfoRow label="目标地址">{site.data.baseUrl}</InfoRow>
                <InfoRow label="业务时区">{site.data.businessTimezone}</InfoRow>
                <InfoRow label="业务日切换">{site.data.dayResetAt}</InfoRow>
                <InfoRow label="当前发布工作流">{site.data.publishedWorkflowId ?? '—'}</InfoRow>
                <InfoRow label="状态">
                  <JobEnum value={site.data.enabled} options={dicts.data?.enable_status} />
                </InfoRow>
                <InfoRow label="版本">{site.data.version}</InfoRow>
              </InfoList>
            </TabsContent>
            <TabsContent value="accounts">
              {tab === 'accounts' ? <Accounts siteId={id} /> : null}
            </TabsContent>
            <TabsContent value="workflows">
              {tab === 'workflows' ? (
                <Workflows
                  site={{
                    id: String(id),
                    version: site.data.version,
                    executorType: site.data.executorType,
                  }}
                  disabled={site.loading || Boolean(site.error)}
                  onChanged={() => {
                    site.reload();
                    onChanged();
                  }}
                />
              ) : null}
            </TabsContent>
            <TabsContent value="policies">
              {tab === 'policies' ? (
                <div className="space-y-4">
                  <JobTemplatePanel key={id} siteId={id} />
                  <CheckinDailySummaryPanel siteId={id} />
                </div>
              ) : null}
            </TabsContent>
            <TabsContent value="executions">
              {tab === 'executions' ? <Accounts siteId={id} executionMode /> : null}
            </TabsContent>
            <TabsContent value="results">
              {tab === 'results' ? <DailyResults siteId={id} /> : null}
            </TabsContent>
          </Tabs>
        </>
      ) : site.loading ? (
        <p role="status">正在读取站点…</p>
      ) : null}
    </div>
  );
}

function Accounts({ siteId, executionMode = false }: { siteId: JobId; executionMode?: boolean }) {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [selected, setSelected] = useState<JobId | null>(null);
  const [definitionId, setDefinitionId] = useState<JobId | null>(null);
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<CheckinAccount | null>(null);
  const [cookieAccount, setCookieAccount] = useState<CheckinAccount | null>(null);
  const [deviceAccount, setDeviceAccount] = useState<CheckinAccount | null>(null);
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const rows = useJobRead(
    useCallback(
      async (signal) =>
        requireCheckinPage((await checkinApi.accounts({ ...page, siteId }, { signal })).data),
      [page, siteId],
    ),
  );
  const reloadAndNotice = async () => {
    await rows.reload();
  };
  return (
    <div className="space-y-4">
      <FilterBar
        actions={
          <div className="flex gap-2">
            {!executionMode ? <Button onClick={() => setCreating(true)}>新建账号</Button> : null}
            <Button variant="outline" onClick={rows.reload}>
              刷新账号
            </Button>
          </div>
        }
      >
        <p className="text-muted-foreground text-sm">
          {executionMode
            ? '选择账号查看对应任务的执行历史。'
            : '会话状态来自服务端校验，不展示或回填凭据。'}
        </p>
      </FilterBar>
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable<CheckinAccount>
        rowKey="id"
        dataSource={rows.data?.records}
        loading={rows.loading}
        error={rows.error}
        onRetry={rows.reload}
        emptyText="该站点尚无账号。"
        columns={[
          { title: '标签', dataIndex: 'label' },
          { title: '预期身份', dataIndex: 'expectedSubject' },
          {
            title: '授权方式',
            render: (_, row) => (
              <JobEnum value={row.authType} options={dicts.data?.checkin_auth_type} />
            ),
          },
          {
            title: '会话健康',
            render: (_, row) => (
              <JobEnum value={row.sessionHealth} options={dicts.data?.checkin_session_health} />
            ),
          },
          { title: '最近验证', dataIndex: 'lastVerifiedAt' },
          {
            title: '启用状态',
            render: (_, row) => <JobEnum value={row.enabled} options={dicts.data?.enable_status} />,
          },
          {
            title: '操作',
            width: 210,
            render: (_, row) => (
              <div className="flex flex-wrap items-center gap-0.5">
                <ActionIcon
                  label="详情"
                  icon={<Eye className="size-4" />}
                  onClick={() => setSelected(row.id)}
                />
                {!executionMode ? (
                  <>
                    <ActionIcon
                      label="编辑"
                      icon={<Pencil className="size-4" />}
                      onClick={() => setEditing(row)}
                    />
                    {row.authType === 'COOKIE_IMPORT' ? (
                      <ActionIcon
                        label="Cookie 导入"
                        icon={<FileDown className="size-4" />}
                        onClick={() => setCookieAccount(row)}
                      />
                    ) : null}
                    {row.authType === 'DEVICE_CODE' ? (
                      <ActionIcon
                        label="设备码授权"
                        icon={<KeyRound className="size-4" />}
                        onClick={() => setDeviceAccount(row)}
                      />
                    ) : null}
                    <JobConfirmAction
                      label={row.enabled ? '停用' : '启用'}
                      icon={
                        row.enabled ? <PowerOff className="size-4" /> : <Power className="size-4" />
                      }
                      title={row.enabled ? '停用账号' : '启用账号'}
                      description={
                        '将账号切换为 ' + (row.enabled ? '停用' : '启用') + '；停用后不再参与调度。'
                      }
                      confirmLabel={row.enabled ? '停用' : '启用'}
                      danger={row.enabled}
                      onConfirm={async () => {
                        if (row.version === undefined)
                          throw new Error('账号版本缺失，请刷新后重试');
                        const result = await checkinApi.patchAccount(row.id, {
                          expectedVersion: row.version,
                          enabled: !row.enabled,
                        });
                        if (!result.data) throw new Error('切换响应缺失');
                        await reloadAndNotice();
                        return true;
                      }}
                    />
                    <JobConfirmAction
                      label="归档"
                      icon={<Archive className="size-4" />}
                      title="归档账号"
                      description="归档后账号不再执行；已产生的成果账本保留。"
                      confirmLabel="归档"
                      danger
                      onConfirm={async () => {
                        if (row.version === undefined)
                          throw new Error('账号版本缺失，请刷新后重试');
                        const result = await checkinApi.archiveAccount(row.id, {
                          expectedVersion: row.version,
                        });
                        if (!result.data) throw new Error('归档响应缺失');
                        await reloadAndNotice();
                        return true;
                      }}
                    />
                  </>
                ) : null}
                <ActionIcon
                  label="运行记录"
                  icon={<History className="size-4" />}
                  disabled={row.jobDefinitionId == null}
                  onClick={() => setDefinitionId(row.jobDefinitionId ?? null)}
                />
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
      {selected !== null ? (
        <AccountDetail key={String(selected)} id={selected} onClose={() => setSelected(null)} />
      ) : null}
      {creating ? (
        <AccountEditorDialog
          siteId={String(siteId)}
          account={null}
          onClose={() => setCreating(false)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
      {editing !== null ? (
        <AccountEditorDialog
          siteId={String(siteId)}
          account={editing}
          onClose={() => setEditing(null)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
      {cookieAccount !== null ? (
        <CookieImportDialog
          account={cookieAccount}
          onClose={() => setCookieAccount(null)}
          onDone={() => reloadAndNotice()}
        />
      ) : null}
      {deviceAccount !== null ? (
        <DeviceCodeDialog
          key={deviceAccount.id}
          account={deviceAccount}
          onClose={() => setDeviceAccount(null)}
          onDone={() => reloadAndNotice()}
        />
      ) : null}
      {definitionId !== null ? (
        <SectionCard
          title={`任务 ${definitionId} 的运行记录`}
          actions={
            <Button variant="ghost" size="sm" onClick={() => setDefinitionId(null)}>
              收起
            </Button>
          }
        >
          <Executions key={String(definitionId)} definitionId={definitionId} />
        </SectionCard>
      ) : null}
    </div>
  );
}

function AccountDetail({ id, onClose }: { id: JobId; onClose: () => void }) {
  const details = useJobRead(
    useCallback(
      async (signal) => {
        const result = await checkinApi.account(id, { signal });
        if (!result.data) throw new Error('账号详情响应缺失');
        return result.data;
      },
      [id],
    ),
  );
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const sessionAction = useJobCommand({
    action: 'update',
    run: async (requestId, _signal) => {
      const account = details.data;
      if (!account) throw new Error('账号尚未加载');
      if (account.version === undefined) throw new Error('账号版本缺失，请刷新后重试');
      const result = await checkinApi.validateSession(account.id, {
        requestId,
      });
      if (!result.data) throw new Error('会话校验响应缺失');
      await details.reload();
      return result.data;
    },
  });
  const refreshAction = useJobCommand({
    action: 'update',
    run: async (requestId, _signal) => {
      const account = details.data;
      if (!account) throw new Error('账号尚未加载');
      if (account.version === undefined) throw new Error('账号版本缺失，请刷新后重试');
      const result = await checkinApi.refreshSession(account.id, {
        requestId,
        expectedVersion: account.version,
      });
      if (!result.data) throw new Error('会话刷新响应缺失');
      await details.reload();
      return result.data;
    },
  });
  const revokeAction = useJobCommand<unknown, [string]>({
    action: 'update',
    freezeIntent: true,
    run: async (requestId, signal, reason) => {
      const account = details.data;
      if (!account) throw new Error('账号尚未加载');
      if (account.version === undefined) throw new Error('账号版本缺失，请刷新后重试');
      await checkinApi.revokeSession(
        account.id,
        { expectedVersion: account.version, requestId, reason },
        { signal },
      );
      await details.reload();
      return null;
    },
  });
  const [receipt, setReceipt] = useState<CheckinExecutionReceipt | null>(null);
  const executeAction = useJobCommand({
    action: 'update',
    run: async (requestId, _signal) => {
      const account = details.data;
      if (!account) throw new Error('账号尚未加载');
      if (account.version === undefined) throw new Error('账号版本缺失，请刷新后重试');
      const result = await checkinApi.executeAccount(account.id, {
        requestId,
        expectedVersion: account.version,
      });
      if (!result.data) throw new Error('人工执行响应缺失');
      setReceipt(result.data);
      await details.reload();
      return result.data;
    },
  });
  return (
    <SectionCard
      title="无秘密账号详情"
      actions={
        <Button variant="ghost" size="sm" onClick={onClose}>
          收起
        </Button>
      }
    >
      <AdminLoadNotice
        error={details.error}
        hasData={Boolean(details.data)}
        onRetry={details.reload}
      />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {details.data ? (
        <InfoList>
          <InfoRow label="标签">{details.data.label}</InfoRow>
          <InfoRow label="预期身份">{details.data.expectedSubject ?? '—'}</InfoRow>
          <InfoRow label="授权方式">
            <JobEnum value={details.data.authType} options={dicts.data?.checkin_auth_type} />
          </InfoRow>
          <InfoRow label="会话健康">
            <JobEnum
              value={details.data.sessionHealth}
              options={dicts.data?.checkin_session_health}
            />
          </InfoRow>
          <InfoRow label="最后验证">{details.data.lastVerifiedAt ?? '—'}</InfoRow>
          <InfoRow label="凭据版本">{details.data.credentialVersion ?? '—'}</InfoRow>
          <InfoRow label="关联任务">{details.data.jobDefinitionId ?? '—'}</InfoRow>
          <InfoRow label="代理分组">
            {details.data.useProxyPool ? (details.data.proxyGroupId ?? '—') : '—'}
          </InfoRow>
          <InfoRow label="版本">{details.data.version}</InfoRow>
          <div className="col-span-full flex flex-wrap items-center gap-2">
            <Button
              size="sm"
              variant="outline"
              onClick={() => sessionAction.submit()}
              disabled={sessionAction.pending}
            >
              {sessionAction.pending ? '校验中…' : '会话校验'}
            </Button>
            <Button
              size="sm"
              variant="outline"
              onClick={() => refreshAction.submit()}
              disabled={refreshAction.pending}
            >
              {refreshAction.pending ? '刷新中…' : '会话刷新'}
            </Button>
            <Button
              size="sm"
              onClick={() => executeAction.submit()}
              disabled={executeAction.pending}
            >
              {executeAction.pending ? '执行中…' : '人工执行'}
            </Button>
            <JobConfirmAction
              label="吊销会话"
              title="吊销会话"
              description="吊销后账号需要重新导入凭据或重新授权；已验证成果保留。"
              confirmLabel="吊销"
              danger
              requireReason
              reasonMaxLength={512}
              retained={revokeAction.retained}
              errorMessage={revokeAction.error}
              onConfirm={revokeAction.submit}
            />
          </div>
          {receipt ? (
            <div className="col-span-full">
              <p className="text-sm font-medium">人工执行回执</p>
              <div className="text-muted-foreground mt-1 grid gap-1 text-sm">
                <p>
                  执行 ID：{receipt.executionId}
                  <Link
                    href="/dashboard/job?tab=executions"
                    className="text-brand-text ml-2 underline"
                  >
                    查看执行记录
                  </Link>
                </p>
                <p>
                  状态：{receipt.state}
                  {receipt.duplicateRequest ? '（同一意图重复请求，已返回原执行）' : ''}
                </p>
                <p>
                  去重保护：{receipt.dedupProtected ? '是' : '否'}；详情保留：
                  {receipt.detailsRetained ? '是' : '否'}；去重到期：
                  {receipt.dedupExpiresAt ?? '永久'}
                </p>
              </div>
            </div>
          ) : null}
        </InfoList>
      ) : details.loading ? (
        <p role="status">正在读取账号…</p>
      ) : null}
      {sessionAction.error ? (
        <p className="text-destructive text-sm">会话校验：{sessionAction.error}</p>
      ) : null}
      {refreshAction.error ? (
        <p className="text-destructive text-sm">会话刷新：{refreshAction.error}</p>
      ) : null}
      {revokeAction.error ? (
        <p className="text-destructive text-sm">吊销会话：{revokeAction.error}</p>
      ) : null}
      {executeAction.error ? (
        <p className="text-destructive text-sm">人工执行：{executeAction.error}</p>
      ) : null}
      {executeAction.retained ? (
        <p className="text-muted-foreground text-sm">
          执行结果未确认（请求可能在途或已生效）：先到定时任务核实执行记录，勿当作普通失败盲目重试；确认重发将复用同一意图。
        </p>
      ) : null}
    </SectionCard>
  );
}

function Workflows({
  site,
  disabled,
  onChanged,
}: {
  site: { id: string; version: number; executorType: string };
  disabled: boolean;
  onChanged: () => void;
}) {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [creating, setCreating] = useState(false);
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const rows = useJobRead(
    useCallback(
      async (signal) =>
        requireCheckinPage((await checkinApi.workflows(site.id, page, { signal })).data),
      [site.id, page],
    ),
  );
  const refresh = () => {
    rows.reload();
    onChanged();
  };
  return (
    <SectionCard
      title="工作流版本"
      description="草稿保存后先静态校验再发布；发布立即对站点账号生效，回滚需发布更早版本。"
      actions={
        <div className="flex gap-2">
          <Button onClick={() => setCreating(true)} disabled={disabled}>
            保存新草稿
          </Button>
          <Button variant="outline" onClick={refresh}>
            刷新
          </Button>
        </div>
      }
    >
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable
        rowKey="id"
        dataSource={rows.data?.records}
        loading={rows.loading}
        error={rows.error}
        onRetry={rows.reload}
        emptyText="该站点尚无工作流版本。保存新草稿后先校验再发布。"
        pagination={{
          current: page.pageNum,
          pageSize: page.pageSize,
          total: rows.data?.total ?? 0,
          onChange: (pageNum, pageSize) => setPage({ pageNum, pageSize }),
        }}
        columns={[
          { title: '版本号', dataIndex: 'versionNo', align: 'right' },
          {
            title: '状态',
            render: (_, row) => (
              <JobEnum value={row.state} options={dicts.data?.checkin_workflow_state} />
            ),
          },
          {
            title: '执行器',
            render: (_, row) => (
              <JobEnum value={row.executorType} options={dicts.data?.checkin_executor_type} />
            ),
          },
          { title: '发布时间', dataIndex: 'publishedAt' },
          {
            title: '内容指纹',
            dataIndex: 'contentHash',
            className: 'break-all whitespace-normal',
          },
          {
            title: '操作',
            width: 80,
            render: (_, row) => (
              <WorkflowActions
                workflow={row}
                site={{ id: site.id, version: site.version }}
                disabled={disabled}
                onChanged={refresh}
              />
            ),
          },
        ]}
      />
      {creating ? (
        <WorkflowEditorDialog site={site} onClose={() => setCreating(false)} onSaved={refresh} />
      ) : null}
    </SectionCard>
  );
}

function DailyResults({ siteId }: { siteId: JobId }) {
  const [dates, setDates] = useState({ fromDate: '', toDate: '' });
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const dicts = useJobRead(
    useCallback(() => fetchDictOptions(['checkin_daily_result_status']), []),
  );
  const rows = useJobRead(
    useCallback(
      async (signal) =>
        requireCheckinPage(
          (await checkinApi.dailyResults({ ...page, siteId, ...dates }, { signal })).data,
        ),
      [page, siteId, dates],
    ),
  );
  return (
    <div className="space-y-4">
      <FilterBar
        actions={
          <Button variant="outline" onClick={rows.reload}>
            刷新成果
          </Button>
        }
      >
        <label className="flex flex-wrap items-center gap-2 text-sm">
          起始业务日期
          <Input
            type="date"
            className="w-auto"
            value={dates.fromDate}
            max={dates.toDate || undefined}
            onChange={(event) => {
              setDates({ ...dates, fromDate: event.target.value });
              setPage((value) => ({ ...value, pageNum: 1 }));
            }}
          />
        </label>
        <label className="flex flex-wrap items-center gap-2 text-sm">
          截止业务日期
          <Input
            type="date"
            className="w-auto"
            value={dates.toDate}
            min={dates.fromDate || undefined}
            onChange={(event) => {
              setDates({ ...dates, toDate: event.target.value });
              setPage((value) => ({ ...value, pageNum: 1 }));
            }}
          />
        </label>
      </FilterBar>
      <p className="text-muted-foreground text-xs">
        业务日期由站点时区和日切时间决定，浏览器日期不用于推算“今日成果”。
      </p>
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable
        rowKey="id"
        dataSource={rows.data?.records}
        loading={rows.loading}
        error={rows.error}
        onRetry={rows.reload}
        emptyText="所选业务日期没有已验证成果；这不等于执行失败。"
        columns={[
          { title: '业务日期', dataIndex: 'businessDate' },
          { title: '账号 ID', dataIndex: 'accountId' },
          {
            title: '验证成果',
            render: (_, row) => (
              <JobEnum value={row.status} options={dicts.data?.checkin_daily_result_status} />
            ),
          },
          { title: '验证时刻', dataIndex: 'verifiedAt' },
          { title: '执行引用', dataIndex: 'executionRef' },
        ]}
        pagination={{
          current: page.pageNum,
          pageSize: page.pageSize,
          total: rows.data?.total ?? 0,
          onChange: (pageNum, pageSize) => setPage({ pageNum, pageSize }),
        }}
      />
    </div>
  );
}

function ProxyPools() {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [selectedGroup, setSelectedGroup] = useState<CheckinProxyGroup | null>(null);
  const nodeTrigger = useRef<HTMLButtonElement>(null);
  const [creatingGroup, setCreatingGroup] = useState(false);
  const [editingGroup, setEditingGroup] = useState<CheckinProxyGroup | null>(null);
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const groups = useJobRead(
    useCallback(
      async (signal) => requireCheckinPage((await checkinApi.proxyGroups(page, { signal })).data),
      [page],
    ),
  );
  const reloadAndNotice = async () => {
    await groups.reload();
  };
  const activeGroup =
    groups.data?.records.find((row) => row.id === selectedGroup?.id) ?? selectedGroup;
  return (
    <div className="space-y-4">
      <JobToolbar
        title="代理池"
        description="为网站账号的任务流量选择代理。先建分组，再添加节点并确认健康，最后在账号中选用。"
        actions={
          <div className="flex gap-2">
            <Button variant="ghost" onClick={groups.reload} disabled={groups.loading}>
              刷新
            </Button>
            {groups.data?.total !== 0 ? (
              <Button onClick={() => setCreatingGroup(true)}>新建分组</Button>
            ) : null}
          </div>
        }
      />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable
        rowKey="id"
        dataSource={groups.data?.records}
        loading={groups.loading}
        error={groups.error}
        onRetry={groups.reload}
        emptyText="还没有代理分组"
        emptyHint="先创建分组并添加节点，再在账号中选择使用。"
        emptyAction={<Button onClick={() => setCreatingGroup(true)}>新建分组</Button>}
        columns={[
          { title: '分组', dataIndex: 'name' },
          {
            title: '状态',
            render: (_, row) =>
              row.archivedAt ? (
                '已归档'
              ) : (
                <JobEnum value={row.enabled} options={dicts.data?.enable_status} />
              ),
          },
          {
            title: '选择策略',
            render: (_, row) => dictLabel(dicts.data?.checkin_proxy_strategy, row.strategy),
          },
          {
            title: '粘性范围',
            render: (_, row) => dictLabel(dicts.data?.checkin_proxy_sticky_scope, row.stickyScope),
          },
          {
            title: '操作',
            width: 124,
            render: (_, row) => (
              <div className="flex flex-wrap items-center gap-0.5">
                <ActionIcon
                  label="查看节点"
                  icon={<Server className="size-4" />}
                  onClick={(event) => {
                    nodeTrigger.current = event.currentTarget;
                    setSelectedGroup(row);
                  }}
                />
                {!row.archivedAt ? (
                  <>
                    <ActionIcon
                      label="编辑"
                      icon={<Pencil className="size-4" />}
                      onClick={() => setEditingGroup(row)}
                    />
                    <JobConfirmAction
                      label="归档"
                      icon={<Archive className="size-4" />}
                      title="归档代理分组"
                      description={
                        '请先停用分组 ' +
                        row.name +
                        '，解除站点和账号引用，并归档组内节点；存在活动租约时不能归档。'
                      }
                      confirmLabel="归档"
                      danger
                      onConfirm={async () => {
                        if (row.version === undefined)
                          throw new Error('分组版本缺失，请刷新后重试');
                        await checkinApi.archiveProxyGroup(row.id, {
                          expectedVersion: row.version,
                        });
                        await reloadAndNotice();
                        return true;
                      }}
                    />
                  </>
                ) : (
                  <>
                    <ActionIcon
                      label="重新启用"
                      icon={<RefreshCw className="size-4" />}
                      onClick={() => setEditingGroup(row)}
                    />
                    <JobConfirmAction
                      label="删除"
                      icon={<Trash2 className="size-4" />}
                      title="删除已归档分组"
                      description="删除后分组及其已归档节点将从列表移除，无法重新启用。历史执行记录仍保留。"
                      confirmLabel="删除"
                      danger
                      onConfirm={async () => {
                        await checkinApi.deleteProxyGroup(row.id, { expectedVersion: row.version });
                        if (groups.data?.records.length === 1 && page.pageNum > 1)
                          setPage({ ...page, pageNum: page.pageNum - 1 });
                        else groups.reload();
                        return true;
                      }}
                    />
                  </>
                )}
              </div>
            ),
          },
        ]}
        pagination={{
          current: page.pageNum,
          pageSize: page.pageSize,
          total: groups.data?.total ?? 0,
          onChange: (pageNum, pageSize) => setPage({ pageNum, pageSize }),
        }}
      />
      <Dialog
        open={activeGroup !== null}
        onOpenChange={(open) => {
          if (!open) setSelectedGroup(null);
        }}
      >
        <DialogContent
          className="flex h-[90dvh] max-h-[56rem] flex-col overflow-hidden p-0 sm:max-w-6xl"
          onCloseAutoFocus={(event) => {
            if (nodeTrigger.current?.isConnected) {
              event.preventDefault();
              nodeTrigger.current.focus();
            }
          }}
        >
          <DialogHeader className="border-border shrink-0 border-b px-6 pt-6 pb-4 text-left">
            <DialogTitle className="pr-6 leading-snug break-words">
              {activeGroup?.name} 的节点
            </DialogTitle>
            <DialogDescription>
              {activeGroup?.archivedAt
                ? '该分组已归档，可查看或删除节点；重新启用节点前请先重新启用分组。'
                : '管理这个分组的代理节点，也可通过订阅批量导入。'}
            </DialogDescription>
          </DialogHeader>
          <div className="flex min-h-0 flex-1 flex-col px-6">
            {activeGroup ? (
              <ProxyNodes
                key={String(activeGroup.id)}
                groupId={activeGroup.id}
                onSubscriptionSaved={groups.reload}
                groupArchived={Boolean(activeGroup.archivedAt)}
                groupEnabled={activeGroup.enabled}
              />
            ) : null}
          </div>
        </DialogContent>
      </Dialog>
      {creatingGroup ? (
        <ProxyGroupEditorDialog
          group={null}
          onClose={() => setCreatingGroup(false)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
      {editingGroup !== null ? (
        <ProxyGroupEditorDialog
          key={`${editingGroup.id}:${editingGroup.version}`}
          group={editingGroup}
          onClose={() => setEditingGroup(null)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
    </div>
  );
}

function ProxyNodes({
  groupId,
  groupArchived,
  groupEnabled,
  onSubscriptionSaved,
}: {
  groupId: JobId;
  groupArchived: boolean;
  groupEnabled: boolean;
  onSubscriptionSaved: () => void;
}) {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [creatingNode, setCreatingNode] = useState(false);
  const [subscribing, setSubscribing] = useState(false);
  const [editingNode, setEditingNode] = useState<CheckinProxyNode | null>(null);
  const [probeNotice, setProbeNotice] = useState('');
  const [deleteNotice, setDeleteNotice] = useState('');
  const editorTrigger = useRef<HTMLButtonElement>(null);
  const dicts = useJobRead(useCallback(() => fetchDictOptions(DICTIONARIES), []));
  const nodes = useJobRead(
    useCallback(
      async (signal) =>
        requireCheckinPage((await checkinApi.proxyNodes({ ...page, groupId }, { signal })).data),
      [page, groupId],
    ),
    Boolean(probeNotice),
  );
  const allLoaded = nodes.data && nodes.data.records.length === nodes.data.total;
  const noHealthy =
    allLoaded &&
    !nodes.data?.records.some((node) => node.enabled && node.healthState === 'HEALTHY');
  const reloadAndNotice = async () => {
    await nodes.reload();
  };
  const probeGroup = useJobCommand<ProxyGroupProbeResult, []>({
    action: 'other',
    run: async (_requestId, signal) => {
      const result = await checkinApi.probeProxyGroup(groupId, { signal });
      if (!result.data) throw new Error('探测受理结果缺失，请重试');
      return result.data;
    },
    onSuccess: (result) => {
      setProbeNotice(
        `已提交 ${result.scheduled} 个节点，${result.running} 个正在探测，跳过 ${result.skipped} 个停用或归档节点。结果会自动刷新。`,
      );
      nodes.reload();
    },
  });
  const deleteUnhealthy = useJobCommand<ProxyUnhealthyDeleteResult, []>({
    action: 'delete',
    run: async (_requestId, signal) => {
      const result = await checkinApi.deleteUnhealthyProxyNodes(groupId, { signal });
      if (!result.data) throw new Error('删除结果缺失，请刷新节点后重试');
      return result.data;
    },
    onSuccess: (result) => {
      setDeleteNotice(
        `已删除 ${result.deleted} 个不健康节点，跳过 ${result.inUse} 个占用中、${result.probing} 个正在探测的节点。`,
      );
      if (result.deleted > 0 && page.pageNum > 1) setPage({ ...page, pageNum: 1 });
      else nodes.reload();
    },
  });
  return (
    <div className="flex min-h-0 min-w-0 flex-1 flex-col gap-3">
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-3">
        <p className="text-muted-foreground text-sm">
          {nodes.data ? `共 ${nodes.data.total} 个节点` : '正在读取节点'}
        </p>
        <div className="flex flex-wrap items-center gap-2">
          {!groupArchived ? (
            <>
              <Button
                variant="outline"
                disabled={!groupEnabled || !nodes.data?.total || probeGroup.pending}
                onClick={() => void probeGroup.submit()}
              >
                {probeGroup.pending ? '正在提交…' : '一键探测'}
              </Button>
              <Button
                onClick={(event) => {
                  editorTrigger.current = event.currentTarget;
                  setSubscribing(true);
                }}
              >
                订阅导入 / 更新
              </Button>
              <Button
                variant="outline"
                onClick={(event) => {
                  editorTrigger.current = event.currentTarget;
                  setCreatingNode(true);
                }}
              >
                新建节点
              </Button>
            </>
          ) : null}
          <JobConfirmAction
            label="一键删除不健康"
            title="删除不健康节点"
            description="将删除整个分组（包含所有分页）中已判定为不健康的节点。健康、未探测、正在探测及仍被占用的节点会保留。删除后无法恢复，历史执行记录保留。"
            confirmLabel="删除不健康节点"
            danger
            disabled={!nodes.data?.total || deleteUnhealthy.pending}
            errorMessage={deleteUnhealthy.error}
            onConfirm={() => deleteUnhealthy.submit()}
          />
          <Button variant="ghost" onClick={nodes.reload} disabled={nodes.loading}>
            刷新节点
          </Button>
        </div>
      </div>
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {probeGroup.error ? (
        <p role="alert" className="text-destructive shrink-0 text-sm">
          {probeGroup.error}
        </p>
      ) : null}
      {probeNotice ? (
        <p role="status" className="text-muted-foreground shrink-0 text-sm">
          {probeNotice}
        </p>
      ) : null}
      {deleteNotice ? (
        <p role="status" className="text-muted-foreground shrink-0 text-sm">
          {deleteNotice}
        </p>
      ) : null}
      {!groupArchived && !groupEnabled ? (
        <p className="text-muted-foreground shrink-0 text-sm">分组已停用，启用后可探测节点。</p>
      ) : null}
      {!groupArchived && !nodes.error && !nodes.loading && noHealthy ? (
        <p
          role="status"
          className="border-border bg-muted/40 shrink-0 rounded-lg border p-3 text-sm"
        >
          该分组没有已确认健康且启用的节点，使用此池的账号可能被阻挡；不会自动改为直连。
        </p>
      ) : null}
      <div
        role="region"
        aria-label="节点列表"
        tabIndex={0}
        className="min-h-0 flex-1 overflow-auto"
      >
        <JobReadTable
          rowKey="id"
          dataSource={nodes.data?.records}
          loading={nodes.loading && !nodes.data}
          error={nodes.error}
          onRetry={nodes.reload}
          columns={[
            { title: '节点名称', render: (_, row) => row.remark || `节点 ${row.id}` },
            { title: '协议', dataIndex: 'scheme' },
            { title: '主机', dataIndex: 'host' },
            { title: '端口', dataIndex: 'port', align: 'right' },
            {
              title: '启用状态',
              render: (_, row) =>
                row.archivedAt ? (
                  '已归档'
                ) : (
                  <JobEnum value={row.enabled} options={dicts.data?.enable_status} />
                ),
            },
            {
              title: '健康',
              render: (_, row) => (
                <JobEnum value={row.healthState} options={dicts.data?.checkin_proxy_health_state} />
              ),
            },
            { title: '最近检测', dataIndex: 'lastCheckedAt' },
            { title: '延迟（毫秒）', dataIndex: 'lastLatencyMs', align: 'right' },
            {
              title: '操作',
              width: 96,
              render: (_, row) =>
                row.archivedAt ? (
                  <div className="flex flex-wrap gap-1">
                    {!groupArchived ? (
                      <ActionIcon
                        label="重新启用"
                        icon={<RefreshCw className="size-4" />}
                        onClick={(event) => {
                          editorTrigger.current = event.currentTarget;
                          setEditingNode(row);
                        }}
                      />
                    ) : null}
                    <JobConfirmAction
                      label="删除"
                      icon={<Trash2 className="size-4" />}
                      title="删除已归档节点"
                      description="删除后节点将从列表移除，无法重新启用。历史执行记录仍保留。"
                      confirmLabel="删除"
                      danger
                      onConfirm={async () => {
                        await checkinApi.deleteProxyNode(row.id, { expectedVersion: row.version });
                        if (nodes.data?.records.length === 1 && page.pageNum > 1)
                          setPage({ ...page, pageNum: page.pageNum - 1 });
                        else nodes.reload();
                        return true;
                      }}
                    />
                  </div>
                ) : groupArchived ? (
                  '—'
                ) : (
                  <div className="flex flex-wrap items-center gap-0.5">
                    <ActionIcon
                      label="编辑"
                      icon={<Pencil className="size-4" />}
                      onClick={(event) => {
                        editorTrigger.current = event.currentTarget;
                        setEditingNode(row);
                      }}
                    />
                    <JobConfirmAction
                      label="探测"
                      icon={<Radar className="size-4" />}
                      disabled={!groupEnabled || !row.enabled}
                      title="发起健康探测"
                      description="探测是异步受理：提交后由服务端检测，稍后刷新查看健康状态。"
                      confirmLabel="发起探测"
                      onConfirm={async () => {
                        if (row.version === undefined)
                          throw new Error('节点版本缺失，请刷新后重试');
                        await checkinApi.probeProxyNode(row.id);
                        setProbeNotice('已提交节点探测，结果会自动刷新。');
                        await reloadAndNotice();
                        return true;
                      }}
                    />
                    <JobConfirmAction
                      label="归档"
                      icon={<Archive className="size-4" />}
                      title="归档代理节点"
                      description={
                        '请先停用节点 ' +
                        row.host +
                        '；存在活动租约时不能归档，使用该节点的会话不会被强制换路。'
                      }
                      confirmLabel="归档"
                      danger
                      onConfirm={async () => {
                        if (row.version === undefined)
                          throw new Error('节点版本缺失，请刷新后重试');
                        await checkinApi.archiveProxyNode(row.id, {
                          expectedVersion: row.version,
                        });
                        await reloadAndNotice();
                        return true;
                      }}
                    />
                  </div>
                ),
            },
          ]}
          pagination={false}
        />
      </div>
      <nav aria-label="节点分页" className="bg-background shrink-0">
        <TablePagination
          total={nodes.data?.total ?? 0}
          pagination={{
            current: page.pageNum,
            pageSize: page.pageSize,
            total: nodes.data?.total ?? 0,
            onChange: (pageNum, pageSize) => setPage({ pageNum, pageSize }),
          }}
        />
      </nav>
      {subscribing ? (
        <ProxySubscriptionDialog
          groupId={groupId}
          returnFocusTo={editorTrigger}
          onClose={() => setSubscribing(false)}
          onSaved={() => {
            nodes.reload();
            onSubscriptionSaved();
          }}
        />
      ) : null}
      {creatingNode ? (
        <ProxyNodeEditorDialog
          groupId={String(groupId)}
          returnFocusTo={editorTrigger}
          node={null}
          onClose={() => setCreatingNode(false)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
      {editingNode !== null ? (
        <ProxyNodeEditorDialog
          groupId={String(groupId)}
          returnFocusTo={editorTrigger}
          node={editingNode}
          onClose={() => setEditingNode(null)}
          onSaved={() => reloadAndNotice()}
        />
      ) : null}
    </div>
  );
}
