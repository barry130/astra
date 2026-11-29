import { request, type ApiResult, type ApiRequestConfig } from './client';
import type { PageResult } from './types';
import {
  assertRequestId,
  newRequestId,
  patchRequest,
  type JobPolicyPatch,
  type JobId,
} from './job';

/** 签到业务 API 合同，来源 docs/checkin-design.md §12/13.3；视图字段与
 * astral-plugin CheckinDtos 的 SiteView/AccountView/... 一致（ID 为十进制字符串，无秘密字段）。 */
export interface CheckinPage<T> {
  records: T[];
  total: number;
  pageNum: number;
  pageSize: number;
}

/** 站点默认任务模板触发器（§3.2/13.3）：与后端 saveTrigger 白名单同构。 */
export interface JobTemplateTrigger {
  name: string;
  type: string;
  status?: string;
  timezone?: string;
  expression?: string;
  intervalSeconds?: number;
  anchorAt?: string;
  windowStart?: string;
  windowEnd?: string;
  fireAt?: string;
  upstreamDefinitionId?: string;
  onOutcome?: string;
  calendarId?: string;
  startAt?: string;
  endAt?: string;
  misfirePolicy?: string;
  misfireGraceSeconds?: number;
  catchUpLimit?: number;
  catchUpAgeSeconds?: number;
  jitterSeconds?: number;
}

/** 模板字段白名单：params/owner/status/handler/秘密字段一律不进模板。 */
export interface JobTemplateView {
  siteId: string;
  siteVersion: number;
  /** null = 模板不设置该字段（应用时不动账号任务现状）。 */
  priority: number | null;
  maxParallel: number | null;
  concurrencyPolicy: string | null;
  /** null = 不动当前覆盖；空对象 = 清空覆盖恢复继承全局。 */
  policy: JobPolicyPatch | null;
  /** 空数组 = 清空模板触发器。 */
  triggers: JobTemplateTrigger[];
}

/** 完整 PUT：六个字段必须齐全（后端按键集精确校验），标量 null=不设置。 */
export interface SaveJobTemplateInput {
  expectedSiteVersion: number;
  priority: number | null;
  maxParallel: number | null;
  concurrencyPolicy: string | null;
  policy: JobPolicyPatch | null;
  triggers: JobTemplateTrigger[];
}

export interface TriggerChange {
  action: 'CREATE' | 'KEEP' | 'REPLACE' | 'REMOVE';
  triggerId: string | null;
  expectedVersion: number | null;
  input: JobTemplateTrigger | null;
}

export interface TargetPreview {
  accountId: string;
  definitionId: string;
  /** apply 时必须按预览冻结回传的定义版本。 */
  expectedVersion: number;
  before: Record<string, unknown>;
  after: Record<string, unknown>;
  triggerChanges: TriggerChange[];
  changed: boolean;
}

export interface ApplyPreview {
  siteVersion: number;
  template: JobTemplateView;
  targets: TargetPreview[];
}

export interface TriggerVersion {
  triggerId: string;
  expectedVersion: number;
}

export interface ApplyJobTemplateTarget {
  accountId: string;
  /** 冻结的绑定关系：后端校验账号未重绑到其他任务。 */
  definitionId: string;
  expectedVersion: number;
  /** 完整的当前触发器 ID+版本集合（多/少/版本错都判冲突）。 */
  triggers: TriggerVersion[];
}

export interface ApplyJobTemplateCommand {
  expectedSiteVersion: number;
  targets: ApplyJobTemplateTarget[];
  reason?: string;
  requestId: string;
}

export interface AppliedTarget {
  accountId: string;
  definitionId: string;
  newVersion: number;
  appliedTriggers: number;
}

export interface ApplyResult {
  requestId: string;
  duplicate: boolean;
  siteVersion: number;
  applied: AppliedTarget[];
}

/** 冲突条目：apply 整批回滚时随标准失败体 data.conflicts 返回。 */
export interface ApplyTargetConflict {
  accountId: string;
  field: string;
  expected: unknown;
  actual: unknown;
}

export interface CheckinSite {
  id: string;
  version: number;
  siteCode: string;
  name: string;
  baseUrl: string;
  allowedOrigins: string[];
  templateType: string;
  executorType: string;
  businessTimezone: string;
  /** 本地业务日切换时刻，HH:mm:ss。 */
  dayResetAt: string;
  publishedWorkflowId: string | null;
  defaultUseProxyPool: boolean;
  defaultProxyGroupId: string | null;
  enabled: boolean;
}

export interface DailySummaryConfig {
  siteId: string | number;
  siteVersion: number;
  definitionId: string | null;
  definitionVersion: number | null;
  definitionStatus: string;
  triggerId: string | null;
  triggerVersion: number | null;
  triggerStatus: string | null;
  timezone: string;
  localTime: string | null;
  nextFireAt: string | null;
}

export interface SaveDailySummaryInput {
  expectedSiteVersion: number;
  expectedDefinitionVersion?: number | null;
  expectedTriggerVersion?: number | null;
  enabled: boolean;
  localTime: string | null;
}

export interface CheckinAccount {
  id: string;
  version: number;
  siteId: string;
  label: string;
  expectedSubject: string;
  jobDefinitionId: string | null;
  authType: string;
  providerId: string | null;
  siteAdapterType: string | null;
  useProxyPool: boolean;
  proxyGroupId: string | null;
  enabled: boolean;
  credentialVersion: string | null;
  sessionHealth: string | null;
  hasCookie: boolean;
  hasAccessToken: boolean;
  hasRefreshToken: boolean;
  lastVerifiedAt: string | null;
}

export interface CheckinProvider {
  id: string;
  version: number;
  providerCode: string;
  name: string;
  adapterType: string;
  enabled: boolean;
  hasClientSecret: boolean;
}

/** Provider 详情（GET /providers/{id}）：白名单字段，密钥只回布尔；不含原始 scopes/capabilities JSON。 */
export interface CheckinProviderDetail extends CheckinProvider {
  issuer: string | null;
  deviceEndpoint: string;
  tokenEndpoint: string;
  revokeEndpoint: string | null;
  clientId: string;
  scopes: string[];
  deviceFlow: boolean;
}

export interface CheckinWorkflow {
  id: string;
  siteId: string;
  versionNo: number;
  state: string;
  executorType: string;
  contentHash: string;
  publishedAt: string | null;
  publishedBy: string | null;
  revokedAt: string | null;
  version: number;
}

export interface CheckinProxyGroup {
  id: string;
  name: string;
  strategy: string;
  stickyScope: string;
  enabled: boolean;
  version: number;
  archivedAt?: string | null;
}

export interface CheckinProxyGroupSettings extends CheckinProxyGroup {
  healthCheckUrl: string | null;
  healthPolicy: {
    intervalSeconds: number;
    failureThreshold: number;
    recoveryThreshold: number;
    minStatus: number;
    maxStatus: number;
  };
}

export interface CheckinProxyNode {
  id: string;
  groupId: string;
  scheme: string;
  host: string;
  port: number;
  weight: number;
  enabled: boolean;
  healthState: string;
  lastCheckedAt: string | null;
  lastLatencyMs: number | null;
  hasUsername: boolean;
  hasPassword: boolean;
  version: number;
  archivedAt?: string | null;
  remark?: string | null;
}

export interface ProxyGroupProbeResult {
  scheduled: number;
  running: number;
  skipped: number;
}

export interface ProxyUnhealthyDeleteResult {
  deleted: number;
  inUse: number;
  probing: number;
}

export interface ProxySubscriptionSettings {
  version: number;
  configured: boolean;
  updatedAt: string | null;
}

export interface ProxySubscriptionPreview {
  token: string;
  vlessAvailable: boolean;
  hysteria2Available: boolean;
  nodes: {
    name: string;
    scheme: string;
    host: string | null;
    port: number | null;
    supported: boolean;
    reason: string | null;
  }[];
}

export interface ProxySubscriptionResult {
  added: number;
  skipped: number;
  unsupported: number;
  version: number;
}

export interface CheckinDailyResult {
  id: string;
  siteId: string;
  accountId: string;
  businessDate: string;
  status: string;
  executionId: string | null;
  executionRef: string | null;
  operationId: string | null;
  verifiedAt: string | null;
}

/** 人工执行入队回执（§13.1/§13.4）：去重身份与保留状态随执行返回。
 * duplicateRequest=同一 requestId 重复请求返回原执行；dedupExpiresAt 为 null 表示去重记录永久保留。 */
export interface CheckinExecutionReceipt {
  executionId: string;
  state: string;
  duplicateRequest: boolean;
  dedupProtected: boolean;
  detailsRetained: boolean;
  dedupExpiresAt: string | null;
}

/** 授权尝试视图（CheckinDtos.AuthAttemptView）。短期验证信息（验证链接/用户码）
 * 由 GET /auth-attempts/{id} 授权端点附加返回；未下发的字段不渲染。 */
/** 设备码短期验证信息仅在调用者持有且活动中的 attempt 上返回（terminal 响应省略）；
 * 永不返回 device_code/access/refresh token。 */
export interface CheckinAuthVerification {
  userCode?: string | null;
  verificationUri?: string | null;
  verificationUriComplete?: string | null;
  intervalSeconds?: number | null;
  expiresAt?: string | null;
}

export interface CheckinAuthAttempt {
  id: string;
  accountId: string;
  kind: string;
  state: string;
  expiresAt: string | null;
  failureCode: string | null;
  providerId?: string | null;
  verification?: CheckinAuthVerification | null;
}

export interface CheckinWorkflowValidateReport {
  valid: boolean;
  errors: Array<{ path: string; code: string }>;
}

export interface CheckinQuery {
  pageNum: number;
  pageSize: number;
  siteId?: string | number;
  accountId?: string | number;
  enabled?: boolean;
  state?: string;
  fromDate?: string;
  toDate?: string;
  groupId?: string | number;
  healthState?: string;
}

/** 列表缺失不是合法空集；后端合同未就绪时如实报错，不伪装成零记录。 */
export function requireCheckinPage<T>(value: CheckinPage<T> | null | undefined): CheckinPage<T> {
  if (
    !value ||
    !Array.isArray(value.records) ||
    !Number.isFinite(value.total) ||
    !Number.isFinite(value.pageNum) ||
    !Number.isFinite(value.pageSize)
  ) {
    throw new Error('签到分页响应缺失');
  }
  return value;
}

/** 只发送声明的筛选键；siteId/accountId 允许 0，空串省略。 */
export function checkinQuery(query: CheckinQuery): CheckinQuery {
  return {
    pageNum: Math.max(1, Math.trunc(query.pageNum) || 1),
    pageSize: Math.min(100, Math.max(1, Math.trunc(query.pageSize) || 20)),
    ...(query.siteId !== undefined && query.siteId !== '' ? { siteId: query.siteId } : {}),
    ...(query.accountId !== undefined && query.accountId !== ''
      ? { accountId: query.accountId }
      : {}),
    ...(query.enabled === undefined ? {} : { enabled: query.enabled }),
    ...(query.state ? { state: query.state } : {}),
    ...(query.fromDate ? { fromDate: query.fromDate } : {}),
    ...(query.toDate ? { toDate: query.toDate } : {}),
    ...(query.groupId !== undefined && query.groupId !== '' ? { groupId: query.groupId } : {}),
    ...(query.healthState ? { healthState: query.healthState } : {}),
  };
}

const ROOT = '/api/v1/admin/plugin/checkin';
const idPath = (id: string | number) => encodeURIComponent(String(id));

/** Provider 客户端密钥三态归一（§13.5）：null/空白不发送字段（创建=未配置，保存=保留旧值）；有值 trim 后发送。 */
function optionalClientSecret(secret: string | null | undefined): { clientSecret?: string } {
  const trimmed = secret == null ? '' : secret.trim();
  return trimmed ? { clientSecret: trimmed } : {};
}

/** Cookie 导入载荷：header 或 cookies 二选一；值只随本次请求提交，不回显。 */
export interface BrowserStorageInput {
  origins: Array<{ origin: string; localStorage: Array<{ name: string; value: string }> }>;
}

export interface CookieImportInput {
  targetOrigin: string;
  browserStorage?: BrowserStorageInput;
  header?: string;
  cookies?: Array<{
    name: string;
    value: string;
    domain?: string;
    path?: string;
    expiresAt?: string;
  }>;
}

export const checkinApi = {
  // ---- 站点 ----
  sites: (query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<CheckinPage<CheckinSite>>(`${ROOT}/sites`, {
      ...config,
      params: checkinQuery(query),
    }),
  site: (id: string | number, config?: ApiRequestConfig) =>
    request.get<CheckinSite>(`${ROOT}/sites/${idPath(id)}`, config),
  createSite: (body: {
    siteCode: string;
    name: string;
    baseUrl: string;
    allowedOrigins?: string[];
    templateType: string;
    executorType: string;
    businessTimezone: string;
    dayResetAt: string;
  }): Promise<ApiResult<CheckinSite>> => request.post(`${ROOT}/sites`, body),
  /** 完整保存。siteCode 创建后不可变；PUT/PATCH 带 expectedVersion 并发控制。 */
  saveSite: (
    id: string | number,
    body: {
      expectedVersion: number;
      name: string;
      baseUrl: string;
      allowedOrigins?: string[];
      templateType: string;
      executorType: string;
      businessTimezone: string;
      dayResetAt: string;
    },
  ): Promise<ApiResult<CheckinSite>> => request.put(`${ROOT}/sites/${idPath(id)}`, body),
  patchSite: (
    id: string | number,
    body: { expectedVersion: number; enabled: boolean },
  ): Promise<ApiResult<CheckinSite>> => patchRequest(`${ROOT}/sites/${idPath(id)}`, body),
  archiveSite: (
    id: string | number,
    body: { expectedVersion: number; reason?: string },
  ): Promise<ApiResult<CheckinSite>> => request.post(`${ROOT}/sites/${idPath(id)}/archive`, body),

  // ---- 工作流版本 ----
  workflows: (id: string | number, query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<CheckinPage<CheckinWorkflow>>(`${ROOT}/sites/${idPath(id)}/workflow-versions`, {
      ...config,
      params: checkinQuery(query),
    }),
  /** 保存新草稿。content 为结构化 JSON（与后端 DSL schemaVersion 一致），原样提交。 */
  saveWorkflowDraft: (
    siteId: string | number,
    body: { expectedSiteVersion: number; executorType: string; content: unknown },
  ): Promise<ApiResult<CheckinWorkflow>> =>
    request.post(`${ROOT}/sites/${idPath(siteId)}/workflow-versions`, body),
  workflowValidate: (id: string | number): Promise<ApiResult<CheckinWorkflowValidateReport>> =>
    request.post(`${ROOT}/workflow-versions/${idPath(id)}/validate`),
  workflowPublish: (
    id: string | number,
    body: { expectedSiteVersion: number },
  ): Promise<ApiResult<CheckinWorkflow>> =>
    request.post(`${ROOT}/workflow-versions/${idPath(id)}/publish`, body),
  dailySummary: (siteId: string | number, config?: ApiRequestConfig) =>
    request.get<DailySummaryConfig>(`${ROOT}/sites/${idPath(siteId)}/daily-summary`, config),
  saveDailySummary: (
    siteId: string | number,
    body: SaveDailySummaryInput,
    config?: ApiRequestConfig,
  ): Promise<ApiResult<DailySummaryConfig>> =>
    request.put(
      `${ROOT}/sites/${idPath(siteId)}/daily-summary`,
      {
        expectedSiteVersion: body.expectedSiteVersion,
        ...(body.expectedDefinitionVersion == null
          ? {}
          : { expectedDefinitionVersion: body.expectedDefinitionVersion }),
        ...(body.expectedTriggerVersion == null
          ? {}
          : { expectedTriggerVersion: body.expectedTriggerVersion }),
        enabled: body.enabled,
        localTime: body.localTime,
      },
      config,
    ),
  /** 站点默认任务模板（§3.2/13.3）：读取。 */
  jobTemplate: (siteId: string | number, config?: ApiRequestConfig) =>
    request.get<JobTemplateView>(`${ROOT}/sites/${idPath(siteId)}/job-template`, config),
  /** 完整 PUT 保存模板：expectedSiteVersion 乐观锁，六字段必齐全。 */
  saveJobTemplate: (
    siteId: string | number,
    body: SaveJobTemplateInput,
    config?: ApiRequestConfig,
  ): Promise<ApiResult<JobTemplateView>> =>
    request.put(`${ROOT}/sites/${idPath(siteId)}/job-template`, body, config),
  /** 只读预览（≤100 账号）：返回 before/after 差异与需冻结回传的全部版本。 */
  applyJobTemplatePreview: (
    siteId: string | number,
    body: { accountIds: string[] },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<ApplyPreview>> =>
    request.post(`${ROOT}/sites/${idPath(siteId)}/apply-job-template/preview`, body, config),
  /** 应用模板：targets 按预览冻结回传，requestId 幂等；冲突整批回滚并明确冲突账号。 */
  applyJobTemplate: (
    siteId: string | number,
    body: ApplyJobTemplateCommand,
    config?: ApiRequestConfig,
  ): Promise<ApiResult<ApplyResult>> =>
    request.post(`${ROOT}/sites/${idPath(siteId)}/apply-job-template`, body, config),

  // ---- 账号 ----
  accounts: (query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<CheckinPage<CheckinAccount>>(`${ROOT}/accounts`, {
      ...config,
      params: checkinQuery(query),
    }),
  account: (id: string | number, config?: ApiRequestConfig) =>
    request.get<CheckinAccount>(`${ROOT}/accounts/${idPath(id)}`, config),
  /** authType 仅 COOKIE_IMPORT / DEVICE_CODE（BROWSER 是 executorType，不是认证方式）。 */
  /** 创建携带 expectedSiteVersion（取当前站点版本），与后端 CreateAccount 合同一致。 */
  createAccount: (body: {
    siteId: string;
    expectedSiteVersion: number;
    label: string;
    expectedSubject: string;
    authType: 'COOKIE_IMPORT' | 'DEVICE_CODE';
    providerId?: string | null;
    siteAdapterType: string;
    useProxyPool?: boolean;
    proxyGroupId?: string | null;
    userAgent?: string;
    enabled?: boolean;
  }): Promise<ApiResult<CheckinAccount>> => request.post(`${ROOT}/accounts`, body),
  saveAccount: (
    id: string | number,
    body: {
      expectedVersion: number;
      label: string;
      expectedSubject: string;
      authType: 'COOKIE_IMPORT' | 'DEVICE_CODE';
      providerId?: string | null;
      siteAdapterType: string;
      useProxyPool: boolean;
      proxyGroupId?: string | null;
      userAgent?: string;
      enabled: boolean;
    },
  ): Promise<ApiResult<CheckinAccount>> => request.put(`${ROOT}/accounts/${idPath(id)}`, body),
  /** useProxyPool=false 显式卸载代理：payload 不再携带 proxyGroupId，后端清空分组。 */
  patchAccount: (
    id: string | number,
    body: {
      expectedVersion: number;
      enabled?: boolean;
      useProxyPool?: boolean;
      proxyGroupId?: string | null;
    },
  ): Promise<ApiResult<CheckinAccount>> => patchRequest(`${ROOT}/accounts/${idPath(id)}`, body),
  archiveAccount: (
    id: string | number,
    body: { expectedVersion: number; reason?: string },
  ): Promise<ApiResult<CheckinAccount>> =>
    request.post(`${ROOT}/accounts/${idPath(id)}/archive`, body),

  // ---- 凭据与授权 ----
  cookieImport: (
    accountId: string | number,
    body: CookieImportInput,
  ): Promise<ApiResult<CheckinAuthAttempt>> =>
    request.post(`${ROOT}/accounts/${idPath(accountId)}/cookie-imports`, body),
  /** 发起设备码授权：requestId+expectedVersion(=account.version) 去重，空 body 按重试会重复生成。 */
  startAuthorization: (
    accountId: string | number,
    body: { requestId: string; expectedVersion: number },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<CheckinAuthAttempt>> =>
    request.post(
      `${ROOT}/accounts/${idPath(accountId)}/authorizations`,
      {
        requestId: assertRequestId(body.requestId),
        expectedVersion: body.expectedVersion,
      },
      config,
    ),
  authAttempt: (id: string | number, config?: ApiRequestConfig) =>
    request.get<CheckinAuthAttempt>(`${ROOT}/auth-attempts/${idPath(id)}`, config),
  /** 当前活动授权尝试（requester 限）：重开先恢复；同 requester 当前代未过期 active 返回同一 attempt。 */
  activeAuthorization: (accountId: string | number, config?: ApiRequestConfig) =>
    request.get<CheckinAuthAttempt | null>(
      `${ROOT}/accounts/${idPath(accountId)}/authorizations/active`,
      config,
    ),
  cancelAuthAttempt: (
    id: string | number,
    body?: { requestId?: string },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<CheckinAuthAttempt>> =>
    request.post(
      `${ROOT}/auth-attempts/${idPath(id)}/cancel`,
      {
        requestId: assertRequestId(body?.requestId ?? newRequestId()),
      },
      config,
    ),
  validateSession: (
    accountId: string | number,
    body?: { requestId?: string },
  ): Promise<ApiResult<CheckinAuthAttempt>> =>
    request.post(`${ROOT}/accounts/${idPath(accountId)}/session/validate`, body ?? {}),
  /** 会话刷新：requestId+expectedVersion(=account.version) 乐观锁；后端以账号版本拒绝并发写。 */
  refreshSession: (
    accountId: string | number,
    body: { requestId: string; expectedVersion: number },
  ): Promise<ApiResult<CheckinAuthAttempt>> =>
    request.post(`${ROOT}/accounts/${idPath(accountId)}/session/refresh`, {
      requestId: assertRequestId(body.requestId),
      expectedVersion: body.expectedVersion,
    }),
  revokeSession: (
    accountId: string | number,
    body: { expectedVersion: number; requestId: string; reason: string },
    config?: ApiRequestConfig,
  ): Promise<ApiResult<CheckinAccount>> =>
    request.post(
      `${ROOT}/accounts/${idPath(accountId)}/session/revoke`,
      {
        expectedVersion: body.expectedVersion,
        requestId: assertRequestId(body.requestId),
        reason: body.reason,
      },
      config,
    ),

  // ---- 执行与成果 ----
  accountExecutions: (accountId: string | number, query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<PageResult<Record<string, unknown>>>(
      `${ROOT}/accounts/${idPath(accountId)}/executions`,
      {
        ...config,
        params: checkinQuery(query),
      },
    ),
  /** 经通用任务服务人工执行；requestId 每个意图一个，重试复用。回执携带去重与保留状态（§13.4）。 */
  executeAccount: (
    accountId: string | number,
    body: { requestId: string; expectedVersion: number; reason?: string },
  ): Promise<ApiResult<CheckinExecutionReceipt>> =>
    request.post(`${ROOT}/accounts/${idPath(accountId)}/executions`, {
      requestId: assertRequestId(body.requestId),
      expectedVersion: body.expectedVersion,
      ...(body.reason ? { reason: body.reason } : {}),
    }),
  dailyResults: (query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<CheckinPage<CheckinDailyResult>>(`${ROOT}/daily-results`, {
      ...config,
      params: checkinQuery(query),
    }),
  statistics: (query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<Record<string, unknown>>(`${ROOT}/statistics`, {
      ...config,
      params: checkinQuery(query),
    }),
  artifact: (
    executionId: string | number,
    artifactId: string | number,
    config?: ApiRequestConfig,
  ) =>
    request.get<Record<string, unknown>>(
      `${ROOT}/executions/${idPath(executionId)}/artifacts/${idPath(artifactId)}`,
      config,
    ),

  // ---- Provider ----
  providers: (query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<CheckinPage<CheckinProvider>>(`${ROOT}/providers`, {
      ...config,
      params: checkinQuery(query),
    }),
  /** 详情（GET /providers/{id}）：白名单字段，密钥只回布尔。 */
  providerDetail: (id: string | number, config?: ApiRequestConfig) =>
    request.get<CheckinProviderDetail>(`${ROOT}/providers/${idPath(id)}`, config),
  /** 密钥三态（§13.5）：创建空白=未配置（PKCE 公共客户端）；保存留空=保留旧值（不发送字段）。
   * 完整保存语义：issuer/revokeEndpoint 留空即清空该字段；enabled 仅在完整合法设备码配置下生效。 */
  createProvider: (body: {
    providerCode: string;
    name: string;
    adapterType: string;
    deviceEndpoint: string;
    tokenEndpoint: string;
    clientId: string;
    scopes: string[];
    deviceFlow: boolean;
    enabled?: boolean;
    issuer?: string | null;
    revokeEndpoint?: string | null;
    clientSecret?: string | null;
  }): Promise<ApiResult<CheckinProvider>> =>
    request.post(`${ROOT}/providers`, {
      providerCode: body.providerCode,
      name: body.name,
      adapterType: body.adapterType,
      deviceEndpoint: body.deviceEndpoint,
      tokenEndpoint: body.tokenEndpoint,
      clientId: body.clientId,
      scopes: body.scopes,
      deviceFlow: body.deviceFlow,
      enabled: body.enabled ?? false,
      ...(body.issuer?.trim() ? { issuer: body.issuer.trim() } : {}),
      ...(body.revokeEndpoint?.trim() ? { revokeEndpoint: body.revokeEndpoint.trim() } : {}),
      ...optionalClientSecret(body.clientSecret),
    }),
  saveProvider: (
    id: string | number,
    body: {
      expectedVersion: number;
      name: string;
      adapterType: string;
      deviceEndpoint: string;
      tokenEndpoint: string;
      clientId: string;
      scopes: string[];
      deviceFlow: boolean;
      enabled: boolean;
      issuer?: string | null;
      revokeEndpoint?: string | null;
      clientSecret?: string | null;
    },
  ): Promise<ApiResult<CheckinProvider>> =>
    request.put(`${ROOT}/providers/${idPath(id)}`, {
      expectedVersion: body.expectedVersion,
      name: body.name,
      adapterType: body.adapterType,
      deviceEndpoint: body.deviceEndpoint,
      tokenEndpoint: body.tokenEndpoint,
      clientId: body.clientId,
      scopes: body.scopes,
      deviceFlow: body.deviceFlow,
      enabled: body.enabled,
      ...(body.issuer?.trim() ? { issuer: body.issuer.trim() } : {}),
      ...(body.revokeEndpoint?.trim() ? { revokeEndpoint: body.revokeEndpoint.trim() } : {}),
      ...optionalClientSecret(body.clientSecret),
    }),
  /** 清除客户端密钥是专门操作（§13.5），与保存留空（保留）显式区分；携带 expectedVersion 并发控制。 */
  clearProviderSecret: (
    id: string | number,
    body: { expectedVersion: number },
  ): Promise<ApiResult<CheckinProvider>> =>
    request.post(`${ROOT}/providers/${idPath(id)}/clear-client-secret`, {
      expectedVersion: body.expectedVersion,
    }),

  // ---- 代理分组/节点 ----
  proxySubscription: (id: JobId, config?: ApiRequestConfig) =>
    request.get<ProxySubscriptionSettings>(
      `${ROOT}/proxy-groups/${idPath(id)}/subscription`,
      config,
    ),
  previewProxySubscription: (
    id: JobId,
    body: { expectedVersion: number; url?: string; content?: string; useSaved?: boolean },
    config?: ApiRequestConfig,
  ) =>
    request.post<ProxySubscriptionPreview>(
      `${ROOT}/proxy-groups/${idPath(id)}/subscription/preview`,
      body,
      config,
    ),
  importProxySubscription: (id: JobId, token: string, config?: ApiRequestConfig) =>
    request.post<ProxySubscriptionResult>(
      `${ROOT}/proxy-groups/${idPath(id)}/subscription/import`,
      { token },
      config,
    ),
  clearProxySubscription: (id: JobId, expectedVersion: number, config?: ApiRequestConfig) =>
    request.post<void>(
      `${ROOT}/proxy-groups/${idPath(id)}/subscription/clear`,
      { expectedVersion },
      config,
    ),
  proxyGroups: (query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<CheckinPage<CheckinProxyGroup>>(`${ROOT}/proxy-groups`, {
      ...config,
      params: checkinQuery(query),
    }),
  proxyGroupSettings: (id: string | number, config?: ApiRequestConfig) =>
    request.get<CheckinProxyGroupSettings>(`${ROOT}/proxy-groups/${idPath(id)}/settings`, config),
  createProxyGroup: (body: {
    name: string;
    strategy: string;
    stickyScope: string;
    enabled: boolean;
    healthCheckUrl?: string;
  }): Promise<ApiResult<CheckinProxyGroup>> => request.post(`${ROOT}/proxy-groups`, body),
  saveProxyGroup: (
    id: string | number,
    body: {
      expectedVersion: number;
      name: string;
      strategy: string;
      stickyScope: string;
      enabled: boolean;
      healthCheckUrl?: string;
      clearHealthCheckUrl?: boolean;
    },
    restore = false,
  ): Promise<ApiResult<CheckinProxyGroup>> =>
    restore
      ? request.post(`${ROOT}/proxy-groups/${idPath(id)}/restore`, body)
      : request.put(`${ROOT}/proxy-groups/${idPath(id)}`, body),
  archiveProxyGroup: (
    id: string | number,
    body: { expectedVersion: number; reason?: string },
  ): Promise<ApiResult<void>> => request.post(`${ROOT}/proxy-groups/${idPath(id)}/archive`, body),
  deleteProxyGroup: (
    id: string | number,
    body: { expectedVersion: number },
  ): Promise<ApiResult<void>> => request.post(`${ROOT}/proxy-groups/${idPath(id)}/delete`, body),
  proxyNodes: (query: CheckinQuery, config?: ApiRequestConfig) =>
    request.get<CheckinPage<CheckinProxyNode>>(`${ROOT}/proxy-nodes`, {
      ...config,
      params: checkinQuery(query),
    }),
  proxyCapabilities: (config?: ApiRequestConfig) =>
    request.get<{ vlessAvailable: boolean; hysteria2Available: boolean }>(
      `${ROOT}/proxy-capabilities`,
      config,
    ),
  createProxyNode: (body: {
    groupId: string;
    scheme: string;
    host?: string;
    port?: number;
    weight: number;
    enabled: boolean;
    username?: string | null;
    password?: string | null;
    proxyUri?: string;
  }): Promise<ApiResult<CheckinProxyNode>> => request.post(`${ROOT}/proxy-nodes`, body),
  saveProxyNode: (
    id: string | number,
    body: {
      expectedVersion: number;
      groupId: string;
      scheme: string;
      host?: string;
      port?: number;
      weight?: number;
      enabled: boolean;
      username?: string | null;
      password?: string | null;
      proxyUri?: string;
      clearCredentials?: boolean;
    },
    restore = false,
  ): Promise<ApiResult<CheckinProxyNode>> =>
    restore
      ? request.post(`${ROOT}/proxy-nodes/${idPath(id)}/restore`, body)
      : request.put(`${ROOT}/proxy-nodes/${idPath(id)}`, body),
  archiveProxyNode: (
    id: string | number,
    body: { expectedVersion: number; reason?: string },
  ): Promise<ApiResult<void>> => request.post(`${ROOT}/proxy-nodes/${idPath(id)}/archive`, body),
  deleteProxyNode: (
    id: string | number,
    body: { expectedVersion: number },
  ): Promise<ApiResult<void>> => request.post(`${ROOT}/proxy-nodes/${idPath(id)}/delete`, body),
  /** 异步健康检查：受理即返回，结果看 healthState/lastCheckedAt。 */
  probeProxyNode: (
    id: string | number,
    body?: { requestId?: string },
  ): Promise<ApiResult<unknown>> =>
    request.post(`${ROOT}/proxy-nodes/${idPath(id)}/probe`, {
      requestId: body?.requestId ?? newRequestId(),
    }),
  probeProxyGroup: (
    id: string | number,
    options?: { signal?: AbortSignal },
  ): Promise<ApiResult<ProxyGroupProbeResult>> =>
    request.post(`${ROOT}/proxy-groups/${idPath(id)}/probe`, {}, options),
  deleteUnhealthyProxyNodes: (
    id: string | number,
    options?: { signal?: AbortSignal },
  ): Promise<ApiResult<ProxyUnhealthyDeleteResult>> =>
    request.post(`${ROOT}/proxy-groups/${idPath(id)}/delete-unhealthy`, {}, options),
};

// ---- 站点默认任务模板：触发器 payload 白名单与 apply 冻结版本集合（job_trigger_type 契约）----

/** job_trigger_type 字典全量类型；字典不可用时前端回退展示（AGENTS §3）。 */
export const JOB_TEMPLATE_TRIGGER_TYPES = [
  'CRON',
  'FIXED_RATE',
  'FIXED_DELAY',
  'DAILY_WINDOW',
  'ONCE',
  'DEPENDENCY',
] as const;

/** 后端模板触发器仅接受 ACTIVE/PAUSED（新触发器默认 PAUSED，与后端一致）；文案走 job_trigger_status 字典。 */
export const JOB_TEMPLATE_TRIGGER_STATUSES = ['ACTIVE', 'PAUSED'] as const;

/** 后端并发策略白名单（Service CONCURRENCY_POLICIES）；文案走 job_concurrency_policy 字典。 */
export const JOB_TEMPLATE_CONCURRENCY_POLICIES = [
  'SERIAL',
  'SKIP_IF_RUNNING',
  'PARALLEL',
  'REPLACE',
] as const;

/** 触发器编辑行：表单字段一律字符串；raw 保留未编辑字段做完整 roundtrip。 */
export interface JobTemplateTriggerRow {
  name: string;
  type: string;
  status: string;
  timezone: string;
  expression: string;
  intervalSeconds: string;
  anchorAt: string;
  windowStart: string;
  windowEnd: string;
  fireAt: string;
  upstreamDefinitionId: string;
  onOutcome: string;
  startAt: string;
  endAt: string;
  raw: JobTemplateTrigger;
}

/** 读回触发器：类型与全部字段原样保留，绝不变造（FIXED_RATE 不会被读成 CRON）。 */
export function jobTemplateTriggerRowFromView(trigger: JobTemplateTrigger): JobTemplateTriggerRow {
  return {
    name: trigger.name,
    type: trigger.type,
    status: trigger.status ?? '',
    timezone: trigger.timezone ?? '',
    expression: trigger.expression ?? '',
    intervalSeconds: trigger.intervalSeconds == null ? '' : String(trigger.intervalSeconds),
    anchorAt: trigger.anchorAt ?? '',
    windowStart: trigger.windowStart ?? '',
    windowEnd: trigger.windowEnd ?? '',
    fireAt: trigger.fireAt ?? '',
    upstreamDefinitionId: trigger.upstreamDefinitionId ?? '',
    onOutcome: trigger.onOutcome ?? '',
    startAt: trigger.startAt ?? '',
    endAt: trigger.endAt ?? '',
    raw: trigger,
  };
}

/** 严格整数解析：Number() 全量解析（parseInt 会吞 "3.5"/"3oops" 前缀），非法值返回 undefined 交由校验提示。 */
const optionalPositiveInt = (value: string): number | undefined => {
  const trimmed = value.trim();
  if (!trimmed) return undefined;
  const parsed = Number(trimmed);
  return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : undefined;
};

/** 模板级严格整数：空 = 不设置（null）；小数/混入字符/越界直接报错，不静默截断。 */
export function strictOptionalInt(
  value: string,
  min: number,
  max: number,
  label: string,
): number | null {
  const trimmed = value.trim();
  if (!trimmed) return null;
  const parsed = Number(trimmed);
  if (!Number.isSafeInteger(parsed) || parsed < min || parsed > max)
    throw new Error(`${label}需为 ${min}~${max} 的整数`);
  return parsed;
}

/** 完整保存入参：按 type 白名单 payload（无关字段不携带），未编辑的通用字段原样透传。 */
export function jobTemplateTriggerInput(row: JobTemplateTriggerRow): JobTemplateTrigger {
  if (!(JOB_TEMPLATE_TRIGGER_TYPES as readonly string[]).includes(row.type)) {
    // 字典外类型不猜不丢：原样透传并仅应用名称，禁止静默改成已知类型。
    return { ...row.raw, name: row.name.trim(), type: row.type };
  }
  const raw = row.raw;
  const input: JobTemplateTrigger = {
    name: row.name.trim(),
    type: row.type,
    status: row.status.trim() || raw.status || 'PAUSED',
    ...(row.timezone.trim() ? { timezone: row.timezone.trim() } : {}),
    ...(raw.calendarId != null ? { calendarId: raw.calendarId } : {}),
    ...(raw.misfirePolicy != null ? { misfirePolicy: raw.misfirePolicy } : {}),
    ...(raw.misfireGraceSeconds != null ? { misfireGraceSeconds: raw.misfireGraceSeconds } : {}),
    ...(raw.catchUpLimit != null ? { catchUpLimit: raw.catchUpLimit } : {}),
    ...(raw.catchUpAgeSeconds != null ? { catchUpAgeSeconds: raw.catchUpAgeSeconds } : {}),
    ...(raw.jitterSeconds != null ? { jitterSeconds: raw.jitterSeconds } : {}),
    ...(row.startAt.trim() ? { startAt: row.startAt.trim() } : {}),
    ...(row.endAt.trim() ? { endAt: row.endAt.trim() } : {}),
  };
  if (row.type === 'CRON') input.expression = row.expression.trim();
  if (row.type === 'FIXED_RATE' || row.type === 'FIXED_DELAY') {
    const interval = optionalPositiveInt(row.intervalSeconds);
    if (interval !== undefined) input.intervalSeconds = interval;
    // anchorAt 留空 = 保持既有锚点（FIXED_RATE 改 interval 不重置锚点）。
    if (row.anchorAt.trim()) input.anchorAt = row.anchorAt.trim();
  }
  if (row.type === 'DAILY_WINDOW') {
    if (row.windowStart.trim()) input.windowStart = row.windowStart.trim();
    if (row.windowEnd.trim()) input.windowEnd = row.windowEnd.trim();
  }
  if (row.type === 'ONCE' && row.fireAt.trim()) input.fireAt = row.fireAt.trim();
  if (row.type === 'DEPENDENCY') {
    if (row.upstreamDefinitionId.trim())
      input.upstreamDefinitionId = row.upstreamDefinitionId.trim();
    if (row.onOutcome.trim()) input.onOutcome = row.onOutcome.trim();
  }
  return input;
}

/** 保存前校验：与后端 require 对齐的 type 级必填项；返回空串表示通过。 */
export function validateJobTemplateTriggerRow(row: JobTemplateTriggerRow): string {
  if (!row.name.trim()) return '触发器名称必填';
  if (row.type === 'CRON' && !row.expression.trim()) return `触发器 ${row.name} 缺少 CRON 表达式`;
  if (
    (row.type === 'FIXED_RATE' || row.type === 'FIXED_DELAY') &&
    optionalPositiveInt(row.intervalSeconds) === undefined
  )
    return `触发器 ${row.name} 缺少有效间隔秒数（正整数）`;
  if (row.type === 'DAILY_WINDOW') {
    if (!row.windowStart.trim() || !row.windowEnd.trim())
      return `触发器 ${row.name} 缺少每日窗口起止时间`;
    if (row.windowStart.trim() >= row.windowEnd.trim())
      return `触发器 ${row.name} 窗口开始必须早于结束（跨午夜请拆成两条）`;
  }
  if (row.type === 'ONCE' && !row.fireAt.trim()) return `触发器 ${row.name} 缺少计划时刻 fireAt`;
  if (row.type === 'DEPENDENCY') {
    if (!row.upstreamDefinitionId.trim()) return `触发器 ${row.name} 缺少上游任务 ID`;
    const outcome = row.onOutcome.trim();
    if (outcome && outcome !== 'SUCCESS' && outcome !== 'SUCCEEDED')
      return `触发器 ${row.name} 依赖结果仅支持 SUCCESS`;
  }
  return '';
}

/** 自定义策略覆盖只接受 JSON 对象；null=不设置（应用时保留账号当前覆盖），{}=应用时清空账号覆盖。 */
export function parseJobTemplatePolicyText(
  text: string,
): NonNullable<SaveJobTemplateInput['policy']> {
  const trimmed = text.trim();
  if (!trimmed) throw new Error('自定义策略需填写 JSON 对象，或改回「不设置」');
  let parsed: unknown;
  try {
    parsed = JSON.parse(trimmed);
  } catch {
    throw new Error('策略覆盖不是合法 JSON');
  }
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed))
    throw new Error('策略覆盖必须是 JSON 对象（如 {} 或 {"retry":{"maxAttempts":3}}）');
  return parsed as NonNullable<SaveJobTemplateInput['policy']>;
}

/** apply CAS 需要目标当前全部触发器（含 ARCHIVED）的 id/version；行键为 id/version。 */
function frozenTriggerVersions(
  before: Record<string, unknown>,
  accountId: string,
): TriggerVersion[] {
  const rows = before?.triggers;
  if (!Array.isArray(rows))
    throw new Error(`账号 ${accountId} 预览快照缺少 triggers 行集，请重新预览`);
  const versions: TriggerVersion[] = [];
  const seen = new Set<string>();
  for (const row of rows) {
    if (row === null || typeof row !== 'object')
      throw new Error(`账号 ${accountId} 预览快照触发器行无法识别，请重新预览`);
    const record = row as Record<string, unknown>;
    if (typeof record.id !== 'string' || !record.id)
      throw new Error(`账号 ${accountId} 预览快照触发器行缺少 id，请重新预览`);
    if (
      typeof record.version !== 'number' ||
      !Number.isSafeInteger(record.version) ||
      record.version <= 0
    )
      throw new Error(`账号 ${accountId} 触发器 ${record.id} 版本号无效，请重新预览`);
    if (seen.has(record.id))
      throw new Error(`账号 ${accountId} 触发器 ${record.id} 在预览快照中重复，请重新预览`);
    seen.add(record.id);
    versions.push({ triggerId: record.id, expectedVersion: record.version });
  }
  return versions;
}

/** 从预览快照构造 apply 目标：冻结集合取 before.triggers 全量，含归档行。 */
export function applyJobTemplateTargets(preview: ApplyPreview): ApplyJobTemplateTarget[] {
  return preview.targets.map((target) => ({
    accountId: target.accountId,
    definitionId: target.definitionId,
    expectedVersion: target.expectedVersion,
    triggers: frozenTriggerVersions(target.before, target.accountId),
  }));
}
