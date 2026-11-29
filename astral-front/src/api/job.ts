import client, { request, type ApiResult, type ApiRequestConfig } from './client';
import { beginRequest, endRequest } from '@/lib/requestLoading';
import type { PageResult } from './types';

/** 任务中心 API 合同，来源 docs/checkin-design.md §11/13；后端按批集成。
 * ID 一律为十进制字符串；不将数据库 snapshot/params/policy 等可能包含认证信息的 JSON 直接渲染。
 */
export type JobId = string | number;

export interface JobQuery {
  pageNum: number;
  pageSize: number;
  ownerNamespace?: string;
  status?: string;
  handlerType?: string;
  definitionId?: JobId;
  state?: string;
}

export interface JobDefinition {
  id: JobId;
  version: number;
  jobCode: string;
  name: string;
  ownerNamespace: string;
  handlerType: string;
  status: string;
  priority: number;
  maxParallel: number;
  concurrencyPolicy: string;
  description?: string | null;
  /** Handler 参数原样 JSON；仅按后端声明的 schema 渲染，不回显认证类字段。 */
  parameters?: Record<string, unknown> | null;
  /** 策略覆盖片段；null/缺省表示继承全局默认。 */
  policy?: JobPolicyPatch | null;
}

/** 策略覆盖片段。每项字段支持“继承(null)/覆盖(数值)”；PUT 完整保存时 null 恢复继承。 */
export interface JobPolicyPatch {
  retry?: {
    maxAttempts?: number | null;
    strategy?: string | null;
    baseSeconds?: number | null;
    maxSeconds?: number | null;
  } | null;
  timeout?: {
    attemptSeconds?: number | null;
    executionTtlSeconds?: number | null;
  } | null;
  circuit?: {
    enabled?: boolean | null;
    failureThreshold?: number | null;
    cooldownSeconds?: number | null;
    halfOpenPermits?: number | null;
    recoverySuccesses?: number | null;
    failureWindowSeconds?: number | null;
    errorCategories?: string[] | null;
  } | null;
  retention?: {
    executionDays?: number | null;
    logDays?: number | null;
    artifactDays?: number | null;
    dailyResultDays?: number | null;
    dedupDays?: number | null;
    auditDays?: number | null;
  } | null;
  notification?: {
    windowSeconds?: number | null;
  } | null;
}

/** Handler 能力声明；参数 schema 按后端返回原样透传给动态表单。 */
export interface JobHandlerInfo {
  handlerType: string;
  displayName?: string;
  available?: boolean;
  unavailableReason?: string | null;
  parameterSchema?: Record<string, unknown> | null;
  capabilities?: string[];
  [extra: string]: unknown;
}

export interface JobTrigger {
  id: JobId;
  name: string;
  type: string;
  status: string;
  expression?: string | null;
  timezone: string;
  nextFireAt?: string | null;
  jitterSeconds: number;
  version?: number;
  definitionId?: JobId;
  misfirePolicy?: string | null;
  misfireGraceSeconds?: number | null;
  catchUpLimit?: number | null;
  catchUpAgeSeconds?: number | null;
  calendarId?: JobId | null;
  lastFireAt?: string | null;
  windowStart?: string | null;
  windowEnd?: string | null;
  intervalSeconds?: number | null;
  anchorAt?: string | null;
  fireAt?: string | null;
  upstreamDefinitionId?: JobId | null;
  onOutcome?: string | null;
}

/** 触发器创建/完整保存请求体（§13.4 示例）。创建带 expectedDefinitionVersion，保存带 expectedVersion。
 * 类型专属字段为容错合同（与 job-engine 命名对齐后固化）：仅用户填写时才下发。 */
export interface JobTriggerInput {
  expectedVersion?: number;
  expectedDefinitionVersion?: number;
  name: string;
  type: string;
  expression?: string | null;
  timezone: string;
  misfirePolicy?: string | null;
  misfireGraceSeconds?: number | null;
  catchUpLimit?: number | null;
  catchUpAgeSeconds?: number | null;
  jitterSeconds?: number | null;
  calendarId?: JobId | null;
  status?: string;
  /** DAILY_WINDOW：开始/结束窗口（开始必须早于结束，跨午夜用两条触发器）。 */
  windowStart?: string | null;
  windowEnd?: string | null;
  /** FIXED_DELAY：间隔秒与锚点。 */
  intervalSeconds?: number | null;
  anchorAt?: string | null;
  /** ONCE：一次性计划时刻。 */
  fireAt?: string | null;
  /** DEPENDENCY：上游任务与触发结果。 */
  upstreamDefinitionId?: JobId | null;
  onOutcome?: string | null;
}

export interface JobExecution {
  id: JobId;
  definitionId: JobId;
  version: number;
  state: string;
  outcome?: string | null;
  reasonCode?: string | null;
  source?: string | null;
  triggerId?: JobId | null;
  scheduledFor: string;
  availableAt: string;
  deadlineAt?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
  cancelRequestedAt?: string | null;
  attemptCount: number;
  retryCount: number;
  effectivePriority: number;
  definitionVersion: number;
  scheduleVersion?: number | null;
  businessDate?: string | null;
  nextReconcileAt?: string | null;
  reconcileAttempts?: number;
  reconcileReason?: string | null;
  logState?: string;
  /** 维护扫描的下次检查时刻（BLOCKED 重查/授权等待等，§6.5）。 */
  nextCheckAt?: string | null;
  /** 队列诊断：阻挡原因补充与租约到期（存在才渲染，绝不编造）。 */
  blockedReason?: string | null;
  leaseUntil?: string | null;
  /** 服务端确认执行已停止后提供的证明；只能原样回传。 */
  stopProof?: string | null;
}

export interface JobAttempt {
  id: JobId;
  attemptNo: number;
  kind: string;
  state: string;
  startedAt?: string | null;
  finishedAt?: string | null;
  errorCode?: string | null;
}

export interface JobLog {
  sequenceNo: number;
  attemptId?: JobId | null;
  occurredAt: string;
  phase: string;
  stepId?: string | null;
  level: string;
  eventCode: string;
  elapsedMs?: number | null;
  details?: Record<string, unknown> | null;
}

export interface JobLogPage {
  records: JobLog[];
  nextSequence: number;
  hasMore: boolean;
  logState: string;
  incompleteRanges?: Array<{
    attemptId: string | null;
    from: string | null;
    to: string;
    droppedCount: number | 'unknown';
  }>;
}

export interface JobCalendarCancelPreview {
  calendarId: JobId;
  calendarVersion: number;
  contentHash: string;
  total: number;
  affected: Array<{
    executionId: JobId;
    definitionId: JobId;
    triggerId: JobId | null;
    state: string;
    businessDate: string | null;
    scheduledFor: string;
  }>;
  truncated: boolean;
}

export interface JobTriggerReplayReceipt {
  triggerId: JobId;
  eventId: string;
  executionId: JobId;
  executionKey: string;
  duplicateRequest: boolean;
  dedupExpiresAt: string | null;
  dedupProtected: boolean;
  detailsRetained: boolean;
}

export interface JobCalendarDatesPreview {
  version: number;
  contentHash: string;
  duplicates: string[];
  changes: Array<{ date: string; action: 'ALLOW' | 'DENY'; previousAction: '' | 'ALLOW' | 'DENY' }>;
}

export interface JobCalendar {
  id: JobId;
  name: string;
  timezone: string;
  enabled: boolean;
  version: number;
  description?: string | null;
  /** 被排除的 ISO 星期数（1=周一、7=周日）；日期 ALLOW 可覆盖。 */
  weekdayRule?: number[] | null;
  dateExceptions?: Array<{
    date: string;
    action: string;
    reason?: string | null;
  }> | null;
  [extra: string]: unknown;
}

/** 队列诊断行：Execution 字段 + 阻挡原因/租约/下次检查等诊断字段，存在才渲染。
 * UNKNOWN 独立列出，不计入失败。 */
export type JobQueueRow = JobExecution & Record<string, unknown>;

export interface JobNode {
  nodeId: string;
  hostLabel: string;
  processId: string;
  state: string;
  /** 后端判定的观察态：心跳过期时为 OFFLINE；展示优先于 state，避免陈旧 ACTIVE。 */
  observedState?: string | null;
  startedAt: string;
  heartbeatAt: string;
  buildVersion: string;
}

export interface JobCircuit {
  id: JobId;
  state: string;
  handlerType?: string | null;
  ownerNamespace?: string | null;
  definitionId?: JobId | null;
  failureCount?: number | null;
  failureThreshold?: number | null;
  cooldownSeconds?: number | null;
  policySource?: string | null;
  nextProbeAt?: string | null;
  version?: number;
  [extra: string]: unknown;
}

export interface JobAuditEvent {
  id: JobId;
  eventId?: string | null;
  actorType?: string | null;
  actorId?: string | null;
  objectType?: string | null;
  objectId?: string | null;
  action?: string | null;
  oldVersion?: number | null;
  newVersion?: number | null;
  requestId?: string | null;
  occurredAt?: string | null;
  summary?: string | null;
  [extra: string]: unknown;
}

export interface JobEventDelivery {
  id: JobId;
  canReplay?: boolean;
  replayBlockedReason?: string | null;
  eventId?: string | null;
  kind?: string | null;
  state?: string | null;
  targetKey?: string | null;
  attempts?: number | null;
  lastAttemptAt?: string | null;
  replayGeneration?: number | null;
  version?: number;
  quotaState?: string | null;
  nextAttemptAt?: string | null;
  finishedAt?: string | null;
  [extra: string]: unknown;
}

/** 引擎运行参数（全局设置 engine 组）：GET 返回完整值；PUT 完整回传，禁止 null 继承。 */
export interface JobEngineSettings {
  dispatcherEnabled?: boolean;
  reconcileMaxAttempts?: number;
  reconcileWindowHours?: number;
  nodeHttpConcurrency?: number;
  nodeBrowserConcurrency?: number;
  leaseSeconds?: number;
  heartbeatSeconds?: number;
  scanSeconds?: number;
  scanBatch?: number;
  maintenanceSeconds?: number;
  reconcileSeconds?: number;
  agingSeconds?: number;
  [extra: string]: unknown;
}

/** 内核配置（GET /settings）。字段同策略片段；完整保存携带 expectedVersion。 */
export interface JobSettings {
  version?: number;
  retry?: JobPolicyPatch['retry'];
  timeout?: JobPolicyPatch['timeout'];
  circuit?: JobPolicyPatch['circuit'];
  retention?: JobPolicyPatch['retention'];
  notification?: JobPolicyPatch['notification'];
  engine?: JobEngineSettings | null;
  [extra: string]: unknown;
}

/** 预览的未来时刻。后端合同字段名可能补充；存在才渲染，绝不编造。 */
export interface JobPreviewMoment {
  fireAt?: string | null;
  utc?: string | null;
  localOffset?: string | null;
  jitterFrom?: string | null;
  jitterTo?: string | null;
  [extra: string]: unknown;
}

export interface JobTriggerPreview {
  moments: JobPreviewMoment[];
  normalizedExpression: string | null;
  stopReason: 'NO_NEXT_FIRE' | 'PREVIEW_LIMIT_REACHED' | null;
  scannedCandidates: number;
  asOfUtc: string;
  horizonUtc: string;
  eventDriven: boolean;
  continuationRequiresCompletion: boolean;
  randomWindowFixed: boolean;
}

export interface JobCommand {
  expectedVersion: number;
  requestId: string;
  reason: string;
}

/** 命令回执。dedupExpiresAt 为 null 表示永久保留；duplicateRequest 表示同 requestId 已受理。 */
export interface JobExecutionReceipt {
  executionId?: JobId;
  executionKey?: string | null;
  state: string;
  duplicateRequest?: boolean;
  dedupProtected?: boolean;
  detailsRetained?: boolean;
  dedupExpiresAt?: string | null;
  dedupGeneration?: number | null;
  [extra: string]: unknown;
}

export interface JobCommandReceipt {
  accepted?: boolean;
  state?: string;
  duplicateRequest?: boolean;
  dedupProtected?: boolean;
  detailsRetained?: boolean;
  dedupExpiresAt?: string | null;
  [extra: string]: unknown;
}

/** 列表缺失不是合法空集；不将未联调响应伪装成零记录。 */
export function requireJobPage<T>(value: PageResult<T> | null | undefined): PageResult<T> {
  if (!value || !Array.isArray(value.records) || !Number.isFinite(value.total)) {
    throw new Error('列表响应缺失，请确认后端接口合同后重试');
  }
  return value;
}

/** 只允许声明的筛选键，省略空值；与后端分页上限保持一致。 */
export function jobQuery(query: JobQuery): JobQuery {
  return {
    pageNum: Math.max(1, Math.trunc(query.pageNum) || 1),
    pageSize: Math.min(100, Math.max(1, Math.trunc(query.pageSize) || 20)),
    ...(query.ownerNamespace?.trim() ? { ownerNamespace: query.ownerNamespace.trim() } : {}),
    ...(query.status ? { status: query.status } : {}),
    ...(query.handlerType?.trim() ? { handlerType: query.handlerType.trim() } : {}),
    ...(query.definitionId !== undefined ? { definitionId: query.definitionId } : {}),
    ...(query.state ? { state: query.state } : {}),
  };
}

/** 新意图生成 requestId；网络重试由调用方复用同一值，不重新生成。 */
export function newRequestId(): string {
  const uuid =
    typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
      ? crypto.randomUUID()
      : `${Date.now().toString(16)}-${Math.random().toString(16).slice(2, 10)}`;
  return uuid;
}

/** requestId 合同：1～128 字符。不合法直接在客户端拦截，避免整趟请求浪费。 */
export function assertRequestId(requestId: string): string {
  if (!requestId?.trim() || requestId.length > 128) {
    throw new Error('requestId 必须为 1～128 字符');
  }
  return requestId;
}

function assertVersion(version: number): number {
  if (!Number.isSafeInteger(version) || version < 1) throw new Error('记录版本必须为正整数');
  return version;
}

/** 仅保留已填写的策略字段；null 显式继承，undefined 不进 payload。 */
export function compactPolicy(
  patch: JobPolicyPatch | null | undefined,
): JobPolicyPatch | undefined {
  if (!patch) return undefined;
  const compacted: JobPolicyPatch = {};
  let any = false;
  for (const group of ['retry', 'timeout', 'circuit', 'retention', 'notification'] as const) {
    const value = patch[group];
    if (value === null) {
      (compacted[group] as unknown) = null;
      any = true;
    } else if (value && typeof value === 'object') {
      (compacted[group] as unknown) = value;
      any = true;
    }
  }
  return any ? compacted : undefined;
}

const ROOT = '/api/v1/admin/job';
const idPath = (id: JobId) => encodeURIComponent(String(id));

/** 共享 client 未暴露 PATCH 包装；这里用同一 axios 实例补齐，并保持全局加载计数
 * 与 request.* 的行为一致（silent 请求不触发全局加载）。响应拦截器仍统一处理业务码。 */
export async function patchRequest<T>(
  url: string,
  data?: unknown,
  config?: ApiRequestConfig,
): Promise<ApiResult<T>> {
  const silent = config?.silent ?? false;
  if (!silent) beginRequest();
  try {
    return await client.request<unknown, ApiResult<T>, unknown>({
      ...config,
      url,
      method: 'patch',
      data,
    });
  } finally {
    if (!silent) endRequest();
  }
}

export const jobApi = {
  // ---- Handler 注册表 ----
  handlers: (config?: ApiRequestConfig) =>
    request.get<JobHandlerInfo[]>(`${ROOT}/handlers`, config),

  // ---- 任务定义 ----
  definitions: (query: JobQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<JobDefinition>>(`${ROOT}/definitions`, {
      ...config,
      params: jobQuery(query),
    }),
  definition: (id: JobId, config?: ApiRequestConfig) =>
    request.get<JobDefinition>(`${ROOT}/definitions/${idPath(id)}`, config),
  createDefinition: (body: {
    expectedVersion?: number;
    jobCode: string;
    name: string;
    ownerNamespace: string;
    handlerType: string;
    description?: string | null;
    parameters?: Record<string, unknown>;
    policy?: JobPolicyPatch;
    priority?: number;
    maxParallel?: number;
    concurrencyPolicy?: string;
  }): Promise<ApiResult<JobDefinition>> => request.post(`${ROOT}/definitions`, body),
  saveDefinition: (
    id: JobId,
    body: {
      expectedVersion: number;
      name: string;
      ownerNamespace?: string;
      handlerType?: string;
      description?: string | null;
      parameters?: Record<string, unknown> | null;
      policy?: JobPolicyPatch | null;
      priority?: number | null;
      maxParallel?: number | null;
      concurrencyPolicy?: string | null;
    },
  ): Promise<ApiResult<JobDefinition>> => request.put(`${ROOT}/definitions/${idPath(id)}`, body),
  patchDefinition: (
    id: JobId,
    body: {
      expectedVersion: number;
      name?: string;
      priority?: number | null;
      description?: string | null;
    },
  ): Promise<ApiResult<JobDefinition>> => patchRequest(`${ROOT}/definitions/${idPath(id)}`, body),
  definitionAction: (
    id: JobId,
    action: 'enable' | 'pause' | 'resume' | 'archive',
    body: { expectedVersion: number; reason?: string },
  ): Promise<ApiResult<JobDefinition>> =>
    request.post(`${ROOT}/definitions/${idPath(id)}/${action}`, body),

  // ---- 触发器 ----
  triggers: (id: JobId, config?: ApiRequestConfig) =>
    request.get<JobTrigger[]>(`${ROOT}/definitions/${idPath(id)}/triggers`, config),
  createTrigger: (definitionId: JobId, body: JobTriggerInput): Promise<ApiResult<JobTrigger>> =>
    request.post(`${ROOT}/definitions/${idPath(definitionId)}/triggers`, body),
  saveTrigger: (triggerId: JobId, body: JobTriggerInput): Promise<ApiResult<JobTrigger>> =>
    request.put(`${ROOT}/triggers/${idPath(triggerId)}`, body),
  archiveTrigger: (
    triggerId: JobId,
    body: { expectedVersion: number; reason?: string },
  ): Promise<ApiResult<JobTrigger>> =>
    request.delete(`${ROOT}/triggers/${idPath(triggerId)}`, { data: body }),
  triggerAction: (
    triggerId: JobId,
    action: 'pause' | 'resume' | 'reset-anchor',
    body: {
      expectedVersion: number;
      requestId?: string;
      reason?: string;
    },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCommandReceipt>> =>
    request.post(`${ROOT}/triggers/${idPath(triggerId)}/${action}`, body, config),
  replayTrigger: (
    triggerId: JobId,
    body: {
      requestId: string;
      expectedVersion: number;
      expectedDefinitionVersion: number;
      eventId: string;
      reason?: string;
    },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobTriggerReplayReceipt>> =>
    request.post(
      `${ROOT}/triggers/${idPath(triggerId)}/replay`,
      {
        requestId: assertRequestId(body.requestId),
        expectedVersion: assertVersion(body.expectedVersion),
        expectedDefinitionVersion: assertVersion(body.expectedDefinitionVersion),
        eventId: body.eventId,
        ...(body.reason ? { reason: body.reason } : {}),
      },
      config,
    ),
  previewTrigger: (
    body: JobTriggerInput & { count?: number },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobPreviewMoment[]>> =>
    request.post(`${ROOT}/triggers/preview`, body, config),

  previewTriggerDetailed: (
    body: JobTriggerInput & { count?: number },
    config?: ApiRequestConfig,
    asOf?: string,
  ): Promise<ApiResult<JobTriggerPreview>> =>
    request.post(`${ROOT}/triggers/preview-details`, body, {
      ...config,
      ...(asOf ? { params: { asOf } } : {}),
    }),

  // ---- 执行 ----
  executions: (query: JobQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<JobExecution>>(`${ROOT}/executions`, {
      ...config,
      params: jobQuery(query),
    }),
  execution: (id: JobId, config?: ApiRequestConfig) =>
    request.get<JobExecution>(`${ROOT}/executions/${idPath(id)}`, config),
  attempts: (id: JobId, config?: ApiRequestConfig) =>
    request.get<JobAttempt[]>(`${ROOT}/executions/${idPath(id)}/attempts`, config),
  logs: (id: JobId, afterSequence: number, config?: ApiRequestConfig) =>
    request.get<JobLogPage>(`${ROOT}/executions/${idPath(id)}/logs`, {
      ...config,
      params: { afterSequence },
    }),
  dispatch: (
    id: JobId,
    command: JobCommand & {
      parameters?: Record<string, unknown>;
      policy?: JobPolicyPatch;
    },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobExecutionReceipt>> =>
    request.post(
      `${ROOT}/definitions/${idPath(id)}/executions`,
      {
        expectedVersion: command.expectedVersion,
        requestId: assertRequestId(command.requestId),
        reason: command.reason,
        ...(command.parameters ? { parameters: command.parameters } : {}),
        ...(compactPolicy(command.policy) ? { policy: compactPolicy(command.policy) } : {}),
      },
      config,
    ),
  cancelExecution: (
    id: JobId,
    body: { requestId: string; expectedVersion: number; reason?: string },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCommandReceipt>> =>
    request.post(
      `${ROOT}/executions/${idPath(id)}/cancel`,
      {
        requestId: assertRequestId(body.requestId),
        expectedVersion: body.expectedVersion,
        ...(body.reason ? { reason: body.reason } : {}),
      },
      config,
    ),
  reconcileExecution: (
    id: JobId,
    body: { requestId: string; expectedVersion: number; reason?: string },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCommandReceipt>> =>
    request.post(
      `${ROOT}/executions/${idPath(id)}/reconcile`,
      {
        requestId: assertRequestId(body.requestId),
        expectedVersion: body.expectedVersion,
        ...(body.reason ? { reason: body.reason } : {}),
      },
      config,
    ),
  retryExecution: (
    id: JobId,
    body: { requestId: string; expectedVersion: number; snapshotMode?: 'SOURCE'; reason?: string },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobExecutionReceipt>> =>
    request.post(
      `${ROOT}/executions/${idPath(id)}/retry`,
      {
        requestId: assertRequestId(body.requestId),
        expectedVersion: body.expectedVersion,
        snapshotMode: body.snapshotMode ?? 'SOURCE',
        ...(body.reason ? { reason: body.reason } : {}),
      },
      config,
    ),
  /** 手动处置 UNKNOWN：结论限 CONFIRMED_SUCCESS / CONFIRMED_NOT_DONE，必须提供停止证明；
   * 证据不足时后端保持 MANUAL，不提供无条件“清隔离并重跑”。 */
  resolveExecution: (
    id: JobId,
    body: {
      requestId: string;
      expectedVersion: number;
      resolution: 'CONFIRMED_SUCCESS' | 'CONFIRMED_NOT_DONE';
      stopProof: string;
      evidenceRefs: string[];
      reason: string;
    },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCommandReceipt>> =>
    request.post(
      `${ROOT}/executions/${idPath(id)}/resolve`,
      {
        requestId: assertRequestId(body.requestId),
        expectedVersion: body.expectedVersion,
        resolution: body.resolution,
        stopProof: body.stopProof,
        evidenceRefs: body.evidenceRefs,
        reason: body.reason,
      },
      config,
    ),

  // ---- 日历 ----
  calendars: (query: JobQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<JobCalendar>>(`${ROOT}/calendars`, {
      ...config,
      params: jobQuery(query),
    }),
  calendar: (id: JobId, config?: ApiRequestConfig) =>
    request.get<JobCalendar>(`${ROOT}/calendars/${idPath(id)}`, config),
  createCalendar: (body: {
    name: string;
    timezone: string;
    description?: string | null;
    weekdayRule?: number[] | null;
  }): Promise<ApiResult<JobCalendar>> => request.post(`${ROOT}/calendars`, body),
  saveCalendar: (
    id: JobId,
    body: {
      expectedVersion: number;
      name: string;
      timezone: string;
      enabled?: boolean;
      description?: string | null;
      weekdayRule?: number[] | null;
    },
  ): Promise<ApiResult<JobCalendar>> => request.put(`${ROOT}/calendars/${idPath(id)}`, body),
  /** 日期例外动作：ALLOW 仅放行已有触发候选，不额外产生 Cron；DENY 排除该日期。 */
  previewCalendarDates: (
    id: JobId,
    body: { dates: string[]; action: 'ALLOW' | 'DENY' },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCalendarDatesPreview>> =>
    request.post(`${ROOT}/calendars/${idPath(id)}/dates/preview`, body, config),
  importCalendarDates: (
    id: JobId,
    body: {
      expectedVersion: number;
      dates: string[];
      action: 'ALLOW' | 'DENY';
      contentHash: string;
      reason?: string;
    },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCalendar>> =>
    request.post(`${ROOT}/calendars/${idPath(id)}/dates/import`, body, config),
  previewCalendarCancel: (
    id: JobId,
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCalendarCancelPreview>> =>
    request.post(`${ROOT}/calendars/${idPath(id)}/executions/cancel-preview`, {}, config),
  cancelCalendarExecutions: (
    id: JobId,
    body: { calendarVersion: number; contentHash: string; requestId: string; reason?: string },
    config?: ApiRequestConfig,
  ): Promise<
    ApiResult<{
      calendarId: JobId;
      calendarVersion: number;
      cancelled: number;
      skipped: number;
      executionIds: JobId[];
      skippedExecutionIds: JobId[];
      reason: string | null;
    }>
  > =>
    request.post(
      `${ROOT}/calendars/${idPath(id)}/executions/cancel`,
      {
        calendarVersion: assertVersion(body.calendarVersion),
        contentHash: body.contentHash,
        requestId: assertRequestId(body.requestId),
        ...(body.reason ? { reason: body.reason } : {}),
      },
      config,
    ),

  // ---- 熔断 ----
  circuits: (query: JobQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<JobCircuit>>(`${ROOT}/circuits`, {
      ...config,
      params: jobQuery(query),
    }),
  resetCircuit: (
    id: JobId,
    body: { expectedVersion: number; requestId: string; reason: string },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCommandReceipt>> =>
    request.post(
      `${ROOT}/circuits/${idPath(id)}/reset`,
      {
        expectedVersion: assertVersion(body.expectedVersion),
        requestId: assertRequestId(body.requestId),
        reason: body.reason,
      },
      config,
    ),

  // ---- 运行监控 ----
  nodes: (config?: ApiRequestConfig) => request.get<JobNode[]>(`${ROOT}/nodes`, config),
  overview: (config?: ApiRequestConfig) =>
    request.get<Record<string, unknown>>(`${ROOT}/overview`, config),
  queue: (query: JobQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<JobQueueRow>>(`${ROOT}/queue`, {
      ...config,
      params: jobQuery(query),
    }),

  // ---- 审计与事件投递 ----
  auditEvents: (query: JobQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<JobAuditEvent>>(`${ROOT}/audit-events`, {
      ...config,
      params: jobQuery(query),
    }),
  eventDeliveries: (query: JobQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<JobEventDelivery>>(`${ROOT}/event-deliveries`, {
      ...config,
      params: jobQuery(query),
    }),
  replayEventDelivery: (
    id: JobId,
    body: { requestId: string; expectedVersion: number; reason: string },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobCommandReceipt>> =>
    request.post(
      `${ROOT}/event-deliveries/${idPath(id)}/replay`,
      {
        requestId: assertRequestId(body.requestId),
        expectedVersion: assertVersion(body.expectedVersion),
        reason: body.reason,
      },
      config,
    ),

  // ---- 内核配置 ----
  settings: (config?: ApiRequestConfig) => request.get<JobSettings>(`${ROOT}/settings`, config),
  /** 完整保存（job.settings.v1）：PUT 回传全部组，禁止 null 继承。
   * 调用方须把 GET 返回的原组内容（含未知字段）合并编辑值后整体提交，不得用 compactPolicy 丢字段。 */
  saveSettings: (body: {
    expectedVersion: number;
    retry: NonNullable<JobPolicyPatch['retry']>;
    timeout: NonNullable<JobPolicyPatch['timeout']>;
    circuit: NonNullable<JobPolicyPatch['circuit']>;
    retention: NonNullable<JobPolicyPatch['retention']>;
    notification: NonNullable<JobPolicyPatch['notification']>;
    engine: JobEngineSettings;
  }): Promise<ApiResult<JobSettings>> => request.put(`${ROOT}/settings`, body),
};
