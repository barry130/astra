'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useId, useState, type RefObject } from 'react';
import { Eye, EyeOff } from 'lucide-react';
import {
  checkinApi,
  type ProxySubscriptionPreview,
  type ProxySubscriptionResult,
  type ProxySubscriptionSettings,
} from '@/api/checkin';
import type { JobId } from '@/api/job';
import { AdminLoadNotice, AdminLoadingNotice } from '@/components/admin/AdminLoadNotice';
import { useJobRead } from '@/components/job/JobReadTable';
import { useJobCommand } from '@/components/job/useJobCommand';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';

export function ProxySubscriptionDialog({
  groupId,
  onClose,
  onSaved,
  returnFocusTo,
}: {
  groupId: JobId;
  onClose: () => void;
  onSaved: () => void;
  returnFocusTo?: RefObject<HTMLButtonElement | null>;
}) {
  const settings = useJobRead(
    useCallback(
      async (signal) => (await checkinApi.proxySubscription(groupId, { signal })).data,
      [groupId],
    ),
  );
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <DialogContent
        className="max-h-[85dvh] overflow-y-auto sm:max-w-2xl"
        onCloseAutoFocus={(event) => {
          if (returnFocusTo?.current?.isConnected) {
            event.preventDefault();
            returnFocusTo.current.focus();
          }
        }}
      >
        <DialogHeader>
          <DialogTitle>订阅导入</DialogTitle>
          <DialogDescription>
            填入订阅地址，一次获取全部节点。支持明文链接、Base64 和 Clash 格式。
          </DialogDescription>
        </DialogHeader>
        <AdminLoadNotice
          error={settings.error}
          hasData={Boolean(settings.data)}
          onRetry={settings.reload}
        />
        {!settings.data && settings.loading ? <AdminLoadingNotice /> : null}
        {settings.data ? (
          <SubscriptionForm
            key={`${groupId}:${settings.data.version}`}
            groupId={groupId}
            settings={settings.data}
            onSaved={onSaved}
            onClose={onClose}
            onRefresh={settings.reload}
          />
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

function SubscriptionForm({
  groupId,
  settings,
  onSaved,
  onClose,
  onRefresh,
}: {
  groupId: JobId;
  settings: ProxySubscriptionSettings;
  onSaved: () => void;
  onClose: () => void;
  onRefresh: () => void;
}) {
  const [mode, setMode] = useState(settings.configured ? 'saved' : 'url');
  const [url, setUrl] = useState('');
  const [showUrl, setShowUrl] = useState(false);
  const urlInputId = useId();
  const [content, setContent] = useState('');
  const [preview, setPreview] = useState<ProxySubscriptionPreview | null>(null);
  const [result, setResult] = useState<ProxySubscriptionResult | null>(null);
  const [validation, setValidation] = useState('');
  const read = useJobCommand({
    action: 'other',
    run: async (_requestId, signal) => {
      const body = {
        expectedVersion: settings.version,
        ...(mode === 'saved'
          ? { useSaved: true }
          : mode === 'url'
            ? { url: url.trim() }
            : { content }),
      };
      return (await checkinApi.previewProxySubscription(groupId, body, { signal })).data;
    },
    onSuccess: setPreview,
  });
  const write = useJobCommand<ProxySubscriptionResult, [string]>({
    action: 'create',
    freezeIntent: true,
    run: async (_requestId, signal, token: string) =>
      (await checkinApi.importProxySubscription(groupId, token, { signal })).data,
    onSuccess: (value) => {
      setResult(value);
      onSaved();
    },
  });
  const clear = useJobCommand({
    action: 'update',
    run: async (_requestId, signal) =>
      checkinApi.clearProxySubscription(groupId, settings.version, { signal }),
    onSuccess: () => {
      onSaved();
      onRefresh();
    },
  });
  const busy = read.pending || write.pending || write.retained || clear.pending;
  const invalidate = () => {
    setPreview(null);
    setValidation('');
    read.dismiss();
    write.dismiss();
    clear.dismiss();
  };
  const getPreview = () => {
    invalidate();
    if (mode === 'url') {
      try {
        const address = new URL(url.trim());
        if (address.protocol !== 'https:' || address.username || address.password || address.hash)
          throw new Error();
      } catch {
        setValidation('请输入有效的 HTTPS 订阅地址');
        return;
      }
    }
    if (mode === 'content' && !content.trim()) {
      setValidation('请粘贴订阅内容');
      return;
    }
    void read.submit();
  };
  const supported = preview?.nodes.filter((node) => node.supported).length ?? 0;
  if (result) {
    return (
      <div className="space-y-5">
        <div role="status" className="bg-muted/50 rounded-xl p-5">
          <p className="font-medium">导入完成</p>
          <p className="text-muted-foreground mt-2 text-sm">
            新增 {result.added} 个节点，跳过 {result.skipped} 个重复节点，{result.unsupported}{' '}
            个暂不支持。
          </p>
          <p className="text-muted-foreground mt-2 text-sm">
            {mode === 'url'
              ? '订阅地址已加密保存，下次选择「更新已保存订阅」即可。'
              : '已有节点和手动配置均已保留。'}
          </p>
        </div>
        <div className="flex justify-end">
          <Button onClick={onClose}>完成</Button>
        </div>
      </div>
    );
  }
  return (
    <div className="space-y-5">
      <fieldset disabled={busy} className="space-y-4 disabled:opacity-60">
        <label className="block space-y-2 text-sm">
          <span>导入来源</span>
          <SearchableNativeSelect
            className="border-input bg-background h-10 w-full rounded-md border px-3"
            value={mode}
            onChange={(event) => {
              setMode(event.target.value);
              setShowUrl(false);
              invalidate();
            }}
          >
            {settings.configured ? <option value="saved">更新已保存订阅</option> : null}
            <option value="url">{settings.configured ? '更换订阅地址' : '订阅地址'}</option>
            <option value="content">粘贴订阅内容</option>
          </SearchableNativeSelect>
        </label>
        {mode === 'url' ? (
          <div className="space-y-2 text-sm">
            <label htmlFor={urlInputId}>订阅地址</label>
            <div className="relative">
              <Input
                id={urlInputId}
                type={showUrl ? 'text' : 'password'}
                className="pr-12"
                autoComplete="off"
                spellCheck={false}
                value={url}
                maxLength={2048}
                placeholder="https://…"
                onChange={(event) => {
                  setUrl(event.target.value);
                  invalidate();
                }}
              />
              <Button
                type="button"
                variant="ghost"
                size="icon"
                className="text-muted-foreground hover:text-foreground absolute top-0 right-0"
                aria-label={showUrl ? '隐藏订阅地址' : '显示订阅地址'}
                aria-pressed={showUrl}
                aria-controls={urlInputId}
                title={showUrl ? '隐藏订阅地址' : '显示订阅地址'}
                onMouseDown={(event) => event.preventDefault()}
                onClick={() => setShowUrl((value) => !value)}
              >
                {showUrl ? <EyeOff aria-hidden="true" /> : <Eye aria-hidden="true" />}
              </Button>
            </div>
            <span className="text-muted-foreground block text-xs">
              确认导入后保存地址。地址中的令牌不会在列表中显示。
            </span>
            <span className="text-muted-foreground block text-xs">
              由 Astral 服务器直接下载，不跟随浏览器代理；仅在浏览器中能访问时，可改为粘贴订阅内容。
            </span>
          </div>
        ) : null}
        {mode === 'content' ? (
          <label className="block space-y-2 text-sm">
            <span>订阅内容</span>
            <Textarea
              value={content}
              rows={5}
              maxLength={2097152}
              placeholder="粘贴分享链接、Base64 文本或 Clash YAML"
              onChange={(event) => {
                setContent(event.target.value);
                invalidate();
              }}
            />
          </label>
        ) : null}
        {mode === 'saved' ? (
          <p className="text-muted-foreground text-sm">
            已安全保存订阅地址
            {settings.updatedAt ? ` · 最近导入 ${settings.updatedAt.replace('T', ' ')}` : ''}
            。获取后可先查看节点，再确认导入。
          </p>
        ) : null}
        <Button variant="outline" onClick={getPreview}>
          {read.pending ? '正在获取…' : read.error ? '重试获取' : '获取节点'}
        </Button>
      </fieldset>
      {validation || read.error || write.error || clear.error ? (
        <div
          role="alert"
          className="border-destructive/20 bg-destructive/5 space-y-3 rounded-lg border p-4 text-sm"
        >
          <p className="text-destructive break-words">
            {validation || read.error || write.error || clear.error}
          </p>
          {!busy ? (
            <div className="flex flex-wrap gap-2">
              {read.error && mode !== 'content' ? (
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => {
                    setMode('content');
                    setShowUrl(false);
                    invalidate();
                  }}
                >
                  改为粘贴内容
                </Button>
              ) : null}
              {read.error || write.error || clear.error ? (
                <Button variant="ghost" size="sm" onClick={onRefresh}>
                  重新加载分组配置
                </Button>
              ) : null}
            </div>
          ) : null}
        </div>
      ) : null}
      {preview ? (
        <div className="space-y-3">
          <p className="text-sm font-medium">
            发现 {preview.nodes.length} 个节点 · 可导入 {supported} 个
          </p>
          {supported === 0 ? (
            <p role="status" className="text-muted-foreground text-sm">
              本次没有可导入的节点，请查看各节点原因。当前支持 HTTP、HTTPS、SOCKS5、VLESS 和
              Hysteria2。
            </p>
          ) : null}
          <div className="border-border max-h-64 overflow-auto rounded-lg border">
            <ul className="divide-border divide-y">
              {preview.nodes.map((node, index) => (
                <li
                  key={index}
                  className="flex flex-wrap items-start justify-between gap-2 px-4 py-3 text-sm"
                >
                  <div className="min-w-0 flex-1">
                    <p className="font-medium break-words">{node.name}</p>
                    <p className="text-muted-foreground mt-1 text-xs break-all">
                      {node.supported ? `${node.host}:${node.port}` : node.reason}
                    </p>
                  </div>
                  <span className="text-muted-foreground text-xs">
                    {node.scheme}
                    {node.supported ? '' : ' · 跳过'}
                  </span>
                </li>
              ))}
            </ul>
          </div>
          {!preview.vlessAvailable &&
          preview.nodes.some((node) => node.scheme === 'VLESS' && node.supported) ? (
            <p role="status" className="text-sm">
              VLESS 节点可以导入，使用前需在后端配置 Xray。
            </p>
          ) : null}
          {!preview.hysteria2Available &&
          preview.nodes.some((node) => node.scheme === 'HYSTERIA2' && node.supported) ? (
            <p role="status" className="text-sm">
              Hysteria2 节点可以导入，使用前需配置支持 Hysteria2 的 Xray 内核。
            </p>
          ) : null}
          <p className="text-muted-foreground text-xs">
            相同连接配置自动去重；更新保留已有节点。新节点通过健康检查后才会分配。预览 10
            分钟内有效。
          </p>
        </div>
      ) : null}
      <div className="flex flex-wrap items-center justify-between gap-3 border-t pt-4">
        {settings.configured ? (
          <Button variant="ghost" disabled={busy} onClick={() => void clear.submit()}>
            移除订阅地址
          </Button>
        ) : (
          <span />
        )}
        <div className="flex gap-2">
          <Button variant="outline" onClick={onClose}>
            {write.retained ? '关闭' : '取消'}
          </Button>
          <Button
            disabled={!preview || !supported || read.pending || write.pending || clear.pending}
            onClick={() => preview && void write.submit(preview.token)}
          >
            {write.pending ? '正在导入…' : write.retained ? '重试确认导入' : '确认导入'}
          </Button>
        </div>
      </div>
    </div>
  );
}
