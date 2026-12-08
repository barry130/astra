/** 签到写路径编辑器：站点/账号创建编辑、Cookie 导入、设备码授权轮询。
 * 全部走 checkinApi 真实接口；失败保留草稿并原样显示后端错误；凭据永不回显。 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useEffect, useState } from 'react';
import { fetchDictOptions } from '@/api/dict';
import { parseBrowserStorage } from '@/api/checkin-browser-storage';
import { JobConfirmAction } from '../job/JobConfirmAction';
import {
  checkinApi,
  requireCheckinPage,
  type CheckinAccount,
  type CheckinAuthAttempt,
  type CheckinSite,
} from '@/api/checkin';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { InfoList, InfoRow } from '@/components/info-list';
import { Button } from '@/components/ui/button';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { JobEnum, useJobRead } from '../job/JobReadTable';
import { useJobCommand } from '../job/useJobCommand';
import {
  AUTH_POLL_MIN_INTERVAL_SECONDS,
  authRecoveryDecision,
  cancelOutcome,
  confirmedPollInterval,
  pollDelaySeconds,
  type AuthAttemptLike,
} from './authFlowLogic';

const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

/** 设备码/授权会话的活跃态：处于这些状态时持续轮询。 */
const ACTIVE_AUTH_STATES = new Set(['CREATED', 'PENDING', 'PROVIDER_AUTHORIZED', 'EXCHANGING']);

export function SiteEditorDialog({
  site,
  onClose,
  onSaved,
}: {
  site: CheckinSite | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const editing = site !== null;
  const [siteCode, setSiteCode] = useState(site?.siteCode ?? '');
  const [name, setName] = useState(site?.name ?? '');
  const [baseUrl, setBaseUrl] = useState(site?.baseUrl ?? '');
  const [originsText, setOriginsText] = useState(() => {
    const origins = site?.allowedOrigins ?? [];
    if (!site) return '';
    try {
      const primaryOrigin = new URL(site.baseUrl).origin;
      return origins.filter((origin) => new URL(origin).origin !== primaryOrigin).join('\n');
    } catch {
      return origins.join('\n');
    }
  });
  const [templateType, setTemplateType] = useState(site?.templateType ?? '');
  const [executorType, setExecutorType] = useState(site?.executorType ?? '');
  const [businessTimezone, setBusinessTimezone] = useState(
    site?.businessTimezone ?? 'Asia/Shanghai',
  );
  const [dayResetAt, setDayResetAt] = useState(site?.dayResetAt ?? '04:00');
  const dicts = useJobRead(
    useCallback(() => fetchDictOptions(['checkin_template_type', 'checkin_executor_type']), []),
  );

  const save = useJobCommand<CheckinSite, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const trimmedName = name.trim();
      const trimmedBase = baseUrl.trim();
      const trimmedTz = businessTimezone.trim();
      const trimmedReset = dayResetAt.trim();
      if (!trimmedName) throw new Error('站点名称必填');
      if (!trimmedBase) throw new Error('站点地址必填');
      if (!templateType) throw new Error('模板类型必选');
      if (!executorType) throw new Error('执行器类型必选');
      if (!trimmedTz) throw new Error('业务时区必填（IANA 名称）');
      if (!/^(?:[01]\d|2[0-3]):[0-5]\d(?::[0-5]\d)?$/.test(trimmedReset))
        throw new Error('日期划分时间应为 HH:mm 或 HH:mm:ss');
      const resetAt = trimmedReset.length === 5 ? `${trimmedReset}:00` : trimmedReset;
      const origins = originsText
        .split('\n')
        .map((line) => line.trim())
        .filter(Boolean);
      if (editing) {
        if (site === null || site.version === undefined)
          throw new Error('站点版本缺失，请刷新后重试');
        const result = await checkinApi.saveSite(site.id, {
          expectedVersion: site.version,
          name: trimmedName,
          baseUrl: trimmedBase,
          allowedOrigins: origins,
          templateType,
          executorType,
          businessTimezone: trimmedTz,
          dayResetAt: resetAt,
        });
        if (!result.data) throw new Error('保存响应缺失');
        return result.data;
      }
      const trimmedCode = siteCode.trim();
      if (!trimmedCode) throw new Error('站点编码必填（创建后不可变）');
      const result = await checkinApi.createSite({
        siteCode: trimmedCode,
        name: trimmedName,
        baseUrl: trimmedBase,
        allowedOrigins: origins,
        templateType,
        executorType,
        businessTimezone: trimmedTz,
        dayResetAt: resetAt,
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
          <DialogTitle>{editing ? '编辑站点' : '添加站点'}</DialogTitle>
          <DialogDescription>
            先连接目标网站。保存后，在站点内继续配置操作流程、账号和执行时间。
          </DialogDescription>
        </DialogHeader>
        <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
        <div className="space-y-3">
          {!editing ? (
            <label className="block space-y-1 text-sm">
              站点标识（英文字母、数字或短横线）
              <Input
                value={siteCode}
                onChange={(e) => setSiteCode(e.target.value)}
                placeholder="例如：demo-site"
              />
            </label>
          ) : null}
          <label className="block space-y-1 text-sm">
            站点名称
            <Input
              value={name}
              onChange={(e) => setName(e.target.value)}
              placeholder="例如：我的社区"
            />
          </label>
          <label className="block space-y-1 text-sm">
            站点地址
            <Input
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              placeholder="https://example.com"
            />
          </label>
          <div className="grid gap-3 sm:grid-cols-2">
            <label className="space-y-1 text-sm">
              站点任务用途
              <SearchableNativeSelect
                className={selectClass}
                value={templateType}
                onChange={(e) => setTemplateType(e.target.value)}
              >
                <option value="">请选择</option>
                {(dicts.data?.checkin_template_type ?? []).map((option) => (
                  <option key={option.value} value={option.value}>
                    {option.label}
                  </option>
                ))}
              </SearchableNativeSelect>
            </label>
            <label className="space-y-1 text-sm">
              如何操作网站
              <SearchableNativeSelect
                className={selectClass}
                value={executorType}
                onChange={(e) => setExecutorType(e.target.value)}
              >
                <option value="">请选择</option>
                {(dicts.data?.checkin_executor_type ?? []).map((option) => (
                  <option key={option.value} value={option.value}>
                    {option.label}
                  </option>
                ))}
              </SearchableNativeSelect>
            </label>
          </div>
          <p className="text-muted-foreground text-xs leading-relaxed">
            有明确的接口地址时选择 HTTP
            请求；需要操作网页时选择浏览器。登录奖励和签到是网站任务的具体用途。
          </p>
          <details className="border-border rounded-lg border p-3">
            <summary className="cursor-pointer text-sm font-medium">
              高级选项：时区、日期划分与额外域名
            </summary>
            <div className="mt-3 grid gap-3 sm:grid-cols-2">
              <label className="space-y-1 text-sm">
                业务时区
                <Input
                  value={businessTimezone}
                  onChange={(e) => setBusinessTimezone(e.target.value)}
                />
              </label>
              <label className="space-y-1 text-sm">
                新的一天从几点开始
                <Input
                  type="time"
                  step={1}
                  value={dayResetAt}
                  onChange={(e) => setDayResetAt(e.target.value)}
                  placeholder="04:00"
                />
              </label>
            </div>
            <label className="mt-3 block space-y-1 text-sm">
              额外允许访问的来源（每行一个，可空）
              <Textarea
                rows={2}
                value={originsText}
                onChange={(event) => setOriginsText(event.target.value)}
                placeholder={'https://example.com\nhttps://www.example.com'}
              />
            </label>
            <p className="text-muted-foreground mt-2 text-xs leading-relaxed">
              站点地址的来源会自动加入，无需重复填写。只有访问其他域名时才需添加，使用 HTTPS
              地址且不含路径；清空后仅保留站点自身来源。
            </p>
          </details>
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
              {save.pending ? '保存中…' : editing ? '保存站点' : '创建站点'}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

export function AccountEditorDialog({
  siteId,
  account,
  onClose,
  onSaved,
}: {
  siteId: string;
  account: CheckinAccount | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const editing = account !== null;
  const [currentAccount, setCurrentAccount] = useState(account);
  const [label, setLabel] = useState(account?.label ?? '');
  const [expectedSubject, setExpectedSubject] = useState(account?.expectedSubject ?? '');
  const [authType, setAuthType] = useState<'COOKIE_IMPORT' | 'DEVICE_CODE'>(
    account?.authType === 'DEVICE_CODE' ? 'DEVICE_CODE' : 'COOKIE_IMPORT',
  );
  const [providerId, setProviderId] = useState(account?.providerId ?? '');
  const [useProxyPool, setUseProxyPool] = useState(account?.useProxyPool ?? false);
  const [proxyGroupId, setProxyGroupId] = useState(account?.proxyGroupId ?? '');
  const [userAgent, setUserAgent] = useState('');
  const [enabled, setEnabled] = useState(account?.enabled ?? true);
  const routeChanged = Boolean(
    currentAccount &&
    (useProxyPool !== currentAccount.useProxyPool ||
      (useProxyPool && proxyGroupId !== currentAccount.proxyGroupId)),
  );
  const routeNeedsRevoke = routeChanged && currentAccount?.sessionHealth !== 'REVOKED';
  const revoke = useJobCommand<CheckinAccount, [string]>({
    action: 'update',
    freezeIntent: true,
    run: async (requestId, signal, reason) => {
      if (!currentAccount) throw new Error('账号尚未加载');
      const result = await checkinApi.revokeSession(
        currentAccount.id,
        { expectedVersion: currentAccount.version, requestId, reason },
        { signal },
      );
      if (!result.data) throw new Error('撤销响应缺失');
      return result.data;
    },
    onSuccess: (data) => {
      setCurrentAccount(data);
      setEnabled(false);
    },
  });
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['checkin_auth_type']), []));
  const providers = useJobRead(
    useCallback(
      async (signal) => {
        if (authType !== 'DEVICE_CODE') return [];
        const result = await checkinApi.providers({ pageNum: 1, pageSize: 100 }, { signal });
        return requireCheckinPage(result.data).records;
      },
      [authType],
    ),
  );
  const proxyGroups = useJobRead(
    useCallback(async (signal) => {
      const result = await checkinApi.proxyGroups({ pageNum: 1, pageSize: 100 }, { signal });
      return requireCheckinPage(result.data).records;
    }, []),
  );
  const siteDetail = useJobRead(
    useCallback(
      async (signal) => {
        if (!siteId) throw new Error('未选择站点，无法配置账号');
        const result = await checkinApi.site(siteId, { signal });
        if (!result.data) throw new Error('站点信息读取失败');
        return result.data;
      },
      [siteId],
    ),
  );
  const executorType = siteDetail.data?.executorType;
  const siteReady =
    !siteDetail.loading &&
    !siteDetail.error &&
    Number.isFinite(siteDetail.data?.version) &&
    (executorType === 'HTTP' || executorType === 'BROWSER');
  const siteAdapterType =
    account?.authType === authType && account.siteAdapterType
      ? account.siteAdapterType
      : authType === 'DEVICE_CODE'
        ? 'HTTP_BEARER'
        : executorType === 'BROWSER'
          ? 'BROWSER_COOKIE'
          : executorType === 'HTTP'
            ? 'HTTP_COOKIE'
            : '';

  const save = useJobCommand<CheckinAccount, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const trimmedLabel = label.trim();
      const trimmedSubject = expectedSubject.trim();
      if (!trimmedLabel) throw new Error('账号标签必填');
      if (!trimmedSubject) throw new Error('预期身份必填（用于核验登录对象）');
      if (!siteReady || !siteAdapterType) throw new Error('请先读取站点的执行方式，再保存账号');
      if (authType === 'DEVICE_CODE') {
        if (executorType === 'BROWSER') throw new Error('浏览器站点请使用 Cookie 导入');
        if (!providerId) throw new Error('请选择设备码授权服务');
        if (
          providers.loading ||
          providers.error ||
          !providers.data?.some((provider) => provider.id === providerId && provider.enabled)
        )
          throw new Error('请选择已启用的授权服务，读取失败时请重试');
      }
      if (useProxyPool && !proxyGroupId.trim())
        throw new Error('启用代理池时必须选择代理分组；不使用请关闭开关');
      if (editing) {
        if (currentAccount === null || currentAccount.version === undefined)
          throw new Error('账号版本缺失，请刷新后重试');
        if (routeNeedsRevoke) throw new Error('更换代理路线前请先明确撤销会话');
        if (routeChanged && enabled)
          throw new Error('新代理路线须以停用状态保存，随后重新授权再启用');
        const result = await checkinApi.saveAccount(currentAccount.id, {
          expectedVersion: currentAccount.version,
          label: trimmedLabel,
          expectedSubject: trimmedSubject,
          authType,
          ...(authType === 'DEVICE_CODE' ? { providerId } : {}),
          siteAdapterType,
          useProxyPool,
          ...(useProxyPool ? { proxyGroupId } : {}),
          ...(userAgent.trim() ? { userAgent: userAgent.trim() } : {}),
          enabled,
        });
        if (!result.data) throw new Error('保存响应缺失');
        return result.data;
      }
      const siteVersion = siteDetail.data?.version;
      if (siteVersion === undefined || !Number.isFinite(siteVersion))
        throw new Error('站点版本未就绪，请等待站点信息读取完成或重试');
      const result = await checkinApi.createAccount({
        siteId: String(siteId),
        expectedSiteVersion: siteVersion,
        label: trimmedLabel,
        expectedSubject: trimmedSubject,
        authType,
        ...(authType === 'DEVICE_CODE' ? { providerId } : {}),
        siteAdapterType,
        useProxyPool,
        ...(useProxyPool ? { proxyGroupId } : {}),
        ...(userAgent.trim() ? { userAgent: userAgent.trim() } : {}),
        ...(enabled === false ? { enabled: false } : {}),
      });
      if (!result.data) throw new Error('创建响应缺失');
      return result.data;
    },
    onSuccess: () => {
      onSaved();
      onClose();
    },
  });

  const authOptions = dicts.data?.checkin_auth_type ?? [
    { value: 'COOKIE_IMPORT', label: 'COOKIE_IMPORT（Cookie 导入）' },
    { value: 'DEVICE_CODE', label: 'DEVICE_CODE（设备码授权）' },
  ];

  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-2xl">
        <DialogHeader>
          <DialogTitle>{editing ? '编辑账号' : '新建账号'}</DialogTitle>
          <DialogDescription>
            {editing
              ? '在这里修改账号信息；登录凭据在账号列表的授权入口单独管理。'
              : '先创建账号，再在账号列表点击“Cookie 导入”或“设备码授权”完成登录。'}
          </DialogDescription>
        </DialogHeader>
        <div className="space-y-3">
          <label className="block space-y-1 text-sm">
            账号标签
            <Input value={label} onChange={(e) => setLabel(e.target.value)} />
          </label>
          <label className="block space-y-1 text-sm">
            预期身份（登录后核验对象）
            <Input value={expectedSubject} onChange={(e) => setExpectedSubject(e.target.value)} />
            <span className="text-muted-foreground text-xs">
              填写目标网站登录后的账号标识，须与操作流程读取的身份一致。
            </span>
          </label>
          <div className="grid gap-3 sm:grid-cols-2">
            <label className="space-y-1 text-sm">
              授权方式
              <SearchableNativeSelect
                className={selectClass}
                value={authType}
                onChange={(e) =>
                  setAuthType(e.target.value === 'DEVICE_CODE' ? 'DEVICE_CODE' : 'COOKIE_IMPORT')
                }
              >
                {authOptions.map((option) => (
                  <option
                    key={option.value}
                    value={option.value}
                    disabled={executorType === 'BROWSER' && option.value === 'DEVICE_CODE'}
                  >
                    {option.label}
                  </option>
                ))}
              </SearchableNativeSelect>
            </label>
            {authType === 'DEVICE_CODE' ? (
              <label className="space-y-1 text-sm">
                授权服务
                <SearchableNativeSelect
                  className={selectClass}
                  value={providerId}
                  onChange={(e) => setProviderId(e.target.value)}
                >
                  <option value="">请选择已启用的授权服务</option>
                  {(providers.data ?? []).map((provider) => (
                    <option key={provider.id} value={provider.id} disabled={!provider.enabled}>
                      {provider.name}
                    </option>
                  ))}
                </SearchableNativeSelect>
              </label>
            ) : null}
            <label className="flex items-center gap-2 pt-6 text-sm">
              <input
                type="checkbox"
                checked={useProxyPool}
                disabled={revoke.pending || revoke.retained}
                onChange={(e) => setUseProxyPool(e.target.checked)}
              />
              使用代理池
            </label>
          </div>
          <p className="text-muted-foreground text-xs">
            {authType === 'COOKIE_IMPORT'
              ? '会话验证方式按站点自动匹配。创建后点击“Cookie 导入”，将目标网站的 Cookie 填入“Cookie 请求头”。'
              : '设备码授权需要网站支持设备码流程，不适用于普通网页第三方登录。'}
          </p>
          {authType === 'DEVICE_CODE' ? (
            <AdminLoadNotice
              error={providers.error}
              hasData={Boolean(providers.data)}
              onRetry={providers.reload}
            />
          ) : null}
          {useProxyPool ? (
            <label className="block space-y-1 text-sm">
              代理分组
              <SearchableNativeSelect
                className={selectClass}
                value={proxyGroupId}
                disabled={revoke.pending || revoke.retained}
                onChange={(e) => setProxyGroupId(e.target.value)}
              >
                <option value="">请选择分组</option>
                {(proxyGroups.data ?? [])
                  .filter((group) => !group.archivedAt)
                  .map((group) => (
                    <option key={group.id} value={group.id}>
                      {group.name}
                    </option>
                  ))}
              </SearchableNativeSelect>
            </label>
          ) : null}
          <label className="block space-y-1 text-sm">
            User-Agent（可空；仅本次提交）
            <Input
              value={userAgent}
              onChange={(e) => setUserAgent(e.target.value)}
              placeholder="留空不修改"
            />
          </label>
          {editing ? (
            <label className="block space-y-1 text-sm">
              启用状态
              <SearchableNativeSelect
                className={selectClass}
                disabled={routeChanged}
                value={routeChanged ? 'false' : enabled ? 'true' : 'false'}
                onChange={(e) => setEnabled(e.target.value === 'true')}
              >
                <option value="true">启用</option>
                <option value="false">停用</option>
              </SearchableNativeSelect>
            </label>
          ) : null}
          {routeChanged ? (
            <div className="space-y-2 rounded-md border p-3 text-sm">
              <p>
                更换代理路线须先撤销旧会话，再以停用状态保存新路线，重新授权后启用。活动执行或待核验执行占用账号时，服务端会拒绝改路。
              </p>
              {routeNeedsRevoke ? (
                <JobConfirmAction
                  label="撤销会话后更换路线"
                  title="撤销当前账号会话"
                  description="撤销凭据并停用账号，保留旧代理路线；成功后才能保存新路线。"
                  requireReason
                  reasonMaxLength={512}
                  danger
                  retained={revoke.retained}
                  errorMessage={revoke.error}
                  onConfirm={revoke.submit}
                />
              ) : (
                <p role="status">旧会话已撤销；请保存新路线，再重新授权。</p>
              )}
            </div>
          ) : null}
          <div className="space-y-1">
            {siteDetail.loading ? (
              <p role="status" className="text-muted-foreground text-xs">
                正在读取站点配置…
              </p>
            ) : null}
            {siteDetail.error ? (
              <p className="text-destructive text-sm">
                {siteDetail.error}
                <Button
                  variant="outline"
                  size="sm"
                  className="ml-2"
                  onClick={siteDetail.reload}
                  disabled={siteDetail.loading}
                >
                  重试读取
                </Button>
              </p>
            ) : null}
            {!siteDetail.loading && !siteDetail.error && siteDetail.data && !siteReady ? (
              <p role="alert" className="text-destructive text-sm">
                站点执行方式或版本不可用，请检查站点配置。
              </p>
            ) : null}
          </div>
          <div className="flex items-center gap-3">
            <Button
              onClick={() => save.submit()}
              disabled={
                save.pending ||
                revoke.pending ||
                revoke.retained ||
                routeNeedsRevoke ||
                !siteReady ||
                (authType === 'DEVICE_CODE' &&
                  (executorType === 'BROWSER' || providers.loading || Boolean(providers.error)))
              }
            >
              {save.pending ? '保存中…' : editing ? '保存账号' : '创建账号'}
            </Button>
            <Button variant="outline" onClick={onClose} disabled={save.pending}>
              取消
            </Button>
            {save.error ? <span className="text-destructive text-sm">{save.error}</span> : null}
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

export function CookieImportDialog({
  account,
  onClose,
  onDone,
}: {
  account: CheckinAccount;
  onClose: () => void;
  onDone: () => void;
}) {
  const [targetOrigin, setTargetOrigin] = useState('');
  const [header, setHeader] = useState('');
  const [storageText, setStorageText] = useState('');
  const site = useJobRead(
    useCallback(
      async (signal) => {
        const result = await checkinApi.site(account.siteId, { signal });
        if (!result.data) throw new Error('站点信息响应缺失');
        return result.data;
      },
      [account.siteId],
    ),
  );
  const browser = site.data?.executorType === 'BROWSER';
  const needsWorkflow = Boolean(site.data && !site.data.publishedWorkflowId);
  const save = useJobCommand<CheckinAuthAttempt, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const trimmedOrigin = targetOrigin.trim();
      if (!trimmedOrigin) throw new Error('目标来源必填');
      if (!header.trim()) throw new Error('Cookie 请求头必填');
      if (!site.data) throw new Error('请先读取站点配置');
      if (needsWorkflow) throw new Error('请先发布站点的操作流程，再导入 Cookie');
      const browserStorage =
        browser && storageText.trim()
          ? parseBrowserStorage(storageText, site.data.allowedOrigins)
          : undefined;
      const result = await checkinApi.cookieImport(account.id, {
        targetOrigin: trimmedOrigin,
        header: header.trim(),
        ...(browserStorage ? { browserStorage } : {}),
      });
      if (!result.data) throw new Error('导入响应缺失');
      if (result.data.state !== 'VERIFIED') {
        throw new Error(
          `Cookie 未通过会话校验（${result.data.failureCode || result.data.state}）。请检查操作流程、预期身份与代理连接后重试。`,
        );
      }
      return result.data;
    },
    onSuccess: () => {
      onDone();
      onClose();
    },
  });
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open && !save.pending) onClose();
      }}
    >
      <DialogContent className="max-h-[90dvh] min-w-0 overflow-x-hidden overflow-y-auto sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>导入 Cookie — {account.label}</DialogTitle>
          <DialogDescription>
            填写目标网站登录后的会话。凭据加密存储且不回显，通过身份校验后才会生效。
          </DialogDescription>
        </DialogHeader>
        <AdminLoadNotice error={site.error} hasData={Boolean(site.data)} onRetry={site.reload} />
        {needsWorkflow ? (
          <p role="status" className="bg-muted text-muted-foreground rounded-lg p-3 text-sm">
            请先发布站点的操作流程，再导入 Cookie。流程中的身份检查用于确认当前登录账号。
          </p>
        ) : null}
        <div className="min-w-0 space-y-3">
          <label className="block min-w-0 space-y-1 text-sm">
            目标来源
            <Input
              value={targetOrigin}
              disabled={save.pending}
              onChange={(e) => setTargetOrigin(e.target.value)}
              placeholder="https://example.com"
            />
            <span className="text-muted-foreground text-xs">
              填 Cookie 所属网站的协议和域名，不含页面路径。
            </span>
          </label>
          <label className="block min-w-0 space-y-1 text-sm">
            Cookie 请求头
            <Textarea
              className="field-sizing-fixed min-w-0"
              rows={4}
              value={header}
              disabled={save.pending}
              onChange={(e) => setHeader(e.target.value)}
              placeholder="sessionid=…; token=…"
            />
            <span className="text-muted-foreground text-xs">
              从浏览器 Network → 请求标头复制 Cookie 的值，不带 Cookie:
              前缀；各项用分号分隔，不要手动换行。
            </span>
          </label>
          {browser ? (
            <label className="block min-w-0 space-y-1 text-sm">
              浏览器本地存储（可选 JSON，最多 256 KiB）
              <Textarea
                className="field-sizing-fixed min-w-0"
                rows={4}
                value={storageText}
                disabled={save.pending}
                onChange={(e) => setStorageText(e.target.value)}
                placeholder={
                  '{"origins":[{"origin":"https://example.com","localStorage":[{"name":"key","value":"value"}]}]}'
                }
              />
              <span className="text-muted-foreground text-xs">
                不确定时留空，无需填写示例。仅在网站依赖 localStorage
                登录状态时导入允许来源的数据；最多 32 个来源、每来源 200 个键。
              </span>
            </label>
          ) : null}
          <div className="flex flex-wrap items-center gap-3">
            <Button
              onClick={() => save.submit()}
              disabled={save.pending || !site.data || Boolean(site.error) || needsWorkflow}
            >
              {save.pending ? '导入中…' : '提交导入'}
            </Button>
            <Button variant="outline" onClick={onClose} disabled={save.pending}>
              取消
            </Button>
            {save.error ? <span className="text-destructive text-sm">{save.error}</span> : null}
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}

/** 授权尝试轮询视图：间隔 >= max(Provider intervalSeconds, 2s)；终态停止并保留进度；
 * VERIFIED 才是成功；瞬时读取失败按原间隔退避重试，不中断轮询。 */
function AuthAttemptPoller({
  attemptId,
  onTerminal,
}: {
  attemptId: string;
  onTerminal: (finalState: string) => void;
}) {
  const dicts = useJobRead(useCallback(() => fetchDictOptions(['checkin_auth_state']), []));
  const [data, setData] = useState<CheckinAuthAttempt | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [now, setNow] = useState(() => Date.now());

  useEffect(() => {
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    // Provider 已确认的间隔跨 tick 保留：瞬时读取失败/缺 verification 不退避到更快的间隔。
    let confirmedInterval: number | null = null;
    const controller = new AbortController();
    const tick = async () => {
      let observed: number | null | undefined = null;
      try {
        const result = await checkinApi.authAttempt(attemptId, {
          signal: controller.signal,
        });
        if (cancelled) return;
        if (!result.data) throw new Error('授权尝试响应缺失');
        setData(result.data);
        setError(null);
        observed = result.data.verification?.intervalSeconds ?? null;
        if (!ACTIVE_AUTH_STATES.has(result.data.state)) {
          onTerminal(result.data.state);
          return;
        }
      } catch (err) {
        if (cancelled) return;
        setError(err instanceof Error ? err.message : '授权状态读取失败');
      }
      confirmedInterval = confirmedPollInterval(observed, confirmedInterval);
      timer = setTimeout(tick, pollDelaySeconds(confirmedInterval) * 1000);
    };
    tick();
    return () => {
      cancelled = true;
      controller.abort();
      if (timer) clearTimeout(timer);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [attemptId]);

  useEffect(() => {
    const ticker = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(ticker);
  }, []);

  const providerId = data?.providerId ?? null;
  const provider = useJobRead(
    useCallback(
      async (signal) => {
        if (!providerId) return null;
        const result = await checkinApi.providerDetail(providerId, { signal });
        return result.data ?? null;
      },
      [providerId],
    ),
  );

  const expiresAt = data?.verification?.expiresAt ?? data?.expiresAt ?? null;
  const remainingSeconds =
    expiresAt && data && ACTIVE_AUTH_STATES.has(data.state)
      ? Math.max(0, Math.floor((Date.parse(expiresAt) - now) / 1000))
      : null;

  const cancel = useJobCommand<CheckinAuthAttempt | null, []>({
    action: 'update',
    // 同一取消意图冻结 requestId 与目标 attempt：重试不换新意图，跨 attempt 由 key={attemptId} 重挂载隔离。
    freezeIntent: true,
    run: async (requestId, signal) => {
      const result = await checkinApi.cancelAuthAttempt(attemptId, { requestId }, { signal });
      const attempt = result.data ?? null;
      // 响应缺失终态=命令失败（缺失≠取消已提交）：报错保持弹窗，轮询继续重读真实状态。
      cancelOutcome(attempt?.state);
      return attempt;
    },
    // 终态以后端返回的 Attempt.state 为准（服务可能已 VERIFIED 竞态）。
    onSuccess: (result) => onTerminal(cancelOutcome(result?.state)),
  });
  return (
    <div className="space-y-3">
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      {data ? (
        <InfoList gap="sm">
          {provider.data?.name || data.providerId ? (
            <InfoRow label="Provider">{provider.data?.name ?? data.providerId}</InfoRow>
          ) : null}
          <InfoRow label="状态">
            <JobEnum value={data.state} options={dicts.data?.checkin_auth_state} />
          </InfoRow>
          {data.verification?.userCode ? (
            <InfoRow label="用户码">
              <code className="font-mono">{data.verification.userCode}</code>
            </InfoRow>
          ) : null}
          {data.verification?.verificationUri ? (
            <InfoRow label="验证地址">
              <span className="break-all">{data.verification.verificationUri}</span>
            </InfoRow>
          ) : null}
          {data.verification?.verificationUriComplete ? (
            <InfoRow label="完整验证链接">
              <span className="break-all">{data.verification.verificationUriComplete}</span>
            </InfoRow>
          ) : null}
          {remainingSeconds !== null ? (
            <InfoRow label="到期倒计时">
              {remainingSeconds > 0
                ? `${Math.floor(remainingSeconds / 60)}:${String(remainingSeconds % 60).padStart(2, '0')}`
                : '已到期，等待终态确认'}
            </InfoRow>
          ) : null}
          {data.expiresAt ? <InfoRow label="过期时刻">{data.expiresAt}</InfoRow> : null}
          {data.failureCode ? <InfoRow label="失败码">{data.failureCode}</InfoRow> : null}
        </InfoList>
      ) : (
        <p role="status">正在读取授权状态…</p>
      )}
      {error ? <p className="text-destructive text-sm">{error}</p> : null}
      {data && ACTIVE_AUTH_STATES.has(data.state) ? (
        <div className="flex items-center gap-2">
          <Button
            variant="outline"
            size="sm"
            onClick={() => cancel.submit()}
            disabled={cancel.pending}
          >
            {cancel.pending ? '取消中…' : '取消授权'}
          </Button>
          {cancel.error ? <span className="text-destructive text-sm">{cancel.error}</span> : null}
          <span className="text-muted-foreground text-xs">
            每{' '}
            {Math.max(
              data.verification?.intervalSeconds ?? AUTH_POLL_MIN_INTERVAL_SECONDS,
              AUTH_POLL_MIN_INTERVAL_SECONDS,
            )}{' '}
            秒轮询一次；关闭弹窗即停止轮询。
          </span>
        </div>
      ) : null}
    </div>
  );
}

export function DeviceCodeDialog({
  account,
  onClose,
  onDone,
}: {
  account: CheckinAccount;
  onClose: () => void;
  onDone: () => void;
}) {
  const [attemptId, setAttemptId] = useState<string | null>(null);
  const [recovering, setRecovering] = useState(true);
  const [recoveryError, setRecoveryError] = useState<string | null>(null);
  const [recoveryNonce, setRecoveryNonce] = useState(0);
  const start = useJobCommand<CheckinAuthAttempt, []>({
    action: 'update',
    // 同一授权意图冻结 requestId 与 expectedVersion：重试不换新意图，账号换人靠 callsite key 重挂载。
    freezeIntent: true,
    run: async (requestId, signal) => {
      if (account.version === undefined) throw new Error('账号版本缺失，请刷新后重试');
      const result = await checkinApi.startAuthorization(
        account.id,
        {
          requestId,
          expectedVersion: account.version,
        },
        { signal },
      );
      if (!result.data) throw new Error('发起授权响应缺失');
      return result.data;
    },
    onSuccess: (attempt) => {
      if (attempt && attempt.id) setAttemptId(attempt.id);
    },
  });
  const handleTerminal = useCallback(
    (finalState: string) => {
      // VERIFIED 才是成功；其余终态保留进度展示，由用户决定关闭或重新打开。
      if (finalState === 'VERIFIED') onDone();
    },
    [onDone],
  );
  // account.id 变化时清空本地状态：过期 attempt/恢复标记不得覆盖新账号的恢复结果。
  useEffect(() => {
    setAttemptId(null);
    setRecovering(true);
    setRecoveryError(null);
  }, [account.id]);
  // 重开先恢复：GET active（requester 限）命中当前代未过期活动 attempt 则直接接管，不再重发；
  // 读取异常只展示可重试的恢复错误，绝不发起新授权覆盖既有活动尝试；仅明确 data=null 才发起。
  useEffect(() => {
    if (attemptId) return;
    let cancelled = false;
    const controller = new AbortController();
    setRecovering(true);
    setRecoveryError(null);
    (async () => {
      try {
        let outcome: { data?: AuthAttemptLike | null; error?: unknown };
        try {
          const active = await checkinApi.activeAuthorization(account.id, {
            signal: controller.signal,
          });
          if (cancelled) return;
          // 响应载荷缺失（data undefined）不是明确 null：归入可重试恢复，绝不当“无活动”发起。
          outcome =
            active.data === null || active.data?.id
              ? { data: active.data }
              : { error: new Error('授权活动状态响应缺失') };
        } catch (err) {
          if (cancelled) return;
          outcome = { error: err };
        }
        if (cancelled) return;
        const decision = authRecoveryDecision(outcome);
        if (decision === 'adopt') {
          setAttemptId(outcome.data?.id ?? null);
        } else if (decision === 'retry') {
          const err = outcome.error;
          setRecoveryError(err instanceof Error ? err.message : '恢复检查失败');
        } else {
          await start.submit();
        }
      } finally {
        if (!cancelled) setRecovering(false);
      }
    })();
    return () => {
      cancelled = true;
      controller.abort();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [account.id, attemptId, recoveryNonce]);
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="sm:max-w-xl">
        <DialogHeader>
          <DialogTitle>设备码授权 — {account.label}</DialogTitle>
        </DialogHeader>
        <p className="text-muted-foreground text-xs">
          在验证页完成登录后回到此处。重开时先恢复进行中的授权（同一活动尝试直接接管，不重发）；恢复读取失败只提供重试，不新建授权；无活动时才发起。
          授权发起按意图去重（requestId 复用），关闭弹窗会停止轮询。
        </p>
        <div className="space-y-3">
          {start.error ? (
            <div className="flex items-center gap-2">
              <span className="text-destructive text-sm">{start.error}</span>
              <Button
                size="sm"
                variant="outline"
                onClick={() => start.submit()}
                disabled={start.pending}
              >
                重试发起
              </Button>
            </div>
          ) : null}
          {recoveryError ? (
            <div className="flex items-center gap-2">
              <span className="text-destructive text-sm">{recoveryError}</span>
              <Button
                size="sm"
                variant="outline"
                onClick={() => setRecoveryNonce((value) => value + 1)}
                disabled={recovering}
              >
                重试恢复
              </Button>
            </div>
          ) : null}
          {recovering ? <p role="status">正在检查进行中的授权…</p> : null}
          {start.pending && !attemptId ? <p role="status">正在发起授权…</p> : null}
          {attemptId ? (
            <AuthAttemptPoller key={attemptId} attemptId={attemptId} onTerminal={handleTerminal} />
          ) : null}
          <Button variant="outline" onClick={onClose}>
            {attemptId ? '关闭（停止轮询）' : '取消'}
          </Button>
        </div>
      </DialogContent>
    </Dialog>
  );
}
