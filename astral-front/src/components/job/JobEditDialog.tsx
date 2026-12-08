'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useMemo, useState } from 'react';
import { Pencil } from 'lucide-react';
import { fetchDictOptions, type DictOption } from '@/api/dict';
import {
  jobApi,
  newRequestId,
  requireJobPage,
  type JobDefinition,
  type JobHandlerInfo,
  type JobId,
  type JobTrigger,
  type JobTriggerInput,
} from '@/api/job';
import {
  buildPolicy,
  CIRCUIT_FIELDS,
  initPolicyDraft,
  JOB_CONCURRENCY_POLICIES,
  parsePolicyNumber,
  policyDraftError,
  RETENTION_FIELDS,
  RETRY_FIELDS,
  TIMEOUT_FIELDS,
  type PolicyDraft,
  type PolicyFieldDraft,
} from '@/api/job-policy';
import { AdminLoadNotice } from '@/components/admin/AdminLoadNotice';
import { Button } from '@/components/ui/button';
import { ActionIcon } from '@/components/action-icon';
import { Input } from '@/components/ui/input';
import { Textarea } from '@/components/ui/textarea';
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog';
import { useJobRead } from './JobReadTable';
import { TriggerForm } from './TriggerForm';
import { TriggerActions } from './TriggerActions';
import { useJobCommand } from './useJobCommand';
import { SetupSteps } from './SetupSteps';
import { handlerName, scheduleSummary } from './job-presentation';

const STEPS = ['做什么', '何时执行', '确认配置'] as const;
const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

export interface JobEditDialogProps {
  open: boolean;
  onClose: () => void;
  /** null = 新建。 */
  definitionId: JobId | null;
  onSaved: (definition: JobDefinition) => void;
}

export function JobEditDialog(props: JobEditDialogProps) {
  if (!props.open) return null;
  return <JobEditSession key={props.definitionId ?? 'new'} {...props} />;
}

function JobEditSession({ open, onClose, definitionId, onSaved }: JobEditDialogProps) {
  const [step, setStep] = useState(0);
  const [jobCode, setJobCode] = useState('');
  const [name, setName] = useState('');
  const [ownerNamespace, setOwnerNamespace] = useState('system');
  const [handlerType, setHandlerType] = useState('');
  const [description, setDescription] = useState('');
  const [parametersText, setParametersText] = useState('{}');
  const [priority, setPriority] = useState('0');
  const [maxParallel, setMaxParallel] = useState('1');
  const [concurrencyPolicy, setConcurrencyPolicy] = useState('SERIAL');
  const [policyDraft, setPolicyDraft] = useState<PolicyDraft>(initPolicyDraft(null));
  const [draftBase, setDraftBase] = useState<JobDefinition | null>(null);
  const [pendingTriggers, setPendingTriggers] = useState<JobTriggerInput[]>([]);
  const [editingTrigger, setEditingTrigger] = useState<JobTrigger | null>(null);
  const [addingTrigger, setAddingTrigger] = useState(false);
  const [incompleteSave, setIncompleteSave] = useState<{
    definition: JobDefinition;
    message: string;
  } | null>(null);
  const [formError, setFormError] = useState('');
  const [loadedId, setLoadedId] = useState<string>('');

  const dicts = useJobRead(
    useCallback(
      () => fetchDictOptions(['job_concurrency_policy', 'job_handler_type', 'enable_status']),
      [],
    ),
  );
  const handlers = useJobRead(
    useCallback(async (signal) => {
      const result = await jobApi.handlers({ signal });
      if (!Array.isArray(result.data)) throw new Error('任务类型读取失败，请重试');
      return result.data;
    }, []),
  );
  const calendars = useJobRead(
    useCallback(
      async (signal) =>
        requireJobPage((await jobApi.calendars({ pageNum: 1, pageSize: 100 }, { signal })).data)
          .records,
      [],
    ),
  );
  const settings = useJobRead(
    useCallback(async () => {
      const result = await jobApi.settings();
      return result.data ?? null;
    }, []),
  );
  const existingTriggers = useJobRead(
    useCallback(
      async (signal) => {
        if (!definitionId) return [];
        const result = await jobApi.triggers(definitionId, { signal });
        return Array.isArray(result.data) ? result.data : [];
      },
      [definitionId],
    ),
  );
  const definition = useJobRead(
    useCallback(
      async (signal) => {
        if (!definitionId) return null;
        const result = await jobApi.definition(definitionId, { signal });
        if (!result.data) throw new Error('任务详情响应缺失');
        return result.data;
      },
      [definitionId],
    ),
  );

  // 编辑模式初始化草稿：详情与目标 ID 匹配可用后才标记已加载并冻结 base（version 与策略同一份）；
  // 详情未到/不匹配时不吸收、下次仍会初始化，关闭重开必须重新吸收（loadedId 复位）。
  const loadKey = definitionId ? `edit-${definitionId}` : 'create';
  const detailReady = definitionId
    ? Boolean(definition.data && String(definition.data.id) === String(definitionId))
    : true;
  if (open && loadedId !== loadKey && detailReady) {
    setLoadedId(loadKey);
    setStep(0);
    setFormError('');
    setPendingTriggers([]);
    setEditingTrigger(null);
    if (definitionId && definition.data) {
      const d = definition.data;
      setDraftBase(d);
      setJobCode(d.jobCode);
      setName(d.name);
      setOwnerNamespace(d.ownerNamespace);
      setHandlerType(d.handlerType);
      setDescription(d.description ?? '');
      setParametersText(JSON.stringify(d.parameters ?? {}, null, 2));
      setPriority(d.priority != null ? String(d.priority) : '');
      setMaxParallel(d.maxParallel != null ? String(d.maxParallel) : '1');
      setConcurrencyPolicy(
        (JOB_CONCURRENCY_POLICIES as readonly string[]).includes(d.concurrencyPolicy)
          ? d.concurrencyPolicy
          : 'SERIAL',
      );
      setPolicyDraft(initPolicyDraft(d.policy));
    } else if (!definitionId) {
      setDraftBase(null);
      setJobCode(`task-${newRequestId()}`);
      setName('');
      setOwnerNamespace('system');
      setHandlerType('');
      setDescription('');
      setParametersText('{}');
      setPriority('0');
      setMaxParallel('1');
      setConcurrencyPolicy('SERIAL');
      setPolicyDraft(initPolicyDraft(null));
    }
  }
  if (!open && (loadedId !== '' || draftBase !== null)) {
    setLoadedId('');
    setDraftBase(null);
  }

  const saveSchedules = async (saved: JobDefinition, signal: AbortSignal) => {
    try {
      for (const input of pendingTriggers) {
        if (signal.aborted) return { definition: saved };
        const result = await jobApi.createTrigger(saved.id, {
          ...input,
          expectedDefinitionVersion: saved.version,
        });
        if (!result.data) throw new Error('执行计划保存响应缺失');
      }
      return { definition: saved };
    } catch (failure) {
      return {
        definition: saved,
        message: `任务已保存，但执行计划未全部确认。请重新打开任务检查，避免重复创建。${failure instanceof Error ? failure.message : '请检查网络后重试。'}`,
      };
    }
  };
  const save = useJobCommand<{ definition: JobDefinition; message?: string }, []>({
    action: definitionId ? 'update' : 'create',
    run: async (_requestId, _signal) => {
      let parsedParameters: unknown;
      try {
        parsedParameters = JSON.parse(parametersText || '{}');
      } catch {
        throw new Error('任务参数不是合法 JSON，请修正后再保存');
      }
      if (
        typeof parsedParameters !== 'object' ||
        parsedParameters === null ||
        Array.isArray(parsedParameters)
      ) {
        throw new Error('任务参数需为 JSON 对象');
      }
      const parameters = parsedParameters as Record<string, unknown>;
      if (!(JOB_CONCURRENCY_POLICIES as readonly string[]).includes(concurrencyPolicy)) {
        throw new Error('并发策略需为 SERIAL/SKIP_IF_RUNNING/PARALLEL/REPLACE');
      }
      const priorityOverride = priority.trim() ? parsePolicyNumber(priority, '优先级', 0, 9) : null;
      const maxParallelOverride = maxParallel.trim()
        ? parsePolicyNumber(maxParallel, '最大并行数', 1, 1024)
        : null;
      const policy = buildPolicy(policyDraft, draftBase?.policy ?? null);
      if (definitionId) {
        if (!draftBase) throw new Error('任务详情尚未加载完成，请稍后重试');
        const result = await jobApi.saveDefinition(definitionId, {
          expectedVersion: draftBase.version,
          name: name.trim(),
          ...(ownerNamespace.trim() ? { ownerNamespace: ownerNamespace.trim() } : {}),
          ...(handlerType ? { handlerType } : {}),
          ...(description.trim() ? { description: description.trim() } : { description: null }),
          parameters,
          policy,
          ...(priorityOverride !== null ? { priority: priorityOverride } : {}),
          ...(maxParallelOverride !== null ? { maxParallel: maxParallelOverride } : {}),
          concurrencyPolicy,
        });
        if (!result.data) throw new Error('保存响应缺失');
        return saveSchedules(result.data, _signal);
      }
      const result = await jobApi.createDefinition({
        jobCode: jobCode.trim(),
        name: name.trim(),
        ownerNamespace: ownerNamespace.trim(),
        handlerType,
        ...(description.trim() ? { description: description.trim() } : {}),
        parameters,
        policy,
        ...(priorityOverride !== null ? { priority: priorityOverride } : {}),
        ...(maxParallelOverride !== null ? { maxParallel: maxParallelOverride } : {}),
        concurrencyPolicy,
      });
      if (!result.data) throw new Error('创建响应缺失');
      return saveSchedules(result.data, _signal);
    },
    onSuccess: (result) => {
      if (result.message) {
        setIncompleteSave({
          definition: result.definition,
          message: result.message,
        });
        return;
      }
      setPendingTriggers([]);
      onSaved(result.definition);
    },
  });

  const validateStep = (): string => {
    if (step === 0 || step === 2) {
      if (!definitionId && !jobCode.trim()) return '业务编码必填';
      if (!name.trim()) return '任务名称必填';
      if (!ownerNamespace.trim()) return '所属模块必填';
      if (!handlerType) return '请选择任务类型，网站操作请在“网站与账号”中配置';
      try {
        const parsed: unknown = JSON.parse(parametersText || '{}');
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed))
          return '任务参数需为 JSON 对象';
      } catch {
        return '任务参数不是合法 JSON';
      }
      if (definitionId && !draftBase) return '任务详情尚未加载完成，请稍后重试';
    }
    if (step === 2) {
      try {
        if (priority.trim()) parsePolicyNumber(priority, '优先级', 0, 9);
        if (maxParallel.trim()) parsePolicyNumber(maxParallel, '最大并行数', 1, 1024);
      } catch (error) {
        return error instanceof Error ? error.message : String(error);
      }
      if (!(JOB_CONCURRENCY_POLICIES as readonly string[]).includes(concurrencyPolicy))
        return '并发策略需为 SERIAL/SKIP_IF_RUNNING/PARALLEL/REPLACE';
    }
    if (step === 2) {
      const message = policyDraftError(policyDraft);
      if (message) return message;
    }
    return '';
  };

  const diffRows = useMemo(() => {
    const rows: Array<{ label: string; before: string; after: string }> = [];
    try {
      if (definitionId) {
        if (!draftBase) {
          rows.push({ label: '任务详情', before: '—', after: '尚未加载完成' });
          return rows;
        }
        const d = draftBase;
        if (name.trim() !== d.name)
          rows.push({ label: '名称', before: d.name, after: name.trim() });
        if (description.trim() !== (d.description ?? ''))
          rows.push({
            label: '说明',
            before: d.description ?? '—',
            after: description.trim() || '—',
          });
        const priorityAfter = priority.trim()
          ? String(parsePolicyNumber(priority, '优先级', 0, 9))
          : '—';
        if (priorityAfter !== String(d.priority ?? '—'))
          rows.push({
            label: '优先级',
            before: String(d.priority ?? '—'),
            after: priorityAfter,
          });
        const parallelAfter = maxParallel.trim()
          ? String(parsePolicyNumber(maxParallel, '最大并行数', 1, 1024))
          : '—';
        if (parallelAfter !== String(d.maxParallel ?? '—'))
          rows.push({
            label: '最大并行',
            before: String(d.maxParallel ?? '—'),
            after: parallelAfter,
          });
        if (concurrencyPolicy !== (d.concurrencyPolicy ?? ''))
          rows.push({
            label: '并发策略',
            before: d.concurrencyPolicy ?? '—',
            after: concurrencyPolicy,
          });
        if (parametersText.trim() !== JSON.stringify(d.parameters ?? {}, null, 2).trim())
          rows.push({
            label: '任务参数',
            before: JSON.stringify(d.parameters ?? {}),
            after: parametersText,
          });
        const before = JSON.stringify(d.policy ?? {});
        const after = JSON.stringify(buildPolicy(policyDraft, d.policy ?? null));
        if (before !== after)
          rows.push({
            label: '策略覆盖',
            before: before.slice(0, 60) + '…',
            after: after.slice(0, 60) + '…',
          });
      } else {
        rows.push({ label: '业务编码', before: '—', after: jobCode.trim() });
        rows.push({ label: '名称', before: '—', after: name.trim() });
        rows.push({
          label: '所属模块',
          before: '—',
          after: ownerNamespace.trim(),
        });
        rows.push({
          label: '任务类型',
          before: '—',
          after: handlerName(handlerType),
        });
        if (priority.trim()) rows.push({ label: '优先级', before: '—', after: priority.trim() });
        rows.push({
          label: '最大并行',
          before: '—',
          after: maxParallel.trim(),
        });
        rows.push({ label: '并发策略', before: '—', after: concurrencyPolicy });
      }
    } catch {
      rows.length = 0;
      rows.push({
        label: '差异预览',
        before: '—',
        after: '（覆盖值未通过校验，请返回对应步骤修正）',
      });
    }
    return rows;
  }, [
    definitionId,
    draftBase,
    name,
    description,
    priority,
    maxParallel,
    concurrencyPolicy,
    parametersText,
    policyDraft,
    jobCode,
    ownerNamespace,
    handlerType,
  ]);

  if (!open) return null;

  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        if (!next && !save.pending) {
          if (incompleteSave) onSaved(incompleteSave.definition);
          else onClose();
        }
      }}
    >
      <DialogContent className="max-h-[90dvh] overflow-y-auto sm:max-w-3xl">
        <DialogHeader>
          <DialogTitle>{definitionId ? '编辑任务' : '新建任务'}</DialogTitle>
          <DialogDescription>
            {definitionId
              ? '修改任务内容和执行计划，高级选项可以保持默认。'
              : '填写任务内容、安排时间，确认后保存为草稿，再按需启用。'}
          </DialogDescription>
        </DialogHeader>

        <div className="border-border border-y py-4">
          <SetupSteps
            current={step}
            steps={STEPS.map((title, index) => ({
              title,
              onClick:
                index < step
                  ? () => {
                      setStep(index);
                      setFormError('');
                    }
                  : undefined,
            }))}
          />
        </div>

        <fieldset disabled={save.pending || Boolean(incompleteSave)} className="min-w-0 space-y-4">
          {definitionId ? (
            <AdminLoadNotice
              error={definition.error}
              hasData={Boolean(definition.data)}
              onRetry={definition.reload}
            />
          ) : null}
          <AdminLoadNotice
            error={handlers.error}
            hasData={Boolean(handlers.data)}
            onRetry={handlers.reload}
          />

          {step === 0 ? (
            <div className="space-y-3">
              <div className="grid gap-4 sm:grid-cols-2">
                <label className="space-y-1 text-sm">
                  任务名称
                  <Input
                    value={name}
                    onChange={(e) => setName(e.target.value)}
                    placeholder="例如：清理过期运行记录"
                    maxLength={128}
                  />
                </label>
                <label className="space-y-1 text-sm">
                  任务类型
                  <SearchableNativeSelect
                    className={selectClass}
                    value={handlerType}
                    disabled={Boolean(definitionId)}
                    onChange={(e) => setHandlerType(e.target.value)}
                  >
                    <option value="">选择要执行的操作</option>
                    {(handlers.data ?? [])
                      .filter(
                        (handler) => definitionId || !handler.handlerType.startsWith('CHECKIN'),
                      )
                      .map((h: JobHandlerInfo) => (
                        <option
                          key={h.handlerType}
                          value={h.handlerType}
                          disabled={h.available === false}
                        >
                          {handlerName(h.handlerType, h.displayName)}
                          {h.available === false ? '（不可用）' : ''}
                        </option>
                      ))}
                  </SearchableNativeSelect>
                </label>
              </div>
              {(() => {
                const handler = handlers.data?.find(
                  (h: JobHandlerInfo) => h.handlerType === handlerType,
                );
                if (!handler) return null;
                if (handler.available === false) {
                  return (
                    <p className="text-destructive text-sm">
                      该任务类型当前不可用：
                      {handler.unavailableReason || '原因未提供'}
                    </p>
                  );
                }
                if (handler.parameterSchema && handlerType !== 'SYSTEM_RETENTION') {
                  return (
                    <details className="border-border rounded-lg border p-3 text-sm">
                      <summary className="cursor-pointer">查看参数格式说明</summary>
                      <pre className="mt-2 max-h-56 overflow-auto text-xs">
                        {JSON.stringify(handler.parameterSchema, null, 2)}
                      </pre>
                    </details>
                  );
                }
                return null;
              })()}
              {handlerType === 'SYSTEM_RETENTION' ? (
                <RetentionParameters value={parametersText} onChange={setParametersText} />
              ) : handlerType ? (
                <label className="block space-y-1 text-sm">
                  任务参数（JSON）
                  <Textarea
                    className="font-mono text-xs"
                    rows={4}
                    value={parametersText}
                    onChange={(e) => setParametersText(e.target.value)}
                  />
                </label>
              ) : null}
              <label className="block space-y-1 text-sm">
                说明（可选）
                <Textarea
                  rows={2}
                  value={description}
                  onChange={(e) => setDescription(e.target.value)}
                />
              </label>
              <details className="border-border rounded-lg border p-3 text-sm">
                <summary className="cursor-pointer font-medium">任务标识</summary>
                <div className="mt-3 grid gap-3 sm:grid-cols-2">
                  <label className="space-y-1">
                    业务编码（自动生成，创建后不可改）
                    <Input
                      value={jobCode}
                      readOnly={Boolean(definitionId)}
                      maxLength={96}
                      onChange={(event) => setJobCode(event.target.value)}
                    />
                  </label>
                  <label className="space-y-1">
                    所属模块
                    <Input value={ownerNamespace} readOnly />
                  </label>
                </div>
              </details>
            </div>
          ) : null}

          {step === 1 ? (
            editingTrigger ? (
              <TriggerForm
                mode="edit"
                initial={editingTrigger}
                calendars={calendars.data ?? []}
                onSubmit={async (input) => {
                  const result = await jobApi.saveTrigger(editingTrigger.id, input);
                  setEditingTrigger(null);
                  existingTriggers.reload();
                  return result.data != null;
                }}
                onCancel={() => setEditingTrigger(null)}
              />
            ) : (
              <div className="space-y-3">
                <p className="text-muted-foreground text-sm">
                  一条任务可以安排多个执行时间。已有计划修改后立即生效；新增计划在最后确认时保存。
                </p>
                <AdminLoadNotice
                  error={existingTriggers.error}
                  hasData={Boolean(existingTriggers.data)}
                  onRetry={existingTriggers.reload}
                />
                {existingTriggers.data?.length || pendingTriggers.length ? (
                  <div className="border-border overflow-x-auto rounded-lg border">
                    <table className="w-full text-sm">
                      <thead>
                        <tr className="bg-muted/50">
                          <th className="px-3 py-2 text-left">执行计划</th>
                          <th className="px-3 py-2 text-left">状态</th>
                          <th className="px-3 py-2 text-left">操作</th>
                        </tr>
                      </thead>
                      <tbody>
                        {(existingTriggers.data ?? []).map((t: JobTrigger) => (
                          <tr key={String(t.id)} className="border-border border-t">
                            <td className="px-3 py-2">
                              <p>{t.name}</p>
                              <p className="text-muted-foreground mt-1 text-xs">
                                {scheduleSummary(t)} · {t.timezone}
                              </p>
                            </td>
                            <td className="px-3 py-2">
                              {t.status === 'ACTIVE'
                                ? '已启用'
                                : t.status === 'PAUSED'
                                  ? '已暂停'
                                  : t.status}
                            </td>
                            <td className="px-3 py-2">
                              <ActionIcon
                                label="编辑"
                                icon={<Pencil className="size-4" />}
                                onClick={() => setEditingTrigger(t)}
                              />
                              <TriggerActions
                                trigger={t}
                                definitionVersion={definition.data?.version}
                                onChanged={() => {
                                  existingTriggers.reload();
                                  definition.reload();
                                }}
                              />
                            </td>
                          </tr>
                        ))}
                        {pendingTriggers.map((t, index) => (
                          <tr key={`pending-${index}`} className="border-border border-t">
                            <td className="px-3 py-2">
                              <p>{t.name}</p>
                              <p className="text-muted-foreground mt-1 text-xs">
                                {scheduleSummary(t)} · {t.timezone}
                              </p>
                            </td>
                            <td className="px-3 py-2">待创建</td>
                            <td className="px-3 py-2">
                              <Button
                                variant="ghost"
                                size="sm"
                                onClick={() =>
                                  setPendingTriggers(pendingTriggers.filter((_, i) => i !== index))
                                }
                              >
                                移除
                              </Button>
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                ) : !addingTrigger && !existingTriggers.loading ? (
                  <p className="bg-muted/40 text-muted-foreground rounded-lg px-4 py-5 text-sm">
                    尚未安排时间。添加执行计划，或保留为仅手动执行。
                  </p>
                ) : null}
                {addingTrigger ? (
                  <div className="bg-muted/20 border-border rounded-lg border p-4">
                    <h3 className="mb-4 font-medium">添加执行计划</h3>
                    <TriggerForm
                      mode="create"
                      calendars={calendars.data ?? []}
                      onSubmit={async (input) => {
                        setPendingTriggers([...pendingTriggers, input]);
                        setAddingTrigger(false);
                        return true;
                      }}
                      onCancel={() => setAddingTrigger(false)}
                    />
                  </div>
                ) : (
                  <Button variant="outline" onClick={() => setAddingTrigger(true)}>
                    添加执行计划
                  </Button>
                )}
              </div>
            )
          ) : null}

          {step === 2 ? (
            <details className="border-border rounded-lg border p-4">
              <summary className="cursor-pointer text-sm font-medium">
                高级选项：并发、重试与超时
              </summary>
              <div className="mt-4 space-y-4">
                <div className="grid gap-3 sm:grid-cols-3">
                  <label className="space-y-1 text-sm">
                    优先级（越大越先）
                    <Input
                      value={priority}
                      onChange={(e) => setPriority(e.target.value)}
                      placeholder="5"
                    />
                  </label>
                  <label className="space-y-1 text-sm">
                    最大并行数
                    <Input
                      value={maxParallel}
                      onChange={(e) => setMaxParallel(e.target.value)}
                      placeholder="1"
                    />
                  </label>
                  <label className="space-y-1 text-sm">
                    并发策略
                    <SearchableNativeSelect
                      className={selectClass}
                      value={concurrencyPolicy}
                      onChange={(e) => setConcurrencyPolicy(e.target.value)}
                    >
                      {(
                        dicts.data?.job_concurrency_policy?.map((o: DictOption) => ({
                          value: o.value,
                          label: o.label,
                        })) ??
                        JOB_CONCURRENCY_POLICIES.map((value) => ({
                          value,
                          label: value,
                        }))
                      ).map((option) => (
                        <option key={option.value} value={option.value}>
                          {option.label}
                        </option>
                      ))}
                    </SearchableNativeSelect>
                  </label>
                </div>
                <PolicyGroup
                  title="重试"
                  fields={RETRY_FIELDS}
                  draft={policyDraft}
                  onChange={(key, next) => setPolicyDraft({ ...policyDraft, [key]: next })}
                  defaults={settings.data?.retry as Record<string, unknown> | undefined}
                  strategyField
                />
                <PolicyGroup
                  title="超时"
                  fields={TIMEOUT_FIELDS}
                  draft={policyDraft}
                  onChange={(key, next) => setPolicyDraft({ ...policyDraft, [key]: next })}
                  defaults={settings.data?.timeout as Record<string, unknown> | undefined}
                />
              </div>
            </details>
          ) : null}

          {step === 2 ? (
            <details className="border-border rounded-lg border p-4">
              <summary className="cursor-pointer text-sm font-medium">
                高级选项：失败保护与记录保留
              </summary>
              <div className="mt-4 space-y-4">
                <PolicyGroup
                  title="连续失败保护"
                  fields={CIRCUIT_FIELDS}
                  draft={policyDraft}
                  onChange={(key, next) => setPolicyDraft({ ...policyDraft, [key]: next })}
                  defaults={settings.data?.circuit as Record<string, unknown> | undefined}
                  booleanField="circuit.enabled"
                />
                <PolicyGroup
                  title="保留"
                  fields={RETENTION_FIELDS}
                  draft={policyDraft}
                  onChange={(key, next) => setPolicyDraft({ ...policyDraft, [key]: next })}
                  defaults={settings.data?.retention as Record<string, unknown> | undefined}
                />
                <p className="text-muted-foreground text-xs">
                  保留天数填 0 表示永久保留。选择“继承默认”即可使用调度设置中的全局策略。
                </p>
              </div>
            </details>
          ) : null}

          {step === 2 ? (
            <div className="space-y-3">
              <div className="bg-muted/50 rounded-lg p-4">
                <p className="text-base font-semibold">{name}</p>
                <p className="text-muted-foreground mt-1 text-sm">{handlerName(handlerType)}</p>
                <p className="mt-3 text-sm">
                  {pendingTriggers.length + (existingTriggers.data?.length ?? 0)
                    ? `共 ${pendingTriggers.length + (existingTriggers.data?.length ?? 0)} 条执行计划`
                    : '仅手动执行：尚未添加执行计划'}
                </p>
                {pendingTriggers.map((trigger, index) => (
                  <p key={index} className="mt-1 text-sm">
                    {scheduleSummary(trigger)} · {trigger.timezone}
                  </p>
                ))}
                <p className="text-muted-foreground mt-3 text-xs leading-relaxed">
                  {definitionId
                    ? '保存后更新任务配置。'
                    : '创建后为草稿。确认无误后，在任务列表的“更多”中启用。'}
                  {settings.data?.engine?.dispatcherEnabled === false
                    ? ' 自动调度当前关闭，开启后任务才会运行。'
                    : ''}
                </p>
              </div>
              <details className="border-border rounded-lg border p-3">
                <summary className="cursor-pointer text-sm font-medium">查看完整配置变更</summary>
                <div className="mt-3 overflow-x-auto">
                  <table className="w-full text-sm">
                    <thead>
                      <tr className="bg-muted/50">
                        <th className="px-3 py-2 text-left">字段</th>
                        <th className="px-3 py-2 text-left">保存前</th>
                        <th className="px-3 py-2 text-left">保存后</th>
                      </tr>
                    </thead>
                    <tbody>
                      {diffRows.map((row) => (
                        <tr key={row.label} className="border-border border-t">
                          <td className="px-3 py-2">{row.label}</td>
                          <td className="px-3 py-2 font-mono text-xs">{row.before}</td>
                          <td className="px-3 py-2 font-mono text-xs">{row.after}</td>
                        </tr>
                      ))}
                      {pendingTriggers.length ? (
                        <tr className="border-border border-t">
                          <td className="px-3 py-2">新增执行计划</td>
                          <td className="px-3 py-2">—</td>
                          <td className="px-3 py-2">
                            {pendingTriggers.map((t) => t.name).join('、')}
                          </td>
                        </tr>
                      ) : null}
                    </tbody>
                  </table>
                </div>
              </details>
            </div>
          ) : null}

          {formError ? <p className="text-destructive text-sm">{formError}</p> : null}
          {save.error ? <p className="text-destructive text-sm">{save.error}</p> : null}

          <div className="bg-background border-border sticky bottom-0 flex items-center justify-between border-t pt-4">
            <Button
              variant="outline"
              onClick={step === 0 ? onClose : () => setStep(step - 1)}
              disabled={save.pending}
            >
              {step === 0 ? '取消' : '上一步'}
            </Button>
            {step < STEPS.length - 1 ? (
              <Button
                onClick={() => {
                  const message = validateStep();
                  if (message) {
                    setFormError(message);
                    return;
                  }
                  setFormError('');
                  setStep(step + 1);
                }}
                disabled={
                  save.pending ||
                  addingTrigger ||
                  Boolean(editingTrigger) ||
                  (!!definitionId && !draftBase)
                }
              >
                下一步
              </Button>
            ) : (
              <Button
                onClick={async () => {
                  const message = validateStep();
                  if (message) {
                    setFormError(message);
                    return;
                  }
                  setFormError('');
                  await save.submit();
                }}
                disabled={save.pending || Boolean(incompleteSave) || (!!definitionId && !draftBase)}
              >
                {save.pending ? '保存中…' : definitionId ? '保存修改' : '创建任务'}
              </Button>
            )}
          </div>
        </fieldset>
        {incompleteSave ? (
          <div role="alert" className="border-border space-y-3 rounded-lg border p-4 text-sm">
            <p>{incompleteSave.message}</p>
            <Button onClick={() => onSaved(incompleteSave.definition)}>
              返回列表检查已保存任务
            </Button>
          </div>
        ) : null}
      </DialogContent>
    </Dialog>
  );
}

function RetentionParameters({
  value,
  onChange,
}: {
  value: string;
  onChange: (value: string) => void;
}) {
  let parameters: Record<string, unknown>;
  try {
    parameters = JSON.parse(value);
  } catch {
    return <p className="text-destructive text-sm">参数无法读取，请重新打开任务。</p>;
  }
  const update = (key: string, next: unknown) =>
    onChange(JSON.stringify({ ...parameters, [key]: next }, null, 2));
  return (
    <div className="bg-muted/30 grid gap-4 rounded-lg p-4 sm:grid-cols-2">
      <div className="space-y-1 text-sm">
        <p>清理范围</p>
        <p className="text-muted-foreground">
          {parameters.mode === 'HISTORY'
            ? '按已批准的历史清理计划执行'
            : '过期文件、运行记录与账本'}
        </p>
      </div>
      <label className="space-y-1 text-sm">
        每批最多处理条数
        <Input
          type="number"
          min={1}
          max={1000}
          value={parameters.batchSize == null ? '' : String(parameters.batchSize)}
          placeholder="默认 1000"
          onChange={(event) =>
            update('batchSize', event.target.value ? Number(event.target.value) : undefined)
          }
        />
      </label>
      <p className="text-muted-foreground text-xs sm:col-span-2">
        按照“调度设置”中的保留天数清理过期数据。
      </p>
    </div>
  );
}

interface PolicyGroupProps {
  title: string;
  fields: Array<{
    key: string;
    path: string;
    label: string;
    placeholder: string;
  }>;
  draft: PolicyDraft;
  onChange: (key: string, next: PolicyFieldDraft) => void;
  defaults?: Record<string, unknown>;
  strategyField?: boolean;
  booleanField?: string;
}

function PolicyGroup({
  title,
  fields,
  draft,
  onChange,
  defaults,
  strategyField,
  booleanField,
}: PolicyGroupProps) {
  return (
    <fieldset className="border-border space-y-3 rounded-lg border p-3">
      <legend className="px-1 text-sm font-medium">{title}</legend>
      {fields.map((field) => {
        const d = draft[field.key] ?? { inherit: true, value: '' };
        const fallback = defaults?.[field.path];
        return (
          <div key={field.key} className="grid items-center gap-2 sm:grid-cols-[auto_1fr_auto]">
            <SearchableNativeSelect
              aria-label={`${title}-${field.label} 模式`}
              className={selectClass}
              value={d.inherit ? 'inherit' : 'override'}
              onChange={(e) =>
                onChange(field.key, {
                  ...d,
                  inherit: e.target.value === 'inherit',
                })
              }
            >
              <option value="inherit">继承默认</option>
              <option value="override">覆盖</option>
            </SearchableNativeSelect>
            {strategyField && field.path === 'strategy' ? (
              <SearchableNativeSelect
                className={selectClass}
                value={d.value || 'EXPONENTIAL'}
                disabled={d.inherit}
                onChange={(e) => onChange(field.key, { ...d, value: e.target.value })}
              >
                {['FIXED', 'LINEAR', 'EXPONENTIAL'].map((s) => (
                  <option key={s} value={s}>
                    {
                      {
                        FIXED: '固定等待',
                        LINEAR: '逐次延长等待',
                        EXPONENTIAL: '指数延长等待',
                      }[s]
                    }
                  </option>
                ))}
              </SearchableNativeSelect>
            ) : booleanField === field.key ? (
              <SearchableNativeSelect
                className={selectClass}
                value={d.value || 'true'}
                disabled={d.inherit}
                onChange={(e) => onChange(field.key, { ...d, value: e.target.value })}
              >
                <option value="true">启用</option>
                <option value="false">停用</option>
              </SearchableNativeSelect>
            ) : (
              <Input
                value={d.value}
                disabled={d.inherit}
                placeholder={field.placeholder}
                onChange={(e) => onChange(field.key, { ...d, value: e.target.value })}
              />
            )}
            <span className="text-muted-foreground text-xs">
              {field.label} · 全局默认：
              {d.inherit
                ? fallback === undefined || fallback === null
                  ? '未配置'
                  : String(fallback)
                : '（覆盖）'}
            </span>
          </div>
        );
      })}
    </fieldset>
  );
}

/** 手动执行入口见 JobCenter 定义列表「执行」操作（JobConfirmAction + jobApi.dispatch）。 */
