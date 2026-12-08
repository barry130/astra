/** Provider 管理面板：设备码/OAuth 提供方的创建、编辑、启停与清除密钥（§13.5）。
 * 客户端密钥三态：创建留空=未配置客户端密钥；保存留空=保留旧值；清除走专门操作。
 * 密钥永不回显，界面只呈现 hasClientSecret 布尔。
 * 保存为完整 PUT（§13.1）：编辑与快捷启停先取详情（GET /providers/{id}）回填全量配置后整体提交；
 * issuer/revokeEndpoint 留空即清空该字段；启用 Provider 必须勾选设备码流程（与服务端门禁一致）。
 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useEffect, useState } from 'react';
import { KeyRound, PencilLine, Power } from 'lucide-react';
import { fetchDictOptions, type DictOption } from '@/api/dict';
import {
  checkinApi,
  requireCheckinPage,
  type CheckinProvider,
  type CheckinProviderDetail,
} from '@/api/checkin';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { ActionIcon } from '@/components/action-icon';
import { JobToolbar } from '@/components/job/JobToolbar';
import { Button } from '@/components/ui/button';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { JobEnum, JobReadAction, JobReadTable, useJobRead } from '@/components/job/JobReadTable';
import { JobConfirmAction } from '@/components/job/JobConfirmAction';
import { useJobCommand } from '@/components/job/useJobCommand';

const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

export function CheckinProviderManagement() {
  const [page, setPage] = useState({ pageNum: 1, pageSize: 20 });
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<CheckinProvider | null>(null);
  const dicts = useJobRead(
    useCallback(() => fetchDictOptions(['enable_status', 'checkin_provider_adapter_type']), []),
  );
  const rows = useJobRead(
    useCallback(
      async (signal) => requireCheckinPage((await checkinApi.providers(page, { signal })).data),
      [page],
    ),
  );
  const reload = async () => {
    await rows.reload();
  };
  return (
    <div className="space-y-4">
      <JobToolbar
        title="授权服务"
        description="为需要设备码登录的网站配置 OAuth 授权。"
        actions={
          <div className="flex gap-2">
            <Button variant="ghost" onClick={rows.reload} disabled={rows.loading}>
              刷新
            </Button>
            {rows.data?.total !== 0 ? (
              <Button onClick={() => setCreating(true)}>添加授权服务</Button>
            ) : null}
          </div>
        }
      />
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <JobReadTable<CheckinProvider>
        rowKey="id"
        dataSource={rows.data?.records}
        loading={rows.loading}
        error={rows.error}
        onRetry={rows.reload}
        emptyText="还没有授权服务"
        emptyHint="使用 Cookie 登录的站点无需配置。"
        emptyAction={<Button onClick={() => setCreating(true)}>添加授权服务</Button>}
        columns={[
          {
            title: '名称',
            dataIndex: 'name',
            render: (_, row) => (
              <JobReadAction onClick={() => setEditing(row)}>{row.name}</JobReadAction>
            ),
          },
          { title: '编码', dataIndex: 'providerCode' },
          {
            title: '适配器',
            render: (_, row) => (
              <JobEnum
                value={row.adapterType}
                options={dicts.data?.checkin_provider_adapter_type}
              />
            ),
          },
          {
            title: '状态',
            render: (_, row) => <JobEnum value={row.enabled} options={dicts.data?.enable_status} />,
          },
          {
            title: '客户端密钥',
            render: (_, row) => (row.hasClientSecret ? '已配置' : '未配置'),
          },
          { title: '版本', dataIndex: 'version', align: 'right' },
          {
            title: '操作',
            render: (_, row) => (
              <div className="flex flex-wrap gap-1">
                <ActionIcon
                  label="编辑"
                  icon={<PencilLine className="size-4" />}
                  onClick={() => setEditing(row)}
                />
                <JobConfirmAction
                  label={row.enabled ? '停用' : '启用'}
                  icon={<Power className="size-4" />}
                  title={row.enabled ? '停用授权服务' : '启用授权服务'}
                  description="切换后将影响使用此服务的账号授权，已保存的密钥保持不变。"
                  confirmLabel={row.enabled ? '停用' : '启用'}
                  danger={row.enabled}
                  onConfirm={async () => {
                    const detail = await checkinApi.providerDetail(row.id);
                    if (!detail.data) throw new Error('Provider 详情缺失');
                    if (detail.data.version === undefined)
                      throw new Error('Provider 版本缺失，请刷新后重试');
                    const result = await checkinApi.saveProvider(row.id, {
                      expectedVersion: detail.data.version,
                      name: detail.data.name,
                      adapterType: detail.data.adapterType,
                      issuer: detail.data.issuer,
                      deviceEndpoint: detail.data.deviceEndpoint,
                      tokenEndpoint: detail.data.tokenEndpoint,
                      revokeEndpoint: detail.data.revokeEndpoint,
                      clientId: detail.data.clientId,
                      scopes: detail.data.scopes,
                      deviceFlow: detail.data.deviceFlow,
                      enabled: !row.enabled,
                    });
                    if (!result.data) throw new Error('切换响应缺失');
                    await reload();
                    return true;
                  }}
                />
                {row.hasClientSecret ? (
                  <JobConfirmAction
                    label="清除密钥"
                    icon={<KeyRound className="size-4" />}
                    title="清除客户端密钥"
                    description="清除后，要求客户端密钥的服务将无法完成授权。"
                    confirmLabel="清除"
                    danger
                    onConfirm={async () => {
                      if (row.version === undefined)
                        throw new Error('Provider 版本缺失，请刷新后重试');
                      const result = await checkinApi.clearProviderSecret(row.id, {
                        expectedVersion: row.version,
                      });
                      if (!result.data) throw new Error('清除响应缺失');
                      await reload();
                      return true;
                    }}
                  />
                ) : null}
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
      {creating ? (
        <ProviderEditorDialog
          provider={null}
          adapterOptions={dicts.data?.checkin_provider_adapter_type}
          onClose={() => setCreating(false)}
          onSaved={reload}
        />
      ) : null}
      {editing !== null ? (
        <ProviderEditorDialog
          provider={editing}
          adapterOptions={dicts.data?.checkin_provider_adapter_type}
          onClose={() => setEditing(null)}
          onSaved={reload}
        />
      ) : null}
    </div>
  );
}

interface ProviderFormState {
  name: string;
  adapterType: string;
  issuer: string;
  deviceEndpoint: string;
  tokenEndpoint: string;
  revokeEndpoint: string;
  clientId: string;
  scopesText: string;
  deviceFlow: boolean;
  enabled: boolean;
  clientSecret: string;
}

function formFromDetail(detail: CheckinProviderDetail): ProviderFormState {
  return {
    name: detail.name,
    adapterType: detail.adapterType,
    issuer: detail.issuer ?? '',
    deviceEndpoint: detail.deviceEndpoint,
    tokenEndpoint: detail.tokenEndpoint,
    revokeEndpoint: detail.revokeEndpoint ?? '',
    clientId: detail.clientId,
    scopesText: detail.scopes.join(' '),
    deviceFlow: detail.deviceFlow,
    enabled: detail.enabled,
    clientSecret: '',
  };
}

function ProviderEditorDialog({
  provider,
  adapterOptions,
  onClose,
  onSaved,
}: {
  provider: CheckinProvider | null;
  adapterOptions: DictOption[] | undefined;
  onClose: () => void;
  onSaved: () => void;
}) {
  const editing = provider !== null;
  const [providerCode, setProviderCode] = useState(provider?.providerCode ?? '');
  const [detailVersion, setDetailVersion] = useState<number | undefined>(provider?.version);
  const [form, setForm] = useState<ProviderFormState>(() => ({
    name: '',
    adapterType: '',
    issuer: '',
    deviceEndpoint: '',
    tokenEndpoint: '',
    revokeEndpoint: '',
    clientId: '',
    scopesText: '',
    deviceFlow: true,
    enabled: true,
    clientSecret: '',
  }));
  const [detailLoading, setDetailLoading] = useState(editing);
  const [detailError, setDetailError] = useState<string | null>(null);

  useEffect(() => {
    if (!provider) return;
    let cancelled = false;
    const controller = new AbortController();
    (async () => {
      try {
        const detail = await checkinApi.providerDetail(provider.id, {
          signal: controller.signal,
        });
        if (cancelled) return;
        if (!detail.data) throw new Error('Provider 详情缺失');
        setForm(formFromDetail(detail.data));
        setDetailVersion(detail.data.version);
      } catch (err) {
        if (!cancelled)
          setDetailError(err instanceof Error ? err.message : 'Provider 详情加载失败');
      } finally {
        if (!cancelled) setDetailLoading(false);
      }
    })();
    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [provider]);

  const adapterList = adapterOptions ?? [];
  const rawAdapter =
    form.adapterType !== '' && !adapterList.some((option) => option.value === form.adapterType);

  const save = useJobCommand<CheckinProvider, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const trimmedCode = providerCode.trim();
      const trimmedName = form.name.trim();
      const trimmedAdapter = form.adapterType.trim();
      const trimmedDevice = form.deviceEndpoint.trim();
      const trimmedToken = form.tokenEndpoint.trim();
      const trimmedRevoke = form.revokeEndpoint.trim();
      const trimmedClientId = form.clientId.trim();
      const trimmedIssuer = form.issuer.trim();
      const trimmedSecret = form.clientSecret.trim();
      const scopes = form.scopesText
        .split(/\s+/)
        .map((scope) => scope.trim())
        .filter(Boolean);
      if (!editing && !trimmedCode) throw new Error('Provider 编码必填');
      if (!trimmedName) throw new Error('Provider 名称必填');
      if (!trimmedAdapter) throw new Error('适配器类型必填（如 RFC8628）');
      if (!trimmedDevice || !trimmedToken) throw new Error('设备码与令牌端点必填（HTTPS）');
      if (!trimmedClientId) throw new Error('客户端 ID 必填');
      if (form.enabled && !form.deviceFlow)
        throw new Error('启用 Provider 必须勾选设备码流程（与服务端门禁一致）');
      if (scopes.length > 16) throw new Error('scopes 最多 16 项（空格分隔）');
      const shared = {
        name: trimmedName,
        adapterType: trimmedAdapter,
        deviceEndpoint: trimmedDevice,
        tokenEndpoint: trimmedToken,
        clientId: trimmedClientId,
        scopes,
        deviceFlow: form.deviceFlow,
        ...(trimmedIssuer ? { issuer: trimmedIssuer } : {}),
        ...(trimmedRevoke ? { revokeEndpoint: trimmedRevoke } : {}),
        ...(trimmedSecret ? { clientSecret: trimmedSecret } : {}),
      };
      if (editing) {
        if (provider === null || detailVersion === undefined)
          throw new Error('Provider 版本缺失，请刷新后重试');
        const result = await checkinApi.saveProvider(provider.id, {
          ...shared,
          expectedVersion: detailVersion,
          enabled: form.enabled,
        });
        if (!result.data) throw new Error('保存响应缺失');
        return result.data;
      }
      const result = await checkinApi.createProvider({
        ...shared,
        providerCode: trimmedCode,
        enabled: form.enabled,
      });
      if (!result.data) throw new Error('创建响应缺失');
      return result.data;
    },
    onSuccess: () => {
      onSaved();
      onClose();
    },
  });
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{editing ? '编辑授权服务' : '添加授权服务'}</DialogTitle>
          <DialogDescription>填写服务方提供的 OAuth 配置。密钥留空可保留已有值。</DialogDescription>
        </DialogHeader>
        {detailError ? <p className="text-destructive text-sm">{detailError}</p> : null}
        {detailLoading ? (
          <p className="text-muted-foreground text-sm">正在载入现有配置…</p>
        ) : (
          <div className="grid gap-4 sm:grid-cols-2">
            <label className="block space-y-1 text-sm">
              服务标识
              <Input
                value={providerCode}
                onChange={(e) => setProviderCode(e.target.value)}
                disabled={editing}
                placeholder="如 netease-music"
              />
            </label>
            <label className="block space-y-1 text-sm">
              名称
              <Input
                value={form.name}
                onChange={(e) => setForm({ ...form, name: e.target.value })}
                placeholder="如 网易云音乐"
              />
            </label>
            <label className="block space-y-1 text-sm">
              适配器类型
              <SearchableNativeSelect
                className={selectClass}
                value={form.adapterType}
                onChange={(e) => setForm({ ...form, adapterType: e.target.value })}
              >
                <option value="">请选择适配器类型</option>
                {adapterList.map((option) => (
                  <option key={option.value} value={option.value}>
                    {option.label}
                  </option>
                ))}
                {rawAdapter ? <option value={form.adapterType}>{form.adapterType}</option> : null}
              </SearchableNativeSelect>
            </label>
            <label className="block space-y-1 text-sm">
              Issuer（核验域）
              <Input
                value={form.issuer}
                onChange={(e) => setForm({ ...form, issuer: e.target.value })}
                placeholder="https://provider.example.com（可留空）"
              />
            </label>
            <label className="block space-y-1 text-sm">
              设备码端点
              <Input
                value={form.deviceEndpoint}
                onChange={(e) => setForm({ ...form, deviceEndpoint: e.target.value })}
                placeholder="https://provider.example.com/oauth/device/code"
              />
            </label>
            <label className="block space-y-1 text-sm">
              令牌端点
              <Input
                value={form.tokenEndpoint}
                onChange={(e) => setForm({ ...form, tokenEndpoint: e.target.value })}
                placeholder="https://provider.example.com/oauth/token"
              />
            </label>
            <label className="block space-y-1 text-sm">
              撤销端点（可选）
              <Input
                value={form.revokeEndpoint}
                onChange={(e) => setForm({ ...form, revokeEndpoint: e.target.value })}
                placeholder="https://provider.example.com/oauth/revoke"
              />
            </label>
            <label className="block space-y-1 text-sm">
              客户端 ID
              <Input
                value={form.clientId}
                onChange={(e) => setForm({ ...form, clientId: e.target.value })}
                placeholder="如 client-1"
              />
            </label>
            <label className="block space-y-1 text-sm">
              授权范围（空格分隔）
              <Input
                value={form.scopesText}
                onChange={(e) => setForm({ ...form, scopesText: e.target.value })}
                placeholder="read:checkin offline_access"
              />
            </label>
            <div className="flex flex-wrap gap-4">
              <label className="flex items-center gap-2 text-sm">
                <input
                  type="checkbox"
                  checked={form.deviceFlow}
                  onChange={(e) => setForm({ ...form, deviceFlow: e.target.checked })}
                />
                设备码流程
              </label>
              <label className="flex items-center gap-2 text-sm">
                <input
                  type="checkbox"
                  checked={form.enabled}
                  onChange={(e) => setForm({ ...form, enabled: e.target.checked })}
                />
                启用
              </label>
            </div>
            <label className="block space-y-1 text-sm">
              客户端密钥
              <Input
                type="password"
                value={form.clientSecret}
                onChange={(e) => setForm({ ...form, clientSecret: e.target.value })}
                placeholder={editing ? '留空保留现有密钥' : '留空表示未配置客户端密钥'}
              />
            </label>
            {editing ? (
              <p className="text-muted-foreground text-xs sm:col-span-2">
                当前密钥：{provider.hasClientSecret ? '已配置' : '未配置'}
                。输入新值替换；清除请返回列表操作。
              </p>
            ) : null}
            <div className="border-border flex flex-wrap items-center justify-end gap-3 border-t pt-4 sm:col-span-2">
              {save.error ? (
                <span className="text-destructive mr-auto text-sm">{save.error}</span>
              ) : null}
              <Button variant="outline" onClick={onClose} disabled={save.pending}>
                取消
              </Button>
              <Button onClick={() => save.submit()} disabled={save.pending}>
                {save.pending ? '保存中…' : '保存'}
              </Button>
            </div>
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}
