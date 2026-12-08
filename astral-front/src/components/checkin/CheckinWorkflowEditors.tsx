/** 签到工作流与代理写路径：草稿保存/静态校验/发布、代理分组与节点编辑/归档/异步探测。 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useState, type RefObject } from 'react';
import { Send, ShieldCheck } from 'lucide-react';
import { fetchDictOptions } from '@/api/dict';
import {
  checkinApi,
  type CheckinProxyGroup,
  type CheckinProxyGroupSettings,
  type CheckinProxyNode,
  type CheckinWorkflow,
  type CheckinWorkflowValidateReport,
} from '@/api/checkin';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { ActionIcon } from '@/components/action-icon';
import { useJobRead } from '../job/JobReadTable';
import { useJobCommand } from '../job/useJobCommand';
import { JobConfirmAction } from '../job/JobConfirmAction';

const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

/** 校验报告渲染：有效/无效 + path/code 明细，不猜测未返回的内容。 */
function ValidateReportView({ report }: { report: CheckinWorkflowValidateReport }) {
  return (
    <div className="rounded-lg border p-3 text-sm">
      <p className={report.valid ? 'text-[color:var(--color-success)]' : 'text-destructive'}>
        {report.valid ? '静态校验通过' : '静态校验未通过'}
      </p>
      {(report.errors ?? []).length > 0 ? (
        <ul className="mt-2 space-y-1">
          {(report.errors ?? []).map((error, index) => (
            <li key={index} className="font-mono text-xs">
              {error.path || '(root)'}: {error.code}
            </li>
          ))}
        </ul>
      ) : null}
    </div>
  );
}

export function WorkflowEditorDialog({
  site,
  onClose,
  onSaved,
}: {
  site: { id: string; version: number; executorType: string };
  onClose: () => void;
  onSaved: () => void;
}) {
  const [executorType, setExecutorType] = useState(site.executorType || '');
  const [contentText, setContentText] = useState('');
  const [report, setReport] = useState<CheckinWorkflowValidateReport | null>(null);
  const save = useJobCommand<CheckinWorkflow, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      if (!executorType.trim()) throw new Error('执行器类型必填');
      let content: unknown;
      try {
        content = JSON.parse(contentText);
      } catch {
        throw new Error('工作流内容必须是合法 JSON（与后端 DSL schemaVersion 一致的结构化内容）');
      }
      const result = await checkinApi.saveWorkflowDraft(site.id, {
        expectedSiteVersion: site.version,
        executorType: executorType.trim(),
        content,
      });
      if (!result.data) throw new Error('草稿保存响应缺失');
      return result.data;
    },
    onSuccess: () => {
      setReport(null);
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
          <DialogTitle>保存工作流草稿 — 站点 {site.id}</DialogTitle>
        </DialogHeader>
        <p className="text-muted-foreground text-xs">
          保存携带 expectedSiteVersion={site.version}；草稿保存后先校验再发布，发布才对账号生效。
        </p>
        <div className="space-y-3">
          <label className="block space-y-1 text-sm">
            执行器类型
            <Input value={executorType} onChange={(e) => setExecutorType(e.target.value)} />
          </label>
          <label className="block space-y-1 text-sm">
            工作流内容（结构化 JSON）
            <Textarea
              rows={10}
              className="font-mono text-xs"
              value={contentText}
              onChange={(e) => setContentText(e.target.value)}
              placeholder={'{\n  "schemaVersion": 1,\n  "steps": []\n}'}
            />
          </label>
          <div className="flex items-center gap-3">
            <Button onClick={() => save.submit()} disabled={save.pending}>
              {save.pending ? '保存中…' : '保存草稿'}
            </Button>
            <Button variant="outline" onClick={onClose} disabled={save.pending}>
              关闭
            </Button>
            {save.error ? <span className="text-destructive text-sm">{save.error}</span> : null}
          </div>
          {report ? <ValidateReportView report={report} /> : null}
        </div>
      </DialogContent>
    </Dialog>
  );
}

export function WorkflowActions({
  workflow,
  site,
  disabled,
  onChanged,
}: {
  workflow: CheckinWorkflow;
  site: { id: string; version: number };
  disabled?: boolean;
  onChanged: () => void;
}) {
  const [report, setReport] = useState<CheckinWorkflowValidateReport | null>(null);
  const validate = useJobCommand({
    action: 'other',
    run: async (_requestId, _signal) => {
      const result = await checkinApi.workflowValidate(workflow.id);
      if (!result.data) throw new Error('校验响应缺失');
      setReport(result.data);
      return result.data;
    },
  });
  const publish = useJobCommand<CheckinWorkflow, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const result = await checkinApi.workflowPublish(workflow.id, {
        expectedSiteVersion: site.version,
      });
      if (!result.data) throw new Error('发布响应缺失');
      return result.data;
    },
    onSuccess: () => {
      setReport(null);
      onChanged();
    },
  });
  return (
    <div className="space-y-2">
      <div className="flex flex-wrap items-center gap-2">
        <ActionIcon
          label="静态校验"
          icon={<ShieldCheck className="size-4" />}
          onClick={() => validate.submit()}
          disabled={validate.pending}
        />
        <JobConfirmAction
          label="发布"
          icon={<Send className="size-4" />}
          title={'发布工作流版本 ' + workflow.versionNo}
          description="发布后站点账号按该版本执行；回滚需发布更早版本，没有一键撤销。"
          confirmLabel="发布"
          disabled={disabled || publish.pending}
          errorMessage={publish.error}
          onConfirm={() => publish.submit()}
        />
        {validate.error ? <span className="text-destructive text-xs">{validate.error}</span> : null}
        {publish.error ? <span className="text-destructive text-xs">{publish.error}</span> : null}
      </div>
      {report ? <ValidateReportView report={report} /> : null}
    </div>
  );
}

export function ProxyGroupEditorDialog({
  group,
  onClose,
  onSaved,
}: {
  group: CheckinProxyGroup | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const groupId = group?.id;
  const groupVersion = group?.version;
  const settings = useJobRead(
    useCallback(
      async (signal) => {
        if (!groupId) return null;
        const result = await checkinApi.proxyGroupSettings(groupId, { signal });
        if (!result.data || result.data.id !== groupId) throw new Error('代理分组详情缺失，请重试');
        if (groupVersion !== undefined && result.data.version < groupVersion)
          throw new Error('代理分组详情已过期，请重试');
        return result.data;
      },
      [groupId, groupVersion],
    ),
  );
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>
            {group?.archivedAt ? '重新启用代理分组' : group ? '编辑代理分组' : '新建代理分组'}
          </DialogTitle>
        </DialogHeader>
        {group && !settings.data ? (
          settings.error ? (
            <AdminLoadNotice error={settings.error} hasData={false} onRetry={settings.reload} />
          ) : (
            <AdminLoadingNotice label="正在读取代理分组配置…" />
          )
        ) : (
          <ProxyGroupForm
            key={group ? `${group.id}:${settings.data?.version}` : 'new'}
            group={group ? settings.data : null}
            restoring={Boolean(group?.archivedAt)}
            onClose={onClose}
            onSaved={onSaved}
          />
        )}
      </DialogContent>
    </Dialog>
  );
}

function ProxyGroupForm({
  group,
  restoring,
  onClose,
  onSaved,
}: {
  group: CheckinProxyGroupSettings | null;
  restoring: boolean;
  onClose: () => void;
  onSaved: () => void;
}) {
  const editing = group !== null;
  const [name, setName] = useState(group?.name ?? '');
  const [strategy, setStrategy] = useState(group?.strategy ?? '');
  const [stickyScope, setStickyScope] = useState(group?.stickyScope ?? '');
  const [enabled, setEnabled] = useState(restoring || (group?.enabled ?? true));
  const [healthCheckUrl, setHealthCheckUrl] = useState(group?.healthCheckUrl ?? '');
  const dicts = useJobRead(
    useCallback(
      () => fetchDictOptions(['checkin_proxy_strategy', 'checkin_proxy_sticky_scope']),
      [],
    ),
  );
  const save = useJobCommand<CheckinProxyGroup, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const trimmedName = name.trim();
      if (!trimmedName) throw new Error('分组名称必填');
      if (trimmedName.length > 128) throw new Error('分组名称不能超过 128 个字符');
      if (!strategy) throw new Error('选择策略必选');
      if (!stickyScope) throw new Error('粘性范围必选');
      const probeUrl = healthCheckUrl.trim();
      if (enabled && !probeUrl) throw new Error('启用分组前请填写健康探测地址');
      if (probeUrl) {
        let parsed: URL;
        try {
          parsed = new URL(probeUrl);
        } catch {
          throw new Error('健康探测地址必须是有效的 HTTPS 地址');
        }
        if (
          probeUrl.length > 2048 ||
          parsed.protocol !== 'https:' ||
          (parsed.port !== '' && parsed.port !== '443') ||
          parsed.username ||
          parsed.password ||
          probeUrl.includes('?') ||
          probeUrl.includes('#') ||
          !/^[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?$/.test(parsed.hostname) ||
          parsed.hostname.includes('..')
        )
          throw new Error('健康探测地址须使用 HTTPS 和 443 端口，且不含账号、密码、查询参数或片段');
      }
      if (editing) {
        if (group === null || group.version === undefined)
          throw new Error('分组版本缺失，请刷新后重试');
        const result = await checkinApi.saveProxyGroup(
          group.id,
          {
            expectedVersion: group.version,
            name: trimmedName,
            strategy,
            stickyScope,
            enabled,
            ...(probeUrl === (group.healthCheckUrl ?? '')
              ? {}
              : probeUrl
                ? { healthCheckUrl: probeUrl }
                : { clearHealthCheckUrl: true }),
          },
          restoring,
        );
        if (!result.data) throw new Error('保存响应缺失');
        return result.data;
      }
      const result = await checkinApi.createProxyGroup({
        name: trimmedName,
        strategy,
        stickyScope,
        enabled,
        ...(probeUrl ? { healthCheckUrl: probeUrl } : {}),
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
    <div className="space-y-3">
      <AdminLoadNotice error={dicts.error} hasData={Boolean(dicts.data)} onRetry={dicts.reload} />
      <label className="block space-y-1 text-sm">
        名称
        <Input value={name} onChange={(e) => setName(e.target.value)} />
      </label>
      <div className="grid gap-3 sm:grid-cols-2">
        <label className="space-y-1 text-sm">
          选择策略
          <SearchableNativeSelect
            aria-label="选择策略"
            className={selectClass}
            value={strategy}
            onChange={(e) => setStrategy(e.target.value)}
          >
            <option value="">请选择</option>
            {strategy &&
            !dicts.data?.checkin_proxy_strategy?.some((option) => option.value === strategy) ? (
              <option value={strategy}>{strategy}</option>
            ) : null}
            {(dicts.data?.checkin_proxy_strategy ?? []).map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </SearchableNativeSelect>
        </label>
        <label className="space-y-1 text-sm">
          粘性范围
          <SearchableNativeSelect
            aria-label="粘性范围"
            className={selectClass}
            value={stickyScope}
            onChange={(e) => setStickyScope(e.target.value)}
          >
            <option value="">请选择</option>
            {stickyScope &&
            !dicts.data?.checkin_proxy_sticky_scope?.some(
              (option) => option.value === stickyScope,
            ) ? (
              <option value={stickyScope}>{stickyScope}</option>
            ) : null}
            {(dicts.data?.checkin_proxy_sticky_scope ?? []).map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </SearchableNativeSelect>
        </label>
      </div>
      <p className="text-muted-foreground text-xs leading-relaxed">
        轮询按顺序分配；加权随机按权重分配；延迟优先选择最近探测成功且延迟最低的健康节点，无有效延迟的排在后面。已有任务和会话保持当前节点，登录类任务建议选择持久会话。
      </p>
      <label className="block space-y-1 text-sm">
        健康探测地址
        <Input
          value={healthCheckUrl}
          onChange={(event) => setHealthCheckUrl(event.target.value)}
          placeholder="https://你的站点/health"
          aria-describedby="proxy-probe-help"
        />
      </label>
      <p id="proxy-probe-help" className="text-muted-foreground text-xs leading-relaxed">
        填写允许 HEAD 请求的公网 HTTPS 地址，使用 443
        端口且不带查询参数。服务端通过代理检测此地址，确认健康后才分配节点。停用的分组可暂时留空。
      </p>
      <label className="block space-y-1 text-sm">
        启用状态
        <SearchableNativeSelect
          aria-label="启用状态"
          className={selectClass}
          value={enabled ? 'true' : 'false'}
          disabled={restoring}
          onChange={(e) => setEnabled(e.target.value === 'true')}
        >
          <option value="true">启用</option>
          <option value="false">停用</option>
        </SearchableNativeSelect>
      </label>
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
          {save.pending ? '保存中…' : restoring ? '重新启用' : editing ? '保存分组' : '创建分组'}
        </Button>
      </div>
    </div>
  );
}

export function ProxyNodeEditorDialog({
  groupId,
  node,
  onClose,
  onSaved,
  returnFocusTo,
}: {
  groupId: string;
  node: CheckinProxyNode | null;
  onClose: () => void;
  onSaved: () => void;
  returnFocusTo?: RefObject<HTMLButtonElement | null>;
}) {
  return (
    <ProxyNodeForm
      key={node ? `${node.id}:${node.version}` : `new:${groupId}`}
      groupId={groupId}
      node={node}
      onClose={onClose}
      onSaved={onSaved}
      returnFocusTo={returnFocusTo}
    />
  );
}

function ProxyCoreNotice({ scheme }: { scheme: string }) {
  const load = useCallback((signal: AbortSignal) => checkinApi.proxyCapabilities({ signal }), []);
  const state = useJobRead(load);
  if (state.loading) return <p className="text-muted-foreground text-xs">正在检查代理运行环境…</p>;
  if (state.error)
    return <AdminLoadNotice error={state.error} hasData={false} onRetry={state.reload} />;
  return (
    <p className="text-muted-foreground text-xs leading-relaxed" role="status">
      {scheme === 'HYSTERIA2'
        ? state.data?.data?.hysteria2Available
          ? 'Hysteria2 内核已就绪。支持 TLS、Salamander 混淆和端口跳跃；服务器需能访问节点的 UDP 端口。'
          : 'Hysteria2 内核未就绪，可先保存节点。请配置支持 Hysteria2 的 Xray，并重启后端后再探测。'
        : state.data?.data?.vlessAvailable
          ? 'VLESS 内核已就绪。支持 TCP、WebSocket、gRPC，以及 TLS / Reality。'
          : 'VLESS 内核尚未配置，可先保存节点。管理员需在后端设置 ASTRAL_CHECKIN_XRAY_EXECUTABLE 为 Xray 可执行文件的绝对路径并重启，才能探测和使用。'}
    </p>
  );
}

function ProxyNodeForm({
  groupId,
  node,
  onClose,
  onSaved,
  returnFocusTo,
}: {
  groupId: string;
  node: CheckinProxyNode | null;
  onClose: () => void;
  onSaved: () => void;
  returnFocusTo?: RefObject<HTMLButtonElement | null>;
}) {
  const editing = node !== null;
  const restoring = Boolean(node?.archivedAt);
  const [scheme, setScheme] = useState(node?.scheme ?? 'HTTP');
  const [host, setHost] = useState(node?.host ?? '');
  const [port, setPort] = useState(node ? String(node.port) : '');
  const [weight, setWeight] = useState(node ? String(node.weight) : '1');
  const [enabled, setEnabled] = useState(restoring || (node?.enabled ?? true));
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [proxyUri, setProxyUri] = useState('');
  const [clearCredentials, setClearCredentials] = useState(false);
  const linked = scheme === 'VLESS' || scheme === 'HYSTERIA2';
  const linkPrefix = scheme === 'HYSTERIA2' ? 'hysteria2://' : 'vless://';
  const save = useJobCommand<CheckinProxyNode, []>({
    action: 'update',
    run: async (_requestId, _signal) => {
      const trimmedHost = host.trim();
      if (!['HTTP', 'HTTPS', 'SOCKS5', 'VLESS', 'HYSTERIA2'].includes(scheme))
        throw new Error('请选择支持的代理协议');
      if (!linked && !trimmedHost) throw new Error('主机必填');
      if (
        !linked &&
        (trimmedHost.length > 253 ||
          !/^[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?$/.test(trimmedHost) ||
          trimmedHost.includes('..'))
      )
        throw new Error('主机只填写 IPv4 地址或域名，不含协议、端口或路径');
      const portNumber = Number(port);
      if (!linked && (!Number.isInteger(portNumber) || portNumber <= 0 || portNumber > 65535))
        throw new Error('端口必须为 1-65535 的整数');
      const weightNumber = Number(weight);
      if (!Number.isInteger(weightNumber) || weightNumber <= 0 || weightNumber > 10000)
        throw new Error('权重必须为 1-10000 的整数');
      if (!linked && !clearCredentials && Boolean(username.trim()) !== Boolean(password))
        throw new Error('用户名和密码须同时填写；不需要认证时都留空');
      if (
        scheme === 'SOCKS5' &&
        !clearCredentials &&
        (new TextEncoder().encode(username.trim()).length > 255 ||
          new TextEncoder().encode(password).length > 255)
      )
        throw new Error('SOCKS5 用户名和密码各不能超过 255 个 UTF-8 字节');
      const link = proxyUri.trim();
      if (linked && !link && (restoring || node?.scheme !== scheme))
        throw new Error(`请粘贴完整的 ${linkPrefix} 分享链接`);
      const matchesProtocol =
        scheme === 'HYSTERIA2' ? /^(?:hysteria2|hy2):\/\//i.test(link) : /^vless:\/\//i.test(link);
      if (linked && link && (!matchesProtocol || link.length > 8192))
        throw new Error(`请粘贴有效的 ${linkPrefix} 分享链接，最长 8192 字符`);
      const connection = linked
        ? { ...(link ? { proxyUri: link } : {}) }
        : {
            host: trimmedHost,
            port: portNumber,
            ...(editing && clearCredentials ? { clearCredentials: true } : {}),
            ...(!clearCredentials && username.trim() ? { username: username.trim() } : {}),
            ...(!clearCredentials && password ? { password } : {}),
          };
      if (editing) {
        if (node === null || node.version === undefined)
          throw new Error('节点版本缺失，请刷新后重试');
        const result = await checkinApi.saveProxyNode(
          node.id,
          {
            expectedVersion: node.version,
            groupId: node.groupId,
            scheme,
            ...connection,
            weight: weightNumber,
            enabled,
          },
          restoring,
        );
        if (!result.data) throw new Error('保存响应缺失');
        return result.data;
      }
      const result = await checkinApi.createProxyNode({
        groupId,
        scheme,
        ...connection,
        weight: weightNumber,
        enabled,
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
      <DialogContent
        className="max-h-[90dvh] overflow-y-auto sm:max-w-lg"
        onCloseAutoFocus={(event) => {
          if (returnFocusTo?.current?.isConnected) {
            event.preventDefault();
            returnFocusTo.current.focus();
          }
        }}
      >
        <DialogHeader>
          <DialogTitle>
            {restoring ? '重新启用代理节点' : editing ? '编辑代理节点' : '新建代理节点'}
          </DialogTitle>
        </DialogHeader>
        <p className="text-muted-foreground text-xs">
          {restoring
            ? '归档已清除认证信息，请重新填写所需的分享链接或用户名和密码。重新启用后需通过健康探测才能使用。'
            : '选择代理协议，填写连接信息。保存后可在节点列表进行健康探测。'}
        </p>
        <div className="space-y-3">
          <div className="grid gap-3 sm:grid-cols-3">
            <label className="space-y-1 text-sm">
              协议
              <SearchableNativeSelect
                aria-label="协议"
                className={selectClass}
                value={scheme}
                onChange={(e) => setScheme(e.target.value)}
              >
                <option value="HTTP">HTTP</option>
                <option value="HTTPS">HTTPS</option>
                <option value="SOCKS5">SOCKS5</option>
                <option value="VLESS">VLESS</option>
                <option value="HYSTERIA2">Hysteria2</option>
                {!['HTTP', 'HTTPS', 'SOCKS5', 'VLESS', 'HYSTERIA2'].includes(scheme) ? (
                  <option value={scheme}>{scheme}</option>
                ) : null}
              </SearchableNativeSelect>
            </label>
            {!linked ? (
              <>
                <label className="space-y-1 text-sm">
                  主机
                  <Input value={host} onChange={(e) => setHost(e.target.value)} />
                </label>
                <label className="space-y-1 text-sm">
                  端口
                  <Input
                    value={port}
                    onChange={(e) => setPort(e.target.value)}
                    inputMode="numeric"
                  />
                </label>
              </>
            ) : null}
          </div>
          {linked ? (
            <div className="space-y-2">
              <label className="block space-y-1 text-sm">
                {scheme === 'HYSTERIA2' ? 'Hysteria2' : 'VLESS'} 分享链接
                <Input
                  type="password"
                  autoComplete="off"
                  value={proxyUri}
                  onChange={(event) => setProxyUri(event.target.value)}
                  placeholder={
                    !restoring && node?.scheme === scheme
                      ? '留空保留已保存的配置'
                      : `${linkPrefix}…`
                  }
                />
              </label>
              {node?.scheme === scheme ? (
                <p className="text-muted-foreground text-xs">
                  当前节点：{node.host}:{node.port}
                </p>
              ) : null}
              <p className="text-muted-foreground text-xs">
                地址、认证和传输参数从链接读取，加密保存且不回显。不支持的参数会明确提示。
              </p>
              <ProxyCoreNotice scheme={scheme} />
            </div>
          ) : (
            <p className="text-muted-foreground text-xs">
              {scheme === 'SOCKS5'
                ? '支持无认证或用户名 / 密码认证，通过代理建立 TCP 连接。'
                : '代理需支持 HTTP CONNECT；HTTPS 表示连接代理本身时使用 TLS。'}
            </p>
          )}
          <p className="text-muted-foreground text-xs leading-relaxed">
            主机从 Astral 后端访问；127.0.0.1 指后端所在机器。权重仅影响加权随机策略，初次可保持为
            1。
          </p>
          <div className="grid gap-3 sm:grid-cols-2">
            <label className="space-y-1 text-sm">
              权重
              <Input
                value={weight}
                onChange={(e) => setWeight(e.target.value)}
                inputMode="numeric"
              />
            </label>
            <label className="space-y-1 text-sm">
              启用状态
              <SearchableNativeSelect
                aria-label="节点启用状态"
                className={selectClass}
                value={enabled ? 'true' : 'false'}
                disabled={restoring}
                onChange={(e) => setEnabled(e.target.value === 'true')}
              >
                <option value="true">启用</option>
                <option value="false">停用</option>
              </SearchableNativeSelect>
            </label>
            {!linked ? (
              <>
                <label className="space-y-1 text-sm">
                  用户名（可空）
                  <Input
                    disabled={clearCredentials}
                    value={username}
                    onChange={(e) => setUsername(e.target.value)}
                  />
                </label>
                <label className="space-y-1 text-sm">
                  密码（可空）
                  <Input
                    type="password"
                    disabled={clearCredentials}
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                  />
                </label>
              </>
            ) : null}
          </div>
          {!linked ? (
            <>
              <p className="text-muted-foreground text-xs leading-relaxed">
                用户名和密码须同时填写，无认证时都留空；编辑时都留空会保留已保存的凭据，密码不回显。
              </p>
              {editing ? (
                <label className="flex items-center gap-2 text-sm">
                  <input
                    type="checkbox"
                    checked={clearCredentials}
                    onChange={(event) => setClearCredentials(event.target.checked)}
                  />
                  清除已保存的用户名和密码
                </label>
              ) : null}
            </>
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
              {save.pending
                ? '保存中…'
                : restoring
                  ? '重新启用'
                  : editing
                    ? '保存节点'
                    : '创建节点'}
            </Button>
          </div>
        </div>
      </DialogContent>
    </Dialog>
  );
}
