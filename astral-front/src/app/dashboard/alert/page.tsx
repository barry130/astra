'use client';

import { useCallback, useEffect, useState } from 'react';
import { toast } from 'sonner';
import { Bell, Webhook, History, Plus, Pencil, Trash2, Send } from 'lucide-react';

import { alertApi, AlertChannel, AlertRule, AlertRecord, ALERT_METRICS } from '@/api/alert';
import { TablePagination } from '@/components/data-table/TablePagination';
import { ActionIcon } from '@/components/action-icon';
import { hasPermissionIn } from '@/lib/perm';
import { useAuth } from '@/context/AuthContext';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { Label } from '@/components/ui/label';
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs';
import { Badge } from '@/components/ui/badge';
import { Textarea } from '@/components/ui/textarea';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';

import { confirmDialog } from '../confirm';
import { PageHeader } from '@/components/page-header';
import { SectionCard } from '@/components/section-card';
import { EmptyState } from '@/components/EmptyState';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { useAdminLoader } from '@/components/admin/use-admin-task';

/**
 * 告警管理：通知渠道（EMAIL/WEBHOOK）/ 告警规则 / 触发记录
 * 权限码 admin:alert:channel:view|edit、admin:alert:rule:edit。
 */
export default function AlertPage() {
  const { user } = useAuth();
  const canEditChannel = hasPermissionIn(user?.permissions, 'admin:alert:channel:edit');
  const canEditRule = hasPermissionIn(user?.permissions, 'admin:alert:rule:edit');

  const [channels, setChannels] = useState<AlertChannel[]>([]);
  const [rules, setRules] = useState<AlertRule[]>([]);
  const [records, setRecords] = useState<AlertRecord[]>([]);
  const [recordsTotal, setRecordsTotal] = useState(0);
  const [recordsPage, setRecordsPage] = useState(1);
  const [recordsPageSize, setRecordsPageSize] = useState(10);
  const { loading, error, run: runLoad } = useAdminLoader('加载告警配置失败');
  const {
    loading: recordsLoading,
    error: recordsError,
    run: runRecords,
  } = useAdminLoader('加载触发记录失败');

  const [channelDialogOpen, setChannelDialogOpen] = useState(false);
  const [editingChannel, setEditingChannel] = useState<AlertChannel | null>(null);
  const [channelForm, setChannelForm] = useState({
    name: '',
    type: 'WEBHOOK',
    config: '{\n  "url": ""\n}',
    remark: '',
  });

  const [ruleDialogOpen, setRuleDialogOpen] = useState(false);
  const [editingRule, setEditingRule] = useState<AlertRule | null>(null);
  const [ruleForm, setRuleForm] = useState({
    name: '',
    metric: 'SERVER_ERROR_COUNT',
    threshold: '5',
    windowMinutes: '5',
    channelId: '',
    cooldownMinutes: '30',
  });

  const loadAll = useCallback(
    () =>
      runLoad(
        () => Promise.all([alertApi.listChannels(), alertApi.listRules()]),
        ([channelResult, ruleResult]) => {
          setChannels(channelResult.data || []);
          setRules(ruleResult.data || []);
        },
      ),
    [runLoad],
  );

  const loadRecords = useCallback(
    (page = 1, pageSize = 10) =>
      runRecords(
        () => alertApi.pageRecords(page, pageSize),
        (res) => {
          setRecords(res.data?.records || []);
          setRecordsTotal(res.data?.total || 0);
          setRecordsPage(page);
          setRecordsPageSize(pageSize);
        },
      ),
    [runRecords],
  );

  useEffect(() => {
    void loadAll();
    void loadRecords();
  }, [loadAll, loadRecords]);

  // ---------------- 渠道 ----------------

  const openChannelDialog = (channel?: AlertChannel) => {
    setEditingChannel(channel ?? null);
    setChannelForm(
      channel
        ? {
            name: channel.name,
            type: channel.type,
            config: prettyJson(channel.config),
            remark: channel.remark || '',
          }
        : { name: '', type: 'WEBHOOK', config: '{\n  "url": ""\n}', remark: '' },
    );
    setChannelDialogOpen(true);
  };

  const submitChannel = async () => {
    if (!channelForm.name.trim()) {
      toast.error('请填写渠道名称');
      return;
    }
    try {
      JSON.parse(channelForm.config);
    } catch {
      toast.error('渠道配置不是合法 JSON');
      return;
    }
    const payload = {
      name: channelForm.name.trim(),
      type: channelForm.type,
      config: channelForm.config,
      remark: channelForm.remark,
      enabled: editingChannel?.enabled ?? 1,
    };
    try {
      if (editingChannel) {
        await alertApi.updateChannel(editingChannel.id, payload);
      } else {
        await alertApi.createChannel(payload);
      }
      toast.success(editingChannel ? '渠道已更新' : '渠道已创建');
      setChannelDialogOpen(false);
      await loadAll();
    } catch (e: unknown) {
      toast.error((e as Error).message || '保存失败');
    }
  };

  const deleteChannel = async (channel: AlertChannel) => {
    if (!(await confirmDialog({ title: `确认删除渠道「${channel.name}」？` }))) return;
    try {
      await alertApi.deleteChannel(channel.id);
      toast.success('已删除');
      await loadAll();
    } catch (e: unknown) {
      toast.error((e as Error).message || '删除失败');
    }
  };

  const testChannel = async (channel: AlertChannel) => {
    try {
      await alertApi.testChannel(channel.id);
      toast.success('测试通知已发送，请查收');
    } catch (e: unknown) {
      toast.error((e as Error).message || '发送失败');
    }
  };

  // ---------------- 规则 ----------------

  const openRuleDialog = (rule?: AlertRule) => {
    setEditingRule(rule ?? null);
    setRuleForm(
      rule
        ? {
            name: rule.name,
            metric: rule.metric,
            threshold: String(rule.threshold),
            windowMinutes: String(rule.windowMinutes),
            channelId: String(rule.channelId),
            cooldownMinutes: String(rule.cooldownMinutes),
          }
        : {
            name: '',
            metric: 'SERVER_ERROR_COUNT',
            threshold: '5',
            windowMinutes: '5',
            channelId: '',
            cooldownMinutes: '30',
          },
    );
    setRuleDialogOpen(true);
  };

  const submitRule = async () => {
    if (!ruleForm.name.trim()) {
      toast.error('请填写规则名称');
      return;
    }
    if (!ruleForm.channelId) {
      toast.error('请选择通知渠道');
      return;
    }
    const payload = {
      name: ruleForm.name.trim(),
      metric: ruleForm.metric,
      threshold: Number(ruleForm.threshold),
      windowMinutes: Number(ruleForm.windowMinutes),
      channelId: Number(ruleForm.channelId),
      cooldownMinutes: Number(ruleForm.cooldownMinutes),
      enabled: editingRule?.enabled ?? 1,
    };
    try {
      if (editingRule) {
        await alertApi.updateRule(editingRule.id, payload);
      } else {
        await alertApi.createRule(payload);
      }
      toast.success(editingRule ? '规则已更新' : '规则已创建');
      setRuleDialogOpen(false);
      await loadAll();
    } catch (e: unknown) {
      toast.error((e as Error).message || '保存失败');
    }
  };

  const deleteRule = async (rule: AlertRule) => {
    if (!(await confirmDialog({ title: `确认删除规则「${rule.name}」？` }))) return;
    try {
      await alertApi.deleteRule(rule.id);
      toast.success('已删除');
      await loadAll();
    } catch (e: unknown) {
      toast.error((e as Error).message || '删除失败');
    }
  };

  const metricLabel = (metric: string) =>
    ALERT_METRICS.find((m) => m.value === metric)?.value || metric;

  return (
    <div className="flex flex-col gap-3 md:min-h-0 md:flex-1">
      <PageHeader
        className="shrink-0"
        title="告警管理"
        description="告警渠道、告警规则与触发记录的集中管理"
      />
      <AdminLoadNotice
        error={error}
        hasData={channels.length > 0 || rules.length > 0}
        onRetry={() => void loadAll()}
      />
      <Tabs defaultValue="channels" className="gap-3 md:min-h-0 md:flex-1">
        <TabsList className="shrink-0">
          <TabsTrigger value="channels" className="gap-1.5">
            <Webhook className="size-4" />
            通知渠道
          </TabsTrigger>
          <TabsTrigger value="rules" className="gap-1.5">
            <Bell className="size-4" />
            告警规则
          </TabsTrigger>
          <TabsTrigger value="records" className="gap-1.5">
            <History className="size-4" />
            触发记录
          </TabsTrigger>
        </TabsList>

        {/* ---------------- 渠道 ---------------- */}
        <TabsContent value="channels" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          <SectionCard
            className="md:flex md:min-h-0 md:flex-1 md:flex-col"
            headerClassName="shrink-0"
            contentClassName="md:min-h-0 md:flex-1 md:overflow-y-auto"
            title="通知渠道"
            description="选择邮件、短信或 Webhook 接收告警，邮件和短信沿用消息中心的发送配置。"
            actions={
              canEditChannel ? (
                <Button onClick={() => openChannelDialog()} className="shrink-0 gap-1.5">
                  <Plus className="size-4" />
                  新建渠道
                </Button>
              ) : null
            }
          >
            {!loading && channels.length === 0 ? (
              !error && (
                <EmptyState
                  description="尚未配置通知渠道"
                  hint="添加一个渠道，让告警能及时送达。"
                />
              )
            ) : (
              <div className="min-w-0 md:min-h-0 md:flex-1 md:overflow-y-auto">
                <Table>
                  <TableHeader>
                    <TableRow>
                      <TableHead>名称</TableHead>
                      <TableHead>类型</TableHead>
                      <TableHead>配置摘要</TableHead>
                      <TableHead>状态</TableHead>
                      <TableHead>备注</TableHead>
                      <TableHead className="w-52">操作</TableHead>
                    </TableRow>
                  </TableHeader>
                  <TableBody>
                    {loading ? (
                      <TableRow>
                        <TableCell colSpan={6} className="text-muted-foreground text-center">
                          加载中…
                        </TableCell>
                      </TableRow>
                    ) : channels.length === 0 ? (
                      <TableRow>
                        <TableCell colSpan={6} className="text-muted-foreground text-center">
                          尚未创建渠道
                        </TableCell>
                      </TableRow>
                    ) : (
                      channels.map((c) => (
                        <TableRow key={c.id}>
                          <TableCell className="font-medium">{c.name}</TableCell>
                          <TableCell>
                            <Badge variant="outline">{c.type}</Badge>
                          </TableCell>
                          <TableCell className="max-w-[280px] truncate font-mono text-xs">
                            {configSummary(c)}
                          </TableCell>
                          <TableCell>
                            <Badge variant={c.enabled === 1 ? 'default' : 'secondary'}>
                              {c.enabled === 1 ? '启用' : '停用'}
                            </Badge>
                          </TableCell>
                          <TableCell className="text-muted-foreground">{c.remark || '-'}</TableCell>
                          <TableCell>
                            <div className="flex items-center justify-end gap-0.5">
                              <ActionIcon
                                label="发送测试"
                                icon={<Send className="size-4" />}
                                onClick={() => testChannel(c)}
                              />
                              {canEditChannel && (
                                <>
                                  <ActionIcon
                                    label="编辑"
                                    icon={<Pencil className="size-4" />}
                                    onClick={() => openChannelDialog(c)}
                                  />
                                  <ActionIcon
                                    label="删除"
                                    icon={<Trash2 className="size-4" />}
                                    destructive
                                    onClick={() => deleteChannel(c)}
                                  />
                                </>
                              )}
                            </div>
                          </TableCell>
                        </TableRow>
                      ))
                    )}
                  </TableBody>
                </Table>
              </div>
            )}
          </SectionCard>
        </TabsContent>

        {/* ---------------- 规则 ---------------- */}
        <TabsContent value="rules" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          <SectionCard
            className="md:flex md:min-h-0 md:flex-1 md:flex-col"
            headerClassName="shrink-0"
            contentClassName="md:min-h-0 md:flex-1 md:overflow-y-auto"
            title="告警规则"
            description="每分钟评估一次：窗口内指标 ≥ 阈值即触发，冷却时间内不重复发送"
            actions={
              canEditRule ? (
                <Button onClick={() => openRuleDialog()} className="shrink-0 gap-1.5">
                  <Plus className="size-4" />
                  新建规则
                </Button>
              ) : null
            }
          >
            {!loading && rules.length === 0 ? (
              !error && (
                <EmptyState
                  description="尚未创建告警规则"
                  hint="设置监控指标、触发阈值和接收渠道。"
                />
              )
            ) : (
              <div className="min-w-0 md:min-h-0 md:flex-1 md:overflow-y-auto">
                <Table>
                  <TableHeader>
                    <TableRow>
                      <TableHead>名称</TableHead>
                      <TableHead>指标</TableHead>
                      <TableHead>阈值 / 窗口</TableHead>
                      <TableHead>渠道</TableHead>
                      <TableHead>冷却</TableHead>
                      <TableHead>状态</TableHead>
                      <TableHead>上次触发</TableHead>
                      <TableHead className="w-32">操作</TableHead>
                    </TableRow>
                  </TableHeader>
                  <TableBody>
                    {loading ? (
                      <TableRow>
                        <TableCell colSpan={8} className="text-muted-foreground text-center">
                          加载中…
                        </TableCell>
                      </TableRow>
                    ) : rules.length === 0 ? (
                      <TableRow>
                        <TableCell colSpan={8} className="text-muted-foreground text-center">
                          尚未创建规则
                        </TableCell>
                      </TableRow>
                    ) : (
                      rules.map((r) => (
                        <TableRow key={r.id}>
                          <TableCell className="font-medium">{r.name}</TableCell>
                          <TableCell>
                            <Badge variant="outline">{metricLabel(r.metric)}</Badge>
                          </TableCell>
                          <TableCell>
                            ≥{r.threshold} / {r.windowMinutes} 分钟
                          </TableCell>
                          <TableCell>{r.channelName || r.channelId}</TableCell>
                          <TableCell>{r.cooldownMinutes} 分钟</TableCell>
                          <TableCell>
                            <Badge variant={r.enabled === 1 ? 'default' : 'secondary'}>
                              {r.enabled === 1 ? '启用' : '停用'}
                            </Badge>
                          </TableCell>
                          <TableCell className="text-muted-foreground">
                            {r.lastFiredAt || '从未'}
                          </TableCell>
                          <TableCell>
                            {canEditRule && (
                              <div className="flex items-center justify-end gap-0.5">
                                <ActionIcon
                                  label="编辑"
                                  icon={<Pencil className="size-4" />}
                                  onClick={() => openRuleDialog(r)}
                                />
                                <ActionIcon
                                  label="删除"
                                  icon={<Trash2 className="size-4" />}
                                  destructive
                                  onClick={() => deleteRule(r)}
                                />
                              </div>
                            )}
                          </TableCell>
                        </TableRow>
                      ))
                    )}
                  </TableBody>
                </Table>
              </div>
            )}
          </SectionCard>
        </TabsContent>

        {/* ---------------- 触发记录 ---------------- */}
        <TabsContent value="records" className="md:flex md:min-h-0 md:flex-1 md:flex-col">
          <SectionCard
            className="md:flex md:min-h-0 md:flex-1 md:flex-col"
            headerClassName="shrink-0"
            contentClassName="flex flex-col md:min-h-0 md:flex-1"
            title="触发记录"
            description={`发送失败也会留档（含原因），共 ${recordsTotal} 条`}
          >
            <AdminLoadNotice
              error={recordsError}
              hasData={records.length > 0}
              onRetry={() => void loadRecords(recordsPage, recordsPageSize)}
            />
            {records.length === 0 ? (
              recordsLoading ? (
                <p role="status" className="text-muted-foreground py-8 text-center text-sm">
                  正在加载触发记录…
                </p>
              ) : (
                !recordsError && (
                  <EmptyState
                    description="暂无触发记录"
                    hint="规则触发后，可在这里查看发送结果与失败原因。"
                  />
                )
              )
            ) : (
              <div className="min-w-0 md:min-h-0 md:flex-1 md:overflow-y-auto">
                <Table>
                  <TableHeader>
                    <TableRow>
                      <TableHead>时间</TableHead>
                      <TableHead>规则</TableHead>
                      <TableHead>渠道</TableHead>
                      <TableHead>指标值</TableHead>
                      <TableHead>状态</TableHead>
                      <TableHead>失败原因</TableHead>
                    </TableRow>
                  </TableHeader>
                  <TableBody>
                    {records.length === 0 ? (
                      <TableRow>
                        <TableCell colSpan={6} className="text-muted-foreground text-center">
                          暂无触发记录
                        </TableCell>
                      </TableRow>
                    ) : (
                      records.map((rec) => (
                        <TableRow key={rec.id}>
                          <TableCell>{rec.firedAt}</TableCell>
                          <TableCell>{rec.ruleName}</TableCell>
                          <TableCell>{rec.channelName || '-'}</TableCell>
                          <TableCell>{rec.metricValue}</TableCell>
                          <TableCell>
                            <Badge variant={rec.status === 'SUCCESS' ? 'default' : 'destructive'}>
                              {rec.status}
                            </Badge>
                          </TableCell>
                          <TableCell className="text-muted-foreground max-w-[260px] truncate">
                            {rec.errorMsg || '-'}
                          </TableCell>
                        </TableRow>
                      ))
                    )}
                  </TableBody>
                </Table>
              </div>
            )}
            {recordsTotal > 0 || recordsPage > 1 ? (
              <TablePagination
                className="mt-3 shrink-0"
                pagination={{
                  current: recordsPage,
                  pageSize: recordsPageSize,
                  showSizeChanger: true,
                  showQuickJumper: true,
                  showTotal: (t) => `共 ${t} 条`,
                  onChange: (p, ps) => loadRecords(p, ps),
                }}
                total={recordsTotal}
              />
            ) : null}
          </SectionCard>
        </TabsContent>
      </Tabs>

      {/* ---------------- 渠道弹窗 ---------------- */}
      <Dialog open={channelDialogOpen} onOpenChange={setChannelDialogOpen}>
        <DialogContent className="sm:max-w-lg">
          <DialogHeader>
            <DialogTitle>{editingChannel ? '编辑渠道' : '新建渠道'}</DialogTitle>
            <DialogDescription>
              EMAIL 配置 {'{ "to": "邮箱" }'}；SMS 配置 {'{ "phone": "手机号" }'}；WEBHOOK 配置{' '}
              {'{ "url": "…", "secret": "可选" }'}
            </DialogDescription>
          </DialogHeader>
          <div className="space-y-4">
            <div className="space-y-1.5">
              <Label>渠道名称</Label>
              <Input
                value={channelForm.name}
                onChange={(e) => setChannelForm({ ...channelForm, name: e.target.value })}
              />
            </div>
            <div className="space-y-1.5">
              <Label>类型</Label>
              <Select
                value={channelForm.type}
                onValueChange={(v) =>
                  setChannelForm({
                    ...channelForm,
                    type: v,
                    config:
                      v === 'EMAIL'
                        ? '{\n  "to": ""\n}'
                        : v === 'SMS'
                          ? '{\n  "phone": ""\n}'
                          : '{\n  "url": ""\n}',
                  })
                }
              >
                <SelectTrigger>
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  <SelectItem value="WEBHOOK">WEBHOOK（通用 JSON POST）</SelectItem>
                  <SelectItem value="EMAIL">EMAIL（系统邮箱）</SelectItem>
                  <SelectItem value="SMS">SMS（系统短信）</SelectItem>
                </SelectContent>
              </Select>
            </div>
            <div className="space-y-1.5">
              <Label>配置（JSON）</Label>
              <Textarea
                rows={5}
                className="font-mono text-xs"
                value={channelForm.config}
                onChange={(e) => setChannelForm({ ...channelForm, config: e.target.value })}
              />
              {editingChannel && channelForm.type === 'WEBHOOK' ? (
                <p className="text-muted-foreground text-xs">
                  地址和密钥以 ******** 隐藏；保留该值表示不修改。填写新值可替换，secret
                  填空字符串可清除密钥。
                </p>
              ) : null}
            </div>
            <div className="space-y-1.5">
              <Label>备注</Label>
              <Input
                value={channelForm.remark}
                onChange={(e) => setChannelForm({ ...channelForm, remark: e.target.value })}
              />
            </div>
          </div>
          <DialogFooter>
            <Button variant="ghost" onClick={() => setChannelDialogOpen(false)}>
              取消
            </Button>
            <Button onClick={submitChannel}>保存</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* ---------------- 规则弹窗 ---------------- */}
      <Dialog open={ruleDialogOpen} onOpenChange={setRuleDialogOpen}>
        <DialogContent className="sm:max-w-lg">
          <DialogHeader>
            <DialogTitle>{editingRule ? '编辑规则' : '新建规则'}</DialogTitle>
            <DialogDescription>窗口内指标达到阈值即向所选渠道发送通知</DialogDescription>
          </DialogHeader>
          <div className="space-y-4">
            <div className="space-y-1.5">
              <Label>规则名称</Label>
              <Input
                value={ruleForm.name}
                onChange={(e) => setRuleForm({ ...ruleForm, name: e.target.value })}
              />
            </div>
            <div className="space-y-1.5">
              <Label>指标</Label>
              <Select
                value={ruleForm.metric}
                onValueChange={(v) => setRuleForm({ ...ruleForm, metric: v })}
              >
                <SelectTrigger>
                  <SelectValue />
                </SelectTrigger>
                <SelectContent>
                  {ALERT_METRICS.map((m) => (
                    <SelectItem key={m.value} value={m.value}>
                      {m.label}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </div>
            <div className="grid grid-cols-2 gap-3">
              <div className="space-y-1.5">
                <Label>阈值（≥ 触发）</Label>
                <Input
                  type="number"
                  min={1}
                  value={ruleForm.threshold}
                  onChange={(e) => setRuleForm({ ...ruleForm, threshold: e.target.value })}
                />
              </div>
              <div className="space-y-1.5">
                <Label>窗口（分钟）</Label>
                <Input
                  type="number"
                  min={1}
                  max={1440}
                  value={ruleForm.windowMinutes}
                  onChange={(e) => setRuleForm({ ...ruleForm, windowMinutes: e.target.value })}
                />
              </div>
            </div>
            <div className="grid grid-cols-2 gap-3">
              <div className="space-y-1.5">
                <Label>通知渠道</Label>
                <Select
                  value={ruleForm.channelId}
                  onValueChange={(v) => setRuleForm({ ...ruleForm, channelId: v })}
                >
                  <SelectTrigger>
                    <SelectValue placeholder="选择渠道" />
                  </SelectTrigger>
                  <SelectContent>
                    {channels
                      .filter((c) => c.enabled === 1)
                      .map((c) => (
                        <SelectItem key={c.id} value={String(c.id)}>
                          {c.name}（{c.type}）
                        </SelectItem>
                      ))}
                  </SelectContent>
                </Select>
              </div>
              <div className="space-y-1.5">
                <Label>冷却（分钟）</Label>
                <Input
                  type="number"
                  min={0}
                  max={10080}
                  value={ruleForm.cooldownMinutes}
                  onChange={(e) => setRuleForm({ ...ruleForm, cooldownMinutes: e.target.value })}
                />
              </div>
            </div>
          </div>
          <DialogFooter>
            <Button variant="ghost" onClick={() => setRuleDialogOpen(false)}>
              取消
            </Button>
            <Button onClick={submitRule}>保存</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}

function prettyJson(config?: string): string {
  if (!config) return '';
  try {
    return JSON.stringify(JSON.parse(config), null, 2);
  } catch {
    return config;
  }
}

function configSummary(channel: AlertChannel): string {
  try {
    const obj = JSON.parse(channel.config);
    if (channel.type === 'EMAIL') return String(obj.to || '');
    if (channel.type === 'SMS') return String(obj.phone || '');
    if (channel.type === 'WEBHOOK') return String(obj.url || '');
    return channel.config;
  } catch {
    return '(配置解析失败)';
  }
}
