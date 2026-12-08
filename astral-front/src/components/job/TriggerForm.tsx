/** 触发器表单：创建/编辑共用。Cron 预设+原始输入并显示五段归一结果（§4.3），
 * 预览走后端同一解析器（保存与预览共用，前端不自造推导）；计划时刻、UTC、本地偏移
 * 与抖动范围只渲染后端返回的字段。失败保留草稿，提交中的重复点击复用 requestId。 */
'use client';

import { SearchableNativeSelect } from '@/components/ui/searchable-native-select';

import { useCallback, useEffect, useRef, useState } from 'react';
import { fetchDictOptions, type DictOption } from '@/api/dict';
import {
  jobApi,
  type JobCalendar,
  type JobId,
  type JobPreviewMoment,
  type JobTrigger,
  type JobTriggerInput,
  type JobTriggerPreview,
} from '@/api/job';
import { Button } from '@/components/ui/button';
import { Input } from '@/components/ui/input';
import { normalizeCronInput, parseOptionalNonNegativeInt, useJobCommand } from './useJobCommand';
import { useJobRead } from './JobReadTable';
import { scheduleTime, TRIGGER_NAMES } from './job-presentation';

const selectClass =
  'border-input bg-background mt-1 block h-9 w-full min-w-0 rounded-lg border px-3 text-sm focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring';

/** 设计 §4.2 的触发类型值域；字典提供文案，缺失时显示原始编码。 */
const TRIGGER_TYPE_FALLBACK = [
  'CRON',
  'FIXED_RATE',
  'DAILY_WINDOW',
  'FIXED_DELAY',
  'ONCE',
  'DEPENDENCY',
];
const TIMEZONE_PRESETS = [
  'Asia/Shanghai',
  'UTC',
  'Asia/Tokyo',
  'America/New_York',
  'Europe/London',
];

interface CronPreset {
  id: string;
  label: string;
  /** 需要用户补充的参数描述 */
  fields: Array<{ key: 'hour' | 'minute'; label: string; placeholder: string }>;
  build: (values: Record<string, string>) => string;
}

const CRON_PRESETS: CronPreset[] = [
  {
    id: 'daily',
    label: '每天',
    fields: [
      { key: 'hour', label: '时', placeholder: '8' },
      { key: 'minute', label: '分', placeholder: '30' },
    ],
    build: (v) => `0 ${Number(v.minute ?? 0)} ${Number(v.hour ?? 0)} * * *`,
  },
  {
    id: 'hourly',
    label: '每小时',
    fields: [{ key: 'minute', label: '分', placeholder: '15' }],
    build: (v) => `0 ${Number(v.minute ?? 0)} * * * *`,
  },
  {
    id: 'every30',
    label: '每半小时',
    fields: [],
    build: () => '0 0/30 * * * *',
  },
  {
    id: 'weekdays',
    label: '周一至周五',
    fields: [
      { key: 'hour', label: '时', placeholder: '9' },
      { key: 'minute', label: '分', placeholder: '0' },
    ],
    build: (v) => `0 ${Number(v.minute ?? 0)} ${Number(v.hour ?? 0)} * * MON-FRI`,
  },
  {
    id: 'monthly-last',
    label: '每月最后一天',
    fields: [
      { key: 'hour', label: '时', placeholder: '9' },
      { key: 'minute', label: '分', placeholder: '0' },
    ],
    build: (v) => `0 ${Number(v.minute ?? 0)} ${Number(v.hour ?? 0)} L * *`,
  },
];

export interface TriggerFormProps {
  mode: 'create' | 'edit';
  initial?: JobTrigger | null;
  calendars: JobCalendar[];
  /** 父级提交：创建收集待建触发器，编辑走 saveTrigger。 */
  onSubmit: (input: JobTriggerInput) => Promise<boolean>;
  onCancel: () => void;
  pending?: boolean;
  error?: string;
}

export function TriggerForm(props: TriggerFormProps) {
  return (
    <TriggerFormDraft
      key={`${props.mode}:${props.initial?.id ?? 'new'}:${props.initial?.version ?? 0}`}
      {...props}
    />
  );
}

function TriggerFormDraft({
  mode,
  initial,
  calendars,
  onSubmit,
  onCancel,
  pending,
  error,
}: TriggerFormProps) {
  const [name, setName] = useState(initial?.name ?? '执行计划');
  const [type, setType] = useState(initial?.type ?? 'CRON');
  const [presetId, setPresetId] = useState<string>(initial ? 'raw' : 'daily');
  const [presetValues, setPresetValues] = useState<Record<string, string>>({
    hour: '9',
    minute: '0',
  });
  const [rawExpression, setRawExpression] = useState(initial?.expression ?? '');
  const [timezone, setTimezone] = useState(initial?.timezone ?? 'Asia/Shanghai');
  const [misfirePolicy, setMisfirePolicy] = useState(initial?.misfirePolicy ?? 'SKIP');
  const [graceSeconds, setGraceSeconds] = useState(
    initial?.misfireGraceSeconds != null ? String(initial.misfireGraceSeconds) : '',
  );
  const [catchUpLimit, setCatchUpLimit] = useState(
    initial?.catchUpLimit != null ? String(initial.catchUpLimit) : '',
  );
  const [catchUpAge, setCatchUpAge] = useState(
    initial?.catchUpAgeSeconds != null ? String(initial.catchUpAgeSeconds) : '',
  );
  const [jitter, setJitter] = useState(
    initial?.jitterSeconds != null ? String(initial.jitterSeconds) : '',
  );
  const [calendarId, setCalendarId] = useState(
    initial?.calendarId != null ? String(initial.calendarId) : '',
  );
  const [status, setStatus] = useState(initial?.status ?? 'ACTIVE');
  const [windowStart, setWindowStart] = useState(initial?.windowStart ?? '');
  const [windowEnd, setWindowEnd] = useState(initial?.windowEnd ?? '');
  const [intervalSeconds, setIntervalSeconds] = useState(
    initial?.intervalSeconds == null ? '' : String(initial.intervalSeconds),
  );
  const [anchorAt, setAnchorAt] = useState(initial?.anchorAt ?? '');
  const [fireAt, setFireAt] = useState(initial?.fireAt ?? '');
  const [upstreamId, setUpstreamId] = useState(
    initial?.upstreamDefinitionId == null ? '' : String(initial.upstreamDefinitionId),
  );
  const [onOutcome, setOnOutcome] = useState('SUCCESS');
  const [formError, setFormError] = useState('');
  const [previewSnapshot, setPreviewSnapshot] = useState<{
    key: string;
    value: JobTriggerPreview;
  } | null>(null);
  const activePreview = useRef<AbortController | null>(null);
  const [submittedPreviewKey, setSubmittedPreviewKey] = useState('');

  const dicts = useJobRead(
    useCallback(
      () =>
        fetchDictOptions([
          'job_trigger_type',
          'job_trigger_status',
          'job_misfire_policy',
          'enable_status',
        ]),
      [],
    ),
  );
  const typeOptions: Array<{ value: string; label: string }> =
    dicts.data?.job_trigger_type?.map((o: DictOption) => ({
      value: o.value,
      label: TRIGGER_NAMES[o.value] ?? o.label,
    })) ??
    TRIGGER_TYPE_FALLBACK.map((value) => ({
      value,
      label: TRIGGER_NAMES[value] ?? value,
    }));

  const expression =
    presetId === 'raw'
      ? rawExpression
      : (CRON_PRESETS.find((p) => p.id === presetId)?.build(presetValues) ?? rawExpression);
  const normalization = normalizeCronInput(expression);

  const draftKey = JSON.stringify([
    name,
    type,
    expression,
    timezone,
    misfirePolicy,
    graceSeconds,
    catchUpLimit,
    catchUpAge,
    jitter,
    calendarId,
    status,
    windowStart,
    windowEnd,
    intervalSeconds,
    anchorAt,
    fireAt,
    upstreamId,
    onOutcome,
  ]);
  const draftKeyRef = useRef(draftKey);
  draftKeyRef.current = draftKey;
  useEffect(() => {
    return () => {
      activePreview.current?.abort();
    };
  }, [draftKey]);
  const previewData = previewSnapshot?.key === draftKey ? previewSnapshot.value : null;
  const preview = useJobCommand<
    { key: string; value: JobTriggerPreview } | null,
    [JobTriggerInput, string]
  >({
    action: 'other',
    run: async (_requestId, signal, body, key) => {
      const controller = new AbortController();
      activePreview.current = controller;
      const abort = () => controller.abort();
      signal.addEventListener('abort', abort, { once: true });
      try {
        const aborted = new Promise<null>((resolve) =>
          controller.signal.addEventListener('abort', () => resolve(null), {
            once: true,
          }),
        );
        const result = await Promise.race([
          jobApi.previewTriggerDetailed({ ...body, count: 10 }, { signal: controller.signal }),
          aborted,
        ]);
        if (!result || controller.signal.aborted || key !== draftKeyRef.current) return null;
        if (
          !result.data ||
          !Array.isArray(result.data.moments) ||
          result.data.moments.length > 10 ||
          !['NO_NEXT_FIRE', 'PREVIEW_LIMIT_REACHED', null].includes(result.data.stopReason) ||
          (result.data.normalizedExpression !== null &&
            typeof result.data.normalizedExpression !== 'string') ||
          typeof result.data.eventDriven !== 'boolean' ||
          typeof result.data.continuationRequiresCompletion !== 'boolean' ||
          typeof result.data.randomWindowFixed !== 'boolean' ||
          !Number.isInteger(result.data.scannedCandidates) ||
          result.data.scannedCandidates < 0 ||
          result.data.scannedCandidates > 400 ||
          typeof result.data.asOfUtc !== 'string' ||
          typeof result.data.horizonUtc !== 'string'
        ) {
          throw new Error('预览响应缺失或格式错误，请重试');
        }
        return { key, value: result.data };
      } catch (failure) {
        if (controller.signal.aborted || key !== draftKeyRef.current) return null;
        throw failure;
      } finally {
        signal.removeEventListener('abort', abort);
        if (activePreview.current === controller) activePreview.current = null;
      }
    },
    onSuccess: (result) => {
      if (result && result.key === draftKeyRef.current) setPreviewSnapshot(result);
    },
  });

  const validate = (): string => {
    if (!name.trim()) return '触发器名称必填';
    if (!timezone.trim()) return '时区必填';
    for (const [value, label, min, max] of [
      [jitter, '随机抖动秒', 0, 300],
      [graceSeconds, '宽限秒数', 0, 86400],
      [catchUpLimit, '补跑上限', 1, 1000],
      [catchUpAge, '补跑最大年龄秒', 1, 2592000],
    ] as const) {
      if (
        value.trim() &&
        (!/^\d+$/.test(value.trim()) || Number(value) < min || Number(value) > max)
      ) {
        return `${label}须为 ${min}～${max} 的整数`;
      }
    }
    if (type === 'CRON') {
      if (presetId !== 'raw') {
        const preset = CRON_PRESETS.find((item) => item.id === presetId);
        for (const field of preset?.fields ?? []) {
          const value = presetValues[field.key] ?? '';
          if (!/^\d+$/.test(value) || Number(value) > (field.key === 'hour' ? 23 : 59))
            return field.key === 'hour' ? '小时需为 0～23 的整数' : '分钟需为 0～59 的整数';
        }
      }
      if (normalization.segments !== 6)
        return 'Cron 需 5 或 6 段（秒 分 时 日 月 周），当前为 ' + normalization.segments + ' 段';
      if (!/^[0-9L*/?,\-\sA-Z]+$/.test(normalization.normalized)) return 'Cron 含非法字符';
    }
    if (type === 'DAILY_WINDOW') {
      if (!windowStart || !windowEnd)
        return '每日窗口需填写开始与结束时间（跨午夜请拆成两条触发器）';
      if (windowStart >= windowEnd) return '窗口开始必须早于结束';
    }
    if (type === 'FIXED_DELAY' || type === 'FIXED_RATE') {
      const interval = parseOptionalNonNegativeInt(intervalSeconds);
      if (
        interval === undefined ||
        !/^\d+$/.test(intervalSeconds.trim()) ||
        interval < 1 ||
        interval > 31536000
      )
        return '固定间隔须为 1～31536000 的整数秒';
    }
    if (type === 'ONCE' && !fireAt) return '一次性触发需填写计划时刻';
    if (type === 'DEPENDENCY' && !upstreamId) return '依赖触发需填写上游任务 ID';
    return '';
  };

  const buildInput = (): JobTriggerInput => {
    const grace = parseOptionalNonNegativeInt(graceSeconds);
    const limit = parseOptionalNonNegativeInt(catchUpLimit);
    const age = parseOptionalNonNegativeInt(catchUpAge);
    const jitterValue = parseOptionalNonNegativeInt(jitter);
    return {
      ...(mode === 'edit' && initial?.version != null ? { expectedVersion: initial.version } : {}),
      name: name.trim(),
      type,
      ...(type === 'CRON' ? { expression: expression.trim() } : {}),
      timezone,
      ...(misfirePolicy ? { misfirePolicy } : {}),
      ...(grace !== undefined ? { misfireGraceSeconds: grace } : {}),
      ...(limit !== undefined ? { catchUpLimit: limit } : {}),
      ...(age !== undefined ? { catchUpAgeSeconds: age } : {}),
      ...(jitterValue !== undefined ? { jitterSeconds: jitterValue } : {}),
      ...(calendarId ? { calendarId: calendarId as JobId } : { calendarId: null }),
      ...(status ? { status } : {}),
      ...(type === 'DAILY_WINDOW' ? { windowStart, windowEnd } : {}),
      ...(type === 'FIXED_DELAY' || type === 'FIXED_RATE'
        ? {
            intervalSeconds: parseOptionalNonNegativeInt(intervalSeconds) ?? 0,
            ...(anchorAt ? { anchorAt } : {}),
          }
        : {}),
      ...(type === 'ONCE' ? { fireAt } : {}),
      ...(type === 'DEPENDENCY'
        ? {
            upstreamDefinitionId: upstreamId as JobId,
            ...(onOutcome ? { onOutcome } : {}),
          }
        : {}),
    };
  };

  const commit = useJobCommand<boolean, [JobTriggerInput]>({
    action: 'update',
    run: (_requestId, _signal, input) => onSubmit(input),
  });
  const submit = async () => {
    const message = validate();
    if (message) {
      setFormError(message);
      return;
    }
    setFormError('');
    await commit.submit(buildInput());
  };

  return (
    <div className="space-y-4">
      <div className="grid gap-3 sm:grid-cols-2">
        <label className="space-y-1 text-sm">
          计划名称
          <Input
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="例如 工作日上午执行"
          />
        </label>
        <label className="space-y-1 text-sm">
          重复方式
          <SearchableNativeSelect
            className={selectClass}
            value={type}
            onChange={(e) => setType(e.target.value)}
          >
            {typeOptions.map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </SearchableNativeSelect>
        </label>
      </div>

      {type === 'CRON' ? (
        <div className="border-border space-y-2 rounded-lg border p-3">
          <div className="flex flex-wrap items-center gap-2 text-sm">
            <SearchableNativeSelect
              aria-label="Cron 预设"
              className={selectClass}
              value={presetId}
              onChange={(e) => setPresetId(e.target.value)}
            >
              <option value="raw">自定义 Cron（高级）</option>
              {CRON_PRESETS.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.label}
                </option>
              ))}
            </SearchableNativeSelect>
            {presetId !== 'raw'
              ? (CRON_PRESETS.find((p) => p.id === presetId)?.fields ?? []).map((field) => (
                  <label key={field.key} className="flex items-center gap-2">
                    <Input
                      aria-label={field.label}
                      className="h-9 w-24"
                      type="number"
                      min={0}
                      max={field.key === 'hour' ? 23 : 59}
                      placeholder={field.placeholder}
                      value={presetValues[field.key] ?? ''}
                      onChange={(e) =>
                        setPresetValues({
                          ...presetValues,
                          [field.key]: e.target.value,
                        })
                      }
                    />
                    <span className="text-muted-foreground">
                      {field.key === 'hour' ? '时' : '分'}
                    </span>
                  </label>
                ))
              : null}
          </div>
          {presetId === 'raw' ? (
            <Input
              value={rawExpression}
              onChange={(e) => setRawExpression(e.target.value)}
              placeholder="30 8 * * * 或 0 30 8 * * *（Spring 六段：秒 分 时 日 月 周）"
            />
          ) : null}
          <details className="text-muted-foreground text-xs">
            <summary className="cursor-pointer">查看生成的时间表达式</summary>
            <code className="text-foreground">{normalization.normalized || '—'}</code>
          </details>
        </div>
      ) : null}

      {type === 'DAILY_WINDOW' ? (
        <div className="grid gap-3 sm:grid-cols-2">
          <label className="space-y-1 text-sm">
            窗口开始（HH:mm）
            <Input
              value={windowStart}
              onChange={(e) => setWindowStart(e.target.value)}
              placeholder="08:00"
            />
          </label>
          <label className="space-y-1 text-sm">
            窗口结束（HH:mm，须晚于开始）
            <Input
              value={windowEnd}
              onChange={(e) => setWindowEnd(e.target.value)}
              placeholder="09:30"
            />
          </label>
        </div>
      ) : null}

      {type === 'FIXED_DELAY' || type === 'FIXED_RATE' ? (
        <div className="grid gap-3 sm:grid-cols-2">
          <label className="space-y-1 text-sm">
            间隔秒数
            <Input
              value={intervalSeconds}
              onChange={(e) => setIntervalSeconds(e.target.value)}
              placeholder="3600"
            />
          </label>
          <label className="space-y-1 text-sm">
            锚点时刻（可选，缺省从创建时间起算）
            <Input
              value={anchorAt}
              onChange={(e) => setAnchorAt(e.target.value)}
              placeholder="2026-11-21T00:00:00Z"
            />
          </label>
        </div>
      ) : null}

      {type === 'ONCE' ? (
        <label className="block space-y-1 text-sm">
          一次性计划时刻
          <Input
            value={fireAt}
            onChange={(e) => setFireAt(e.target.value)}
            placeholder="2026-11-21T08:30:00Z"
          />
        </label>
      ) : null}

      {type === 'DEPENDENCY' ? (
        <div className="grid gap-3 sm:grid-cols-2">
          <label className="space-y-1 text-sm">
            上游任务 ID
            <Input
              value={upstreamId}
              onChange={(e) => setUpstreamId(e.target.value)}
              placeholder="上游 definitionId"
            />
          </label>
          <label className="space-y-1 text-sm">
            触发结果（成功含 ALREADY_DONE）
            <SearchableNativeSelect
              className={selectClass}
              value={onOutcome}
              onChange={(e) => setOnOutcome(e.target.value)}
            >
              <option value="SUCCESS">SUCCESS</option>
              <option value="ALREADY_DONE">ALREADY_DONE</option>
            </SearchableNativeSelect>
          </label>
        </div>
      ) : null}

      <div className="grid gap-3 sm:grid-cols-2">
        <label className="space-y-1 text-sm">
          时区
          <Input
            list="job-timezone-presets"
            value={timezone}
            onChange={(e) => setTimezone(e.target.value)}
            placeholder="Asia/Shanghai"
          />
          <datalist id="job-timezone-presets">
            {TIMEZONE_PRESETS.map((tz) => (
              <option key={tz} value={tz} />
            ))}
          </datalist>
        </label>
        <label className="space-y-1 text-sm">
          状态
          <SearchableNativeSelect
            className={selectClass}
            value={status}
            onChange={(e) => setStatus(e.target.value)}
          >
            {(
              dicts.data?.job_trigger_status?.map((o: DictOption) => ({
                value: o.value,
                label: o.label,
              })) ?? [
                { value: 'ACTIVE', label: '已启用' },
                { value: 'PAUSED', label: '已暂停' },
              ]
            ).map((option) => (
              <option key={option.value} value={option.value}>
                {option.label}
              </option>
            ))}
          </SearchableNativeSelect>
        </label>
      </div>

      <p className="text-muted-foreground text-xs">
        Asia/Shanghai 为北京时间。点击“预览未来 10 次”检查实际执行时间。
      </p>
      <details className="border-border rounded-lg border p-3">
        <summary className="cursor-pointer text-sm font-medium">
          高级选项：错过计划、随机延迟与排除日期
        </summary>
        <div className="mt-4 grid gap-3 sm:grid-cols-2">
          <label className="space-y-1 text-sm">
            错过计划时
            <SearchableNativeSelect
              className={selectClass}
              value={misfirePolicy}
              onChange={(e) => setMisfirePolicy(e.target.value)}
            >
              {(
                dicts.data?.job_misfire_policy?.map((o: DictOption) => ({
                  value: o.value,
                  label: o.label,
                })) ?? [
                  { value: 'SKIP', label: '跳过' },
                  { value: 'FIRE_ONCE', label: '补执行一次' },
                  { value: 'CATCH_UP', label: '按上限补执行' },
                ]
              ).map((option) => (
                <option key={option.value} value={option.value}>
                  {option.label}
                </option>
              ))}
            </SearchableNativeSelect>
          </label>
          <label className="space-y-1 text-sm">
            宽限秒数
            <Input
              value={graceSeconds}
              onChange={(e) => setGraceSeconds(e.target.value)}
              placeholder="60"
            />
          </label>
          <label className="space-y-1 text-sm">
            补跑上限（CATCH_UP）
            <Input
              value={catchUpLimit}
              onChange={(e) => setCatchUpLimit(e.target.value)}
              placeholder="3"
            />
          </label>
          <label className="space-y-1 text-sm">
            补跑最大年龄秒
            <Input
              value={catchUpAge}
              onChange={(e) => setCatchUpAge(e.target.value)}
              placeholder="86400"
            />
          </label>
        </div>

        <div className="mt-3 grid gap-3 sm:grid-cols-2">
          <label className="space-y-1 text-sm">
            随机延迟秒数（0 表示不延迟）
            <Input value={jitter} onChange={(e) => setJitter(e.target.value)} placeholder="0" />
          </label>
          <label className="space-y-1 text-sm">
            关联日历（可选，排除/放行日期例外）
            <SearchableNativeSelect
              className={selectClass}
              value={calendarId}
              onChange={(e) => setCalendarId(e.target.value)}
            >
              <option value="">不使用日历</option>
              {calendars.map((cal) => (
                <option key={String(cal.id)} value={String(cal.id)}>
                  {cal.name}（{cal.timezone}）
                </option>
              ))}
            </SearchableNativeSelect>
          </label>
        </div>
      </details>

      <div className="flex flex-wrap items-center gap-2">
        <Button
          type="button"
          variant="outline"
          onClick={async () => {
            const message = validate();
            if (message) {
              setFormError(message);
              return;
            }
            setFormError('');
            setPreviewSnapshot(null);
            setSubmittedPreviewKey(draftKey);
            await preview.submit(buildInput(), draftKey);
          }}
          disabled={preview.pending}
        >
          {preview.pending ? '预览中…' : '预览未来 10 次'}
        </Button>
        {preview.error && submittedPreviewKey === draftKey ? (
          <p className="text-destructive text-sm">{preview.error}</p>
        ) : null}
      </div>

      {previewData ? (
        <div className="space-y-2">
          <p className="text-sm font-medium">未来执行时间 · {timezone}</p>
          {previewData.eventDriven ? (
            <p role="status" className="text-muted-foreground text-sm">
              按所选的上游任务结果触发，不生成固定时间计划。
            </p>
          ) : null}
          {previewData.continuationRequiresCompletion ? (
            <p role="status" className="text-muted-foreground text-sm">
              仅展示首次候选；后续时刻取决于前次执行实际完成时间。
            </p>
          ) : null}
          {previewData.stopReason === 'PREVIEW_LIMIT_REACHED' ? (
            <p role="status" className="text-muted-foreground text-sm">
              已达到预览范围上限，保留以下已找到的计划；这不表示以后不会触发。
            </p>
          ) : null}
          {previewData.stopReason === 'NO_NEXT_FIRE' ? (
            <p role="status" className="text-muted-foreground text-sm">
              当前配置没有更多计划时刻。
            </p>
          ) : null}
          {!previewData.randomWindowFixed ? (
            <p role="status" className="text-muted-foreground text-sm">
              每日窗口尚未固定实际计划点，以下展示候选区间；已保存的计划保持原时刻。
            </p>
          ) : null}
          {!previewData.eventDriven ? (
            <ol className="bg-muted/40 grid gap-2 rounded-lg p-3 text-sm sm:grid-cols-2">
              {previewData.moments.map((moment, index) => (
                <li key={index} className="break-words">
                  <span className="text-muted-foreground mr-2">{index + 1}.</span>
                  {!previewData.randomWindowFixed || moment.jitterFrom !== moment.jitterTo
                    ? `${scheduleTime(moment.jitterFrom, timezone)} ～ ${scheduleTime(moment.jitterTo, timezone)}`
                    : scheduleTime(moment.fireAt ?? moment.utc, timezone)}
                </li>
              ))}
            </ol>
          ) : null}
          <details className="border-border rounded-lg border p-3 text-sm">
            <summary className="cursor-pointer">查看时间计算明细</summary>
            {previewData.normalizedExpression !== null ? (
              <p className="text-muted-foreground my-2">
                服务端归一：<code>{previewData.normalizedExpression}</code>
              </p>
            ) : null}
            {!previewData.eventDriven ? (
              <PreviewMomentsTable
                moments={previewData.moments}
                rangeOnly={!previewData.randomWindowFixed}
              />
            ) : null}
          </details>
        </div>
      ) : null}

      {formError ? <p className="text-destructive text-sm">{formError}</p> : null}
      {error ? <p className="text-destructive text-sm">{error}</p> : null}
      {commit.error ? (
        <p role="alert" className="text-destructive text-sm">
          {commit.error}
        </p>
      ) : null}

      <div className="flex justify-end gap-2">
        <Button
          type="button"
          variant="outline"
          onClick={onCancel}
          disabled={pending || commit.pending}
        >
          取消
        </Button>
        <Button type="button" onClick={submit} disabled={pending || commit.pending}>
          {pending || commit.pending ? '保存中…' : mode === 'edit' ? '保存执行计划' : '添加到任务'}
        </Button>
      </div>
    </div>
  );
}

/** 预览时刻表：只渲染后端实际返回的字段，绝不编造。 */
export function PreviewMomentsTable({
  moments,
  rangeOnly = false,
}: {
  moments: JobPreviewMoment[];
  rangeOnly?: boolean;
}) {
  if (!moments.length) {
    return <p className="text-muted-foreground text-sm">后端未返回计划时刻（可能被日历过滤）。</p>;
  }
  return (
    <div className="border-border overflow-x-auto rounded-lg border">
      <table className="w-full text-sm">
        <thead>
          <tr className="bg-muted/50">
            <th className="px-3 py-2 text-left">{rangeOnly ? '候选起点' : '计划时刻'}</th>
            <th className="px-3 py-2 text-left">UTC</th>
            <th className="px-3 py-2 text-left">本地偏移</th>
            <th className="px-3 py-2 text-left">{rangeOnly ? '候选区间' : '抖动范围'}</th>
          </tr>
        </thead>
        <tbody>
          {moments.map((m, index) => (
            <tr key={index} className="border-border border-t">
              <td className="px-3 py-2">{m.fireAt ?? '—'}</td>
              <td className="px-3 py-2">{m.utc ?? '—'}</td>
              <td className="px-3 py-2">{m.localOffset ?? '—'}</td>
              <td className="px-3 py-2">
                {m.jitterFrom || m.jitterTo ? `${m.jitterFrom ?? '?'} ~ ${m.jitterTo ?? '?'}` : '—'}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}
