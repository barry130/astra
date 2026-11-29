/** 从 astral-front 运行：
 * node -e "require('./tests/helpers/load-typescript.cjs').createSourceLoader()('api/job-checkin.test.ts')"
 * 仅替换 axios 外部 adapter，执行真实共享客户端与本切片 API。
 */
import assert from 'node:assert/strict';
import { afterEach, beforeEach, test } from 'node:test';
import type { InternalAxiosRequestConfig } from 'axios';
import client from './client';
import {
  applyJobTemplateTargets,
  checkinApi,
  checkinQuery,
  jobTemplateTriggerInput,
  jobTemplateTriggerRowFromView,
  parseJobTemplatePolicyText,
  requireCheckinPage,
  strictOptionalInt,
  validateJobTemplateTriggerRow,
  JOB_TEMPLATE_CONCURRENCY_POLICIES,
  type ApplyPreview,
  type JobTemplateTrigger,
  type JobTemplateTriggerRow,
} from './checkin';
import { assertRequestId, compactPolicy, jobApi, jobQuery, requireJobPage } from './job';
import {
  AUTH_POLL_MIN_INTERVAL_SECONDS,
  authRecoveryDecision,
  cancelOutcome,
  confirmedPollInterval,
  pollDelaySeconds,
} from '../components/checkin/authFlowLogic';

const adapter = client.defaults.adapter;
let calls: InternalAxiosRequestConfig[] = [];
let payload: unknown;
let businessCode = 200;

beforeEach(() => {
  calls = [];
  payload = { records: [], total: 0, current: 1, size: 20, pages: 0 };
  businessCode = 200;
  client.defaults.adapter = async (config) => {
    calls.push(config);
    return {
      config,
      status: 200,
      statusText: 'OK',
      headers: {},
      data: {
        code: businessCode,
        msg: businessCode === 200 ? '成功' : '接口尚未就绪',
        data: payload,
        timestamp: 1,
      },
    };
  };
});

afterEach(() => {
  client.defaults.adapter = adapter;
});

test('task queries clamp pagination and omit blank or undeclared fields', () => {
  assert.deepEqual(
    jobQuery({
      pageNum: 0,
      pageSize: 999,
      ownerNamespace: ' checkin ',
      handlerType: ' ',
      status: '',
      ...{ cookie: 'never-forward' },
    }),
    {
      pageNum: 1,
      pageSize: 100,
      ownerNamespace: 'checkin',
    },
  );
});

test('checkin queries retain zero identifiers and only declared filters', () => {
  assert.deepEqual(
    checkinQuery({
      pageNum: 2,
      pageSize: 10,
      siteId: 0,
      accountId: '21',
      fromDate: '',
      toDate: '',
      ...{ businessDate: 'not-a-server-filter' },
      ...{ token: 'never-forward' },
    }),
    {
      pageNum: 2,
      pageSize: 10,
      siteId: 0,
      accountId: '21',
    },
  );
});

test('a missing list is distinct from a successful empty page', () => {
  assert.throws(() => requireJobPage(null), /列表响应缺失/);
  const empty = { records: [], total: 0, current: 1, size: 20, pages: 0 };
  assert.equal(requireJobPage(empty), empty);
});

test('task list uses shared axios client, declared path, query and cancellation', async () => {
  const controller = new AbortController();
  await jobApi.definitions(
    { pageNum: 1, pageSize: 20, status: 'ACTIVE' },
    { signal: controller.signal },
  );
  assert.equal(calls[0].url, '/api/v1/admin/job/definitions');
  assert.deepEqual(calls[0].params, { pageNum: 1, pageSize: 20, status: 'ACTIVE' });
  assert.equal(calls[0].signal, controller.signal);
  assert.equal(calls[0].headers.get('X-App-Ut'), 'web');
});

test('business failure with HTTP 200 rejects instead of producing an empty list', async () => {
  businessCode = 300;
  await assert.rejects(jobApi.executions({ pageNum: 1, pageSize: 20 }), /接口尚未就绪/);
});

test('resource identifiers cannot change the declared endpoint path', async () => {
  await jobApi.definition('x/y');
  await checkinApi.account('x/y');
  assert.equal(calls[0].url, '/api/v1/admin/job/definitions/x%2Fy');
  assert.equal(calls[1].url, '/api/v1/admin/plugin/checkin/accounts/x%2Fy');
});

test('logs use committed per-execution sequence cursor and abortable silent reads', async () => {
  const controller = new AbortController();
  payload = { records: [], nextSequence: 42, hasMore: false, logState: 'OPEN' };
  await jobApi.logs('10001', 41, { signal: controller.signal, silent: true });
  assert.equal(calls[0].url, '/api/v1/admin/job/executions/10001/logs');
  assert.deepEqual(calls[0].params, { afterSequence: 41 });
  assert.equal(calls[0].signal, controller.signal);
});

test('site account lists and business-day results keep their resource filters', async () => {
  await checkinApi.accounts({ pageNum: 1, pageSize: 20, siteId: '17' });
  await checkinApi.dailyResults({
    pageNum: 2,
    pageSize: 10,
    siteId: '17',
    fromDate: '2026-11-17',
    toDate: '2026-11-19',
  });
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/accounts');
  assert.equal(calls[0].params.siteId, '17');
  assert.equal(calls[1].url, '/api/v1/admin/plugin/checkin/daily-results');
  assert.deepEqual(calls[1].params, {
    pageNum: 2,
    pageSize: 10,
    siteId: '17',
    fromDate: '2026-11-17',
    toDate: '2026-11-19',
  });
  assert.equal('businessDate' in calls[1].params, false);
});

test('workflow versions preserve backend PageView records and pagination metadata', async () => {
  const controller = new AbortController();
  payload = {
    records: [{ id: '28', siteId: '17', versionNo: 3, state: 'DRAFT' }],
    total: 24,
    pageNum: 2,
    pageSize: 10,
  };
  const response = await checkinApi.workflows(
    '17',
    { pageNum: 2, pageSize: 10 },
    { signal: controller.signal },
  );
  const page = requireCheckinPage(response.data);
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/sites/17/workflow-versions');
  assert.deepEqual(calls[0].params, { pageNum: 2, pageSize: 10 });
  assert.equal(calls[0].signal, controller.signal);
  assert.equal(page.records[0].id, '28');
  assert.equal(page.total, 24);
  assert.equal(page.pageNum, 2);
  assert.equal(page.pageSize, 10);
});

test('checkin PageView accepts empty records and rejects missing response metadata', () => {
  const page = { records: [], total: 0, pageNum: 1, pageSize: 20 };
  assert.equal(requireCheckinPage(page), page);
  assert.throws(() => requireCheckinPage(null), /签到分页响应缺失/);
  assert.throws(() => requireCheckinPage({ ...page, pageNum: Number.NaN }), /签到分页响应缺失/);
});

test('daily results preserve open-ended date filters without sending blank dates', async () => {
  await checkinApi.dailyResults({
    pageNum: 1,
    pageSize: 20,
    fromDate: '',
    toDate: '2026-11-19',
  });
  assert.deepEqual(calls[0].params, {
    pageNum: 1,
    pageSize: 20,
    toDate: '2026-11-19',
  });
});

test('a retry of one dispatch intent preserves requestId and version without leaking other fields', async () => {
  const command = {
    expectedVersion: 3,
    requestId: 'same-user-intent',
    reason: '人工检查',
    extraSecrets: 'never-forward',
  };
  await jobApi.dispatch('31', command);
  await jobApi.dispatch('31', command);
  const first: unknown = JSON.parse(String(calls[0].data));
  const second: unknown = JSON.parse(String(calls[1].data));
  assert.deepEqual(first, {
    expectedVersion: 3,
    requestId: 'same-user-intent',
    reason: '人工检查',
  });
  assert.deepEqual(first, second);
  assert.equal(calls[0].url, '/api/v1/admin/job/definitions/31/executions');
});

test('requestId contract rejects blank and over-length values before any request', () => {
  assert.throws(() => assertRequestId(''), /1～128 字符/);
  assert.throws(() => assertRequestId('   '), /1～128 字符/);
  assert.throws(() => assertRequestId('x'.repeat(129)), /1～128 字符/);
  assert.equal(assertRequestId('ok-intent'), 'ok-intent');
});

test('policy compaction keeps explicit null inheritance and drops absent groups', () => {
  assert.equal(compactPolicy(undefined), undefined);
  assert.equal(compactPolicy({}), undefined);
  assert.deepEqual(compactPolicy({ retry: { maxAttempts: 3 }, timeout: null }), {
    retry: { maxAttempts: 3 },
    timeout: null,
  });
});

test('dispatch carries parameters and compacted policy only when provided', async () => {
  await jobApi.dispatch('31', {
    expectedVersion: 3,
    requestId: 'intent-with-policy',
    reason: '带参数执行',
    parameters: { subject: 'u1' },
    policy: { retry: { maxAttempts: 2 }, circuit: null },
  });
  const body: unknown = JSON.parse(String(calls[0].data));
  assert.deepEqual(body, {
    expectedVersion: 3,
    requestId: 'intent-with-policy',
    reason: '带参数执行',
    parameters: { subject: 'u1' },
    policy: { retry: { maxAttempts: 2 }, circuit: null },
  });
});

test('execution commands post declared paths with requestId and expectedVersion', async () => {
  await jobApi.cancelExecution('77', { requestId: 'cancel-1', expectedVersion: 5 });
  await jobApi.retryExecution('77', {
    requestId: 'retry-1',
    expectedVersion: 5,
    snapshotMode: 'SOURCE',
    reason: '故障已修复，继续原业务日',
  });
  await jobApi.resolveExecution('77', {
    requestId: 'resolve-1',
    expectedVersion: 5,
    resolution: 'CONFIRMED_NOT_DONE',
    stopProof: 'EXECUTE:91:3',
    evidenceRefs: ['artifact:92'],
    reason: '已核实当日记录未产生外部动作',
  });
  assert.equal(calls[0].url, '/api/v1/admin/job/executions/77/cancel');
  assert.equal(calls[1].url, '/api/v1/admin/job/executions/77/retry');
  assert.deepEqual(JSON.parse(String(calls[1].data)), {
    requestId: 'retry-1',
    expectedVersion: 5,
    snapshotMode: 'SOURCE',
    reason: '故障已修复，继续原业务日',
  });
  assert.equal(calls[2].url, '/api/v1/admin/job/executions/77/resolve');
  const resolve: unknown = JSON.parse(String(calls[2].data));
  assert.deepEqual(resolve, {
    requestId: 'resolve-1',
    expectedVersion: 5,
    resolution: 'CONFIRMED_NOT_DONE',
    stopProof: 'EXECUTE:91:3',
    evidenceRefs: ['artifact:92'],
    reason: '已核实当日记录未产生外部动作',
  });
});

test('manual retry defaults to source snapshot and preserves abort signal', async () => {
  const controller = new AbortController();
  await jobApi.retryExecution(
    '77',
    { requestId: 'same-retry', expectedVersion: 5 },
    { signal: controller.signal },
  );
  assert.deepEqual(JSON.parse(String(calls[0].data)), {
    requestId: 'same-retry',
    expectedVersion: 5,
    snapshotMode: 'SOURCE',
  });
  assert.equal(calls[0].signal, controller.signal);
});

test('trigger create, preview and lifecycle keep declared endpoints', async () => {
  await jobApi.createTrigger('31', {
    expectedDefinitionVersion: 3,
    name: '每天上午签到',
    type: 'CRON',
    expression: '0 30 8 * * *',
    timezone: 'Asia/Shanghai',
    misfirePolicy: 'FIRE_ONCE',
    misfireGraceSeconds: 60,
    catchUpLimit: 1,
    catchUpAgeSeconds: 86400,
    jitterSeconds: 0,
    calendarId: null,
    status: 'ACTIVE',
  });
  await jobApi.previewTrigger({
    name: 'preview',
    type: 'CRON',
    expression: '0 30 8 * * *',
    timezone: 'Asia/Shanghai',
    count: 3,
  });
  await jobApi.archiveTrigger('41', { expectedVersion: 2, reason: '不再需要' });
  await jobApi.triggerAction('41', 'pause', { expectedVersion: 2, requestId: 'pause-1' });
  assert.equal(calls[0].url, '/api/v1/admin/job/definitions/31/triggers');
  assert.equal(calls[1].url, '/api/v1/admin/job/triggers/preview');
  assert.equal(calls[2].url, '/api/v1/admin/job/triggers/41');
  assert.equal(calls[2].method, 'delete');
  assert.deepEqual(JSON.parse(String(calls[2].data)), { expectedVersion: 2, reason: '不再需要' });
  assert.equal(calls[3].url, '/api/v1/admin/job/triggers/41/pause');
});

test('definition lifecycle actions and settings use declared routes', async () => {
  await jobApi.definitionAction('31', 'pause', { expectedVersion: 4, reason: '维护' });
  await jobApi.settings();
  await jobApi.saveSettings({
    expectedVersion: 9,
    retry: { maxAttempts: 3, strategy: 'EXPONENTIAL' },
    timeout: { attemptSeconds: 300, executionTtlSeconds: 86400 },
    circuit: { enabled: true, failureThreshold: 5 },
    retention: { executionDays: 90, dedupDays: 7 },
    notification: { windowSeconds: 300 },
    engine: { dispatcherEnabled: false, leaseSeconds: 60 },
  });
  assert.equal(calls[0].url, '/api/v1/admin/job/definitions/31/pause');
  assert.equal(calls[1].url, '/api/v1/admin/job/settings');
  assert.equal(calls[1].method, 'get');
  assert.equal(calls[2].url, '/api/v1/admin/job/settings');
  assert.equal(calls[2].method, 'put');
});

test('calendar date exceptions preview and import use versioned routes', async () => {
  await jobApi.previewCalendarDates('9', { dates: ['2026-12-31'], action: 'DENY' });
  await jobApi.importCalendarDates('9', {
    expectedVersion: 2,
    dates: ['2026-12-31'],
    action: 'DENY',
    contentHash: 'a'.repeat(64),
  });
  assert.equal(calls[0].url, '/api/v1/admin/job/calendars/9/dates/preview');
  assert.equal(calls[1].url, '/api/v1/admin/job/calendars/9/dates/import');
  const body: unknown = JSON.parse(String(calls[1].data));
  assert.deepEqual(body, {
    expectedVersion: 2,
    dates: ['2026-12-31'],
    action: 'DENY',
    contentHash: 'a'.repeat(64),
  });
});

test('site writes keep siteCode immutable on save and version on patch', async () => {
  await checkinApi.createSite({
    siteCode: 'site-a',
    name: '站点 A',
    baseUrl: 'https://a.example.com',
    templateType: 'LOGIN_REWARD',
    executorType: 'HTTP',
    businessTimezone: 'Asia/Shanghai',
    dayResetAt: '04:00:00',
  });
  await checkinApi.saveSite('17', {
    expectedVersion: 3,
    name: '站点 A',
    baseUrl: 'https://a.example.com',
    templateType: 'LOGIN_REWARD',
    executorType: 'HTTP',
    businessTimezone: 'Asia/Shanghai',
    dayResetAt: '04:00:00',
  });
  const saved: Record<string, unknown> = JSON.parse(String(calls[1].data)) as Record<
    string,
    unknown
  >;
  assert.equal('siteCode' in saved, false);
  assert.equal('enabled' in saved, false);
  assert.equal(calls[1].method, 'put');
  await checkinApi.patchSite('17', { expectedVersion: 3, enabled: false });
  await checkinApi.archiveSite('17', { expectedVersion: 4, reason: '下线' });
  assert.equal(calls[2].url, '/api/v1/admin/plugin/checkin/sites/17');
  assert.equal(calls[2].method, 'patch');
  assert.equal(calls[3].url, '/api/v1/admin/plugin/checkin/sites/17/archive');
});

test('account create posts expectedSiteVersion of the selected site', async () => {
  await checkinApi.createAccount({
    siteId: '5',
    expectedSiteVersion: 7,
    label: '主号',
    expectedSubject: 'user-1',
    authType: 'COOKIE_IMPORT',
    siteAdapterType: 'demo',
  });
  assert.equal(calls[0].method, 'post');
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/accounts');
  const body: Record<string, unknown> = JSON.parse(String(calls[0].data)) as Record<
    string,
    unknown
  >;
  assert.equal(body.siteId, '5');
  assert.equal(body.expectedSiteVersion, 7);
});

test('cookie import posts header or cookie list to the account endpoint', async () => {
  await checkinApi.cookieImport('21', {
    targetOrigin: 'https://a.example.com',
    header: 'k=v; session=1',
  });
  await checkinApi.cookieImport('21', {
    targetOrigin: 'https://a.example.com',
    cookies: [{ name: 'session', value: '1' }],
  });
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/accounts/21/cookie-imports');
  assert.deepEqual(JSON.parse(String(calls[0].data)), {
    targetOrigin: 'https://a.example.com',
    header: 'k=v; session=1',
  });
  assert.deepEqual(JSON.parse(String(calls[1].data)), {
    targetOrigin: 'https://a.example.com',
    cookies: [{ name: 'session', value: '1' }],
  });
});

test('auth attempt cancel and session operations carry dedup requestIds', async () => {
  await checkinApi.startAuthorization('21', { requestId: 'auth-start-1', expectedVersion: 3 });
  await checkinApi.cancelAuthAttempt('88', { requestId: 'cancel-auth-1' });
  await checkinApi.validateSession('21');
  await checkinApi.revokeSession('21', {
    requestId: 'revoke-1',
    expectedVersion: 6,
    reason: 'Change proxy route',
  });
  await checkinApi.refreshSession('21', { requestId: 'refresh-1', expectedVersion: 6 });
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/accounts/21/authorizations');
  assert.deepEqual(JSON.parse(String(calls[0].data)), {
    requestId: 'auth-start-1',
    expectedVersion: 3,
  });
  assert.equal(calls[1].url, '/api/v1/admin/plugin/checkin/auth-attempts/88/cancel');
  assert.equal(calls[2].url, '/api/v1/admin/plugin/checkin/accounts/21/session/validate');
  assert.equal(calls[3].url, '/api/v1/admin/plugin/checkin/accounts/21/session/revoke');
  assert.deepEqual(JSON.parse(String(calls[3].data)), {
    requestId: 'revoke-1',
    expectedVersion: 6,
    reason: 'Change proxy route',
  });
  assert.equal(calls[4].url, '/api/v1/admin/plugin/checkin/accounts/21/session/refresh');
  assert.deepEqual(JSON.parse(String(calls[4].data)), {
    requestId: 'refresh-1',
    expectedVersion: 6,
  });
  assert.equal(
    (JSON.parse(String(calls[1].data)) as { requestId: string }).requestId,
    'cancel-auth-1',
  );
});

test('active authorization recovery reads the declared route and null view', async () => {
  const signal = new AbortController().signal;
  payload = null;
  const active = await checkinApi.activeAuthorization('21', { signal });
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/accounts/21/authorizations/active');
  assert.equal(calls[0].method, 'get');
  assert.equal(calls[0].signal, signal);
  assert.equal(active.data, null);
});

test('calendar import preserves preview order, duplicates and the preview hash', async () => {
  const body = { dates: ['2027-02-17', '2027-01-01', '2027-01-01'], action: 'DENY' as const };
  const signal = new AbortController().signal;
  const contentHash = 'b'.repeat(64);
  payload = { version: 8, contentHash, duplicates: ['2027-01-01'], changes: [] };
  const preview = await jobApi.previewCalendarDates('54', body, { signal });
  assert.deepEqual(JSON.parse(String(calls[0].data)), body);
  assert.equal(calls[0].signal, signal);
  assert.deepEqual(preview.data, payload);
  const confirmed = {
    expectedVersion: 8,
    dates: body.dates.slice(0, 2),
    action: body.action,
    contentHash,
  };
  await jobApi.importCalendarDates('54', confirmed, { signal });
  assert.equal(calls[1].url, '/api/v1/admin/job/calendars/54/dates/import');
  assert.deepEqual(JSON.parse(String(calls[1].data)), confirmed);
  assert.equal(calls[1].signal, signal);
});

test('proxy probe posts a dedup request and archive uses the declared route', async () => {
  await checkinApi.probeProxyNode('35', { requestId: 'probe-1' });
  await checkinApi.archiveProxyNode('35', { expectedVersion: 2, reason: '下线' });
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/proxy-nodes/35/probe');
  assert.equal(calls[1].url, '/api/v1/admin/plugin/checkin/proxy-nodes/35/archive');
});

test('manual account execution posts the dedup intent and returns the typed receipt', async () => {
  payload = {
    executionId: '9001',
    state: 'READY',
    duplicateRequest: false,
    dedupProtected: true,
    detailsRetained: true,
    dedupExpiresAt: '2026-11-21T09:30:00Z',
  };
  const response = await checkinApi.executeAccount('21', {
    requestId: 'exec-intent-1',
    expectedVersion: 3,
    reason: '人工补签',
  });
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/accounts/21/executions');
  assert.deepEqual(JSON.parse(String(calls[0].data)), {
    requestId: 'exec-intent-1',
    expectedVersion: 3,
    reason: '人工补签',
  });
  assert.deepEqual(response.data, payload);
});

test('manual account execution omits reason when not provided', async () => {
  payload = {
    executionId: '9002',
    state: 'RUNNING',
    duplicateRequest: true,
    dedupProtected: true,
    detailsRetained: false,
    dedupExpiresAt: null,
  };
  const response = await checkinApi.executeAccount('21', {
    requestId: 'exec-intent-2',
    expectedVersion: 4,
  });
  assert.deepEqual(JSON.parse(String(calls[0].data)), {
    requestId: 'exec-intent-2',
    expectedVersion: 4,
  });
  assert.equal(response.data?.duplicateRequest, true);
  assert.equal(response.data?.dedupExpiresAt, null);
});

test('provider writes keep the client secret three-state explicit', async () => {
  const base = {
    name: '提供方 A',
    adapterType: 'RFC8628',
    deviceEndpoint: 'https://oauth.example.com/device',
    tokenEndpoint: 'https://oauth.example.com/token',
    clientId: 'client-1',
    scopes: ['read:checkin', 'offline_access'],
    deviceFlow: true,
  };
  await checkinApi.createProvider({ ...base, providerCode: 'prov-a', enabled: true });
  await checkinApi.createProvider({ ...base, providerCode: 'prov-b', clientSecret: '  s3cret  ' });
  await checkinApi.saveProvider('12', {
    ...base,
    name: '提供方 B',
    issuer: ' https://issuer.example.com ',
    enabled: false,
    expectedVersion: 4,
  });
  const first: Record<string, unknown> = JSON.parse(String(calls[0].data)) as Record<
    string,
    unknown
  >;
  assert.equal('clientSecret' in first, false);
  assert.equal('issuer' in first, false);
  assert.equal(first.deviceFlow, true);
  assert.deepEqual(first.scopes, ['read:checkin', 'offline_access']);
  const second = JSON.parse(String(calls[1].data)) as { clientSecret?: string };
  assert.equal(second.clientSecret, 's3cret');
  const third: Record<string, unknown> = JSON.parse(String(calls[2].data)) as Record<
    string,
    unknown
  >;
  assert.equal('clientSecret' in third, false);
  assert.equal((third as { issuer?: string }).issuer, 'https://issuer.example.com');
  assert.equal(calls[2].method, 'put');
  assert.equal(calls[2].url, '/api/v1/admin/plugin/checkin/providers/12');
  await checkinApi.clearProviderSecret('12', { expectedVersion: 5 });
  assert.equal(calls[3].url, '/api/v1/admin/plugin/checkin/providers/12/clear-client-secret');
  assert.deepEqual(JSON.parse(String(calls[3].data)), { expectedVersion: 5 });
});

test('provider detail reads the whitelist view with declared route and signal', async () => {
  const signal = new AbortController().signal;
  payload = {
    id: '12',
    version: 4,
    providerCode: 'prov-b',
    name: '提供方 B',
    adapterType: 'RFC8628',
    enabled: true,
    hasClientSecret: true,
    issuer: 'https://issuer.example.com',
    deviceEndpoint: 'https://oauth.example.com/device',
    tokenEndpoint: 'https://oauth.example.com/token',
    revokeEndpoint: null,
    clientId: 'client-1',
    scopes: ['read:checkin'],
    deviceFlow: true,
  };
  const detail = await checkinApi.providerDetail('12', { signal });
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/providers/12');
  assert.equal(calls[0].signal, signal);
  assert.deepEqual(detail.data, payload);
});

test('manual execution keeps the dedup intent body whitelisted', async () => {
  const body = { requestId: 'exec-intent-3', expectedVersion: 7 };
  await checkinApi.executeAccount('21', {
    ...body,
    reason: '',
    extra: 'strip-me',
  } as unknown as typeof body);
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/accounts/21/executions');
  assert.deepEqual(JSON.parse(String(calls[0].data)), body);
});

test('monitor reset and replay freeze intent, strip extras and forward signal', async () => {
  const signal = new AbortController().signal;
  const resetBody = { expectedVersion: 6, requestId: 'reset-1', reason: '上游已修复' };
  await jobApi.resetCircuit(
    '77',
    { ...resetBody, extra: 'strip-me' } as unknown as typeof resetBody,
    { signal },
  );
  assert.equal(calls[0].url, '/api/v1/admin/job/circuits/77/reset');
  assert.equal(calls[0].signal, signal);
  assert.deepEqual(JSON.parse(String(calls[0].data)), resetBody);

  const replayBody = { requestId: 'replay-1', expectedVersion: 9, reason: '已核对上次投递结果' };
  await jobApi.replayEventDelivery(
    '88',
    { ...replayBody, extra: 'strip-me' } as unknown as typeof replayBody,
    { signal },
  );
  assert.equal(calls[1].url, '/api/v1/admin/job/event-deliveries/88/replay');
  assert.equal(calls[1].signal, signal);
  assert.deepEqual(JSON.parse(String(calls[1].data)), replayBody);
});

test('monitor command bodies require a positive integer version', async () => {
  assert.throws(
    () => jobApi.resetCircuit('77', { expectedVersion: 0, requestId: 'reset-1', reason: 'x' }),
    /记录版本必须为正整数/,
  );
  assert.throws(
    () =>
      jobApi.replayEventDelivery('88', {
        expectedVersion: -1,
        requestId: 'replay-1',
        reason: 'x',
      }),
    /记录版本必须为正整数/,
  );
  assert.throws(
    () =>
      jobApi.replayEventDelivery('88', {
        expectedVersion: 1.5,
        requestId: 'replay-1',
        reason: 'x',
      }),
    /记录版本必须为正整数/,
  );
  assert.equal(calls.length, 0);
});

// ---- 设备码授权恢复/轮询行为（root 合审修复的纯逻辑锁定） ----

test('polling keeps the confirmed provider interval across transient read failures', () => {
  // Provider 确认 10s 后：失败 tick（无观测）不回退到更快的间隔。
  let confirmed = confirmedPollInterval(10, null);
  assert.equal(confirmed, 10);
  confirmed = confirmedPollInterval(null, confirmed);
  assert.equal(confirmed, 10);
  confirmed = confirmedPollInterval(undefined, confirmed);
  assert.equal(confirmed, 10);
  assert.equal(pollDelaySeconds(confirmed), 10);
  // 非正/非法观测不覆盖已知确认值；过小观测向下钳到下限。
  assert.equal(confirmedPollInterval(0, confirmed), 10);
  assert.equal(confirmedPollInterval(-1, confirmed), 10);
  assert.equal(confirmedPollInterval(Number.NaN, confirmed), 10);
  assert.equal(confirmedPollInterval(1, confirmed), AUTH_POLL_MIN_INTERVAL_SECONDS);
  // 从未确认过任何间隔：用下限。
  assert.equal(pollDelaySeconds(null), AUTH_POLL_MIN_INTERVAL_SECONDS);
});

test('recovery never starts a new authorization when the active read fails', () => {
  // GET active 异常：只能重试恢复，绝不能发起新授权覆盖既有活动尝试。
  assert.equal(authRecoveryDecision({ error: new Error('network down') }), 'retry');
  assert.equal(authRecoveryDecision(null), 'retry');
  // 响应载荷缺失（data undefined）不是明确 null：归重试，不得发起。
  assert.equal(authRecoveryDecision({}), 'retry');
  assert.equal(authRecoveryDecision({ data: undefined }), 'retry');
  // 残缺 attempt（无 id）同样归重试。
  assert.equal(authRecoveryDecision({ data: { id: '' } }), 'retry');
  // 仅明确 data=null 才允许发起。
  assert.equal(authRecoveryDecision({ data: null }), 'start');
  // 返回活动 attempt 直接接管。
  assert.equal(authRecoveryDecision({ data: { id: '900001' } }), 'adopt');
});

test('cancel outcome honors the server attempt state and rejects a missing state', () => {
  // 服务端已 VERIFIED 的竞态必须原样透传，不能本地强设 CANCELLED。
  assert.equal(cancelOutcome('VERIFIED'), 'VERIFIED');
  assert.equal(cancelOutcome('EXPIRED'), 'EXPIRED');
  assert.equal(cancelOutcome('CANCELLED'), 'CANCELLED');
  // 响应缺失终态=命令失败（缺失≠取消已提交），不得本地回退 CANCELLED。
  assert.throws(() => cancelOutcome(null), /缺失终态/);
  assert.throws(() => cancelOutcome(undefined), /缺失终态/);
  assert.throws(() => cancelOutcome(''), /缺失终态/);
});

test('template trigger rows roundtrip FIXED_RATE without coercing to CRON', () => {
  const raw: JobTemplateTrigger = {
    name: 'r1',
    type: 'FIXED_RATE',
    status: 'ACTIVE',
    timezone: 'UTC',
    intervalSeconds: 300,
    anchorAt: '2026-11-20T09:00:00Z',
    jitterSeconds: 30,
    misfirePolicy: 'FIRE_ONCE',
    startAt: '2026-11-20T00:00:00Z',
  };
  const input = jobTemplateTriggerInput(jobTemplateTriggerRowFromView(raw));
  // 读回保存不得把 FIXED_RATE 变造成 CRON，也不得丢未编辑字段。
  assert.equal(input.type, 'FIXED_RATE');
  assert.equal(input.intervalSeconds, 300);
  assert.equal(input.anchorAt, '2026-11-20T09:00:00Z');
  assert.equal(input.jitterSeconds, 30);
  assert.equal(input.misfirePolicy, 'FIRE_ONCE');
  assert.equal(input.startAt, '2026-11-20T00:00:00Z');
  // 白名单：CRON 专属字段不得混入 FIXED_RATE 载荷。
  assert.equal('expression' in input, false);
});

test('switching trigger type re-whitelists the payload per job_trigger_type', () => {
  const raw: JobTemplateTrigger = {
    name: 'r',
    type: 'FIXED_RATE',
    intervalSeconds: 300,
    anchorAt: '2026-11-20T09:00:00Z',
    upstreamDefinitionId: '999',
    onOutcome: 'SUCCESS',
  };
  const row = { ...jobTemplateTriggerRowFromView(raw), type: 'CRON', expression: '0 0 9 * * *' };
  const input = jobTemplateTriggerInput(row);
  assert.equal(input.type, 'CRON');
  assert.equal(input.expression, '0 0 9 * * *');
  assert.equal('intervalSeconds' in input, false);
  assert.equal('anchorAt' in input, false);
  // upstreamDefinitionId 仅依赖触发器合法（后端 require 会拒绝其余类型携带）。
  assert.equal('upstreamDefinitionId' in input, false);
});

test('unknown trigger types pass through untouched instead of being coerced', () => {
  const raw = { name: 'u', type: 'WEIRD', payloadKey: 'kept' } as unknown as JobTemplateTrigger;
  const input = jobTemplateTriggerInput(jobTemplateTriggerRowFromView(raw));
  assert.equal(input.type, 'WEIRD');
  assert.equal((input as unknown as Record<string, unknown>).payloadKey, 'kept');
});

test('per-type required payload is rejected before any request', () => {
  const row = (trigger: JobTemplateTrigger): JobTemplateTriggerRow =>
    jobTemplateTriggerRowFromView(trigger);
  assert.match(validateJobTemplateTriggerRow(row({ name: 'a', type: 'CRON' })), /缺少 CRON 表达式/);
  assert.match(validateJobTemplateTriggerRow(row({ name: 'b', type: 'FIXED_RATE' })), /间隔秒数/);
  assert.match(
    validateJobTemplateTriggerRow(
      row({ name: 'c', type: 'DAILY_WINDOW', windowStart: '22:00', windowEnd: '06:00' }),
    ),
    /早于结束/,
  );
  assert.match(validateJobTemplateTriggerRow(row({ name: 'd', type: 'ONCE' })), /fireAt/);
  assert.match(validateJobTemplateTriggerRow(row({ name: 'e', type: 'DEPENDENCY' })), /上游任务/);
  assert.equal(
    validateJobTemplateTriggerRow(row({ name: 'ok', type: 'CRON', expression: '0 0 9 * * *' })),
    '',
  );
});

test('template save carries exactly the six keys and the policy roundtrip', async () => {
  const policy = { retry: { maxAttempts: 3, strategy: null, baseSeconds: null, maxSeconds: null } };
  payload = {
    siteId: '1',
    siteVersion: 5,
    priority: null,
    maxParallel: null,
    concurrencyPolicy: null,
    policy: null,
    triggers: [],
  };
  await checkinApi.saveJobTemplate('1', {
    expectedSiteVersion: 4,
    priority: null,
    maxParallel: null,
    concurrencyPolicy: null,
    policy,
    triggers: [],
  });
  const body = JSON.parse(String(calls[calls.length - 1].data)) as Record<string, unknown>;
  // 完整保存六键齐全，policy 不再恒 null：模板策略片段原样回传（roundtrip）。
  assert.deepEqual(Object.keys(body).sort(), [
    'concurrencyPolicy',
    'expectedSiteVersion',
    'maxParallel',
    'policy',
    'priority',
    'triggers',
  ]);
  assert.deepEqual(body.policy, policy);
  assert.match(String(calls[calls.length - 1].url), /job-template/);
});

test('apply freezes every current trigger version including ARCHIVED rows', async () => {
  const preview: ApplyPreview = {
    siteVersion: 3,
    template: {
      siteId: '1',
      siteVersion: 3,
      priority: null,
      maxParallel: null,
      concurrencyPolicy: null,
      policy: null,
      triggers: [],
    },
    targets: [
      {
        accountId: '900001',
        definitionId: '910001',
        expectedVersion: 7,
        before: {
          triggers: [
            { id: 't1', version: 5, status: 'ACTIVE' },
            { id: 't2', version: 9, status: 'ARCHIVED' },
          ],
        },
        after: {},
        triggerChanges: [],
        changed: false,
      },
    ],
  };
  const targets = applyJobTemplateTargets(preview);
  // CAS 冻结集合必须含 ARCHIVED 行：缺一行后端整批回滚。
  assert.deepEqual(targets[0].triggers, [
    { triggerId: 't1', expectedVersion: 5 },
    { triggerId: 't2', expectedVersion: 9 },
  ]);
  payload = { requestId: 'job-req-1', duplicate: false, siteVersion: 3, applied: [] };
  await checkinApi.applyJobTemplate('1', {
    expectedSiteVersion: 3,
    targets,
    reason: '初次下发站点默认模板',
    requestId: 'job-req-1',
  });
  const body = JSON.parse(String(calls[calls.length - 1].data)) as {
    targets: Array<{ triggers: unknown[] }>;
  };
  assert.equal(body.targets[0].triggers.length, 2);
  assert.match(String(calls[calls.length - 1].url), /apply-job-template$/);
});

test('apply freeze extraction fails closed on incomplete or duplicated preview rows', () => {
  const previewOf = (triggers: unknown): ApplyPreview => ({
    siteVersion: 3,
    template: {
      siteId: '1',
      siteVersion: 3,
      priority: null,
      maxParallel: null,
      concurrencyPolicy: null,
      policy: null,
      triggers: [],
    },
    targets: [
      {
        accountId: '900001',
        definitionId: '910001',
        expectedVersion: 7,
        before: { triggers } as ApplyPreview['targets'][number]['before'],
        after: {},
        triggerChanges: [],
        changed: false,
      },
    ],
  });
  // 快照残缺/重复一律拒绝提交（fail closed），绝不默默缩小 CAS 集合；合法空集允许。
  assert.throws(() => applyJobTemplateTargets(previewOf('garbage')), /重新预览/);
  assert.throws(() => applyJobTemplateTargets(previewOf([{ id: 't1' }])), /重新预览/);
  assert.throws(() => applyJobTemplateTargets(previewOf([{ version: 5 }])), /重新预览/);
  assert.throws(() => applyJobTemplateTargets(previewOf([{ id: 't1', version: 0 }])), /重新预览/);
  assert.throws(
    () =>
      applyJobTemplateTargets(
        previewOf([
          { id: 't1', version: 1 },
          { id: 't1', version: 2 },
        ]),
      ),
    /重新预览/,
  );
  const missing = previewOf([]);
  delete (missing.targets[0].before as { triggers?: unknown }).triggers;
  assert.throws(() => applyJobTemplateTargets(missing), /重新预览/);
  assert.deepEqual(applyJobTemplateTargets(previewOf([]))[0].triggers, []);
});

test('template trigger status defaults to PAUSED and stays editable per row', () => {
  const fresh = jobTemplateTriggerInput(jobTemplateTriggerRowFromView({ name: 'n', type: 'CRON' }));
  assert.equal(fresh.status, 'PAUSED');
  const preserved = jobTemplateTriggerInput(
    jobTemplateTriggerRowFromView({ name: 'e', type: 'CRON', status: 'ACTIVE' }),
  );
  assert.equal(preserved.status, 'ACTIVE');
  const edited = jobTemplateTriggerInput({
    ...jobTemplateTriggerRowFromView({ name: 'e', type: 'CRON', status: 'ACTIVE' }),
    status: 'PAUSED',
  });
  assert.equal(edited.status, 'PAUSED');
});

test('template numeric fields parse strict integers with backend bounds', () => {
  assert.equal(strictOptionalInt('', 0, 9, '优先级'), null);
  assert.equal(strictOptionalInt('3', 0, 9, '优先级'), 3);
  assert.throws(() => strictOptionalInt('3.5', 0, 9, '优先级'), /优先级需为 0~9 的整数/);
  assert.throws(() => strictOptionalInt('3oops', 0, 9, '优先级'), /优先级需为 0~9 的整数/);
  assert.throws(() => strictOptionalInt('10', 0, 9, '优先级'), /优先级需为 0~9 的整数/);
  assert.throws(() => strictOptionalInt('0', 1, 1024, '最大并行'), /最大并行需为 1~1024 的整数/);
  // 触发器间隔秒数同样严格：小数与混入字符一律按缺失处理并阻断保存。
  assert.match(
    validateJobTemplateTriggerRow(
      jobTemplateTriggerRowFromView({ name: 'x', type: 'FIXED_RATE', intervalSeconds: 3.5 }),
    ),
    /间隔秒数/,
  );
  assert.match(
    validateJobTemplateTriggerRow({
      ...jobTemplateTriggerRowFromView({ name: 'y', type: 'FIXED_RATE' }),
      intervalSeconds: '3oops',
    }),
    /间隔秒数/,
  );
});

test('custom policy accepts only JSON objects with explicit semantics', () => {
  assert.deepEqual(parseJobTemplatePolicyText('{"retry":{"maxAttempts":3}}'), {
    retry: { maxAttempts: 3 },
  });
  assert.deepEqual(parseJobTemplatePolicyText('{}'), {});
  assert.throws(() => parseJobTemplatePolicyText('null'), /JSON 对象/);
  assert.throws(() => parseJobTemplatePolicyText('[]'), /JSON 对象/);
  assert.throws(() => parseJobTemplatePolicyText('3'), /JSON 对象/);
  assert.throws(() => parseJobTemplatePolicyText(''), /或改回「不设置」/);
  assert.throws(() => parseJobTemplatePolicyText('{bad'), /不是合法 JSON/);
});

test('concurrency policy fallback matches the backend whitelist exactly', () => {
  assert.deepEqual([...JOB_TEMPLATE_CONCURRENCY_POLICIES].sort(), [
    'PARALLEL',
    'REPLACE',
    'SERIAL',
    'SKIP_IF_RUNNING',
  ]);
  assert.equal(
    (JOB_TEMPLATE_CONCURRENCY_POLICIES as readonly string[]).includes('CONCURRENCY'),
    false,
  );
});

test('DAILY_WINDOW keeps timezone editable in the whitelisted payload', () => {
  const input = jobTemplateTriggerInput({
    ...jobTemplateTriggerRowFromView({
      name: 'w',
      type: 'DAILY_WINDOW',
      windowStart: '09:00',
      windowEnd: '18:00',
    }),
    timezone: 'Asia/Shanghai',
  });
  assert.equal(input.timezone, 'Asia/Shanghai');
  assert.equal(input.windowStart, '09:00');
  assert.equal(input.windowEnd, '18:00');
});

test('calendar cancellation previews with empty body and confirms the frozen hash/version', async () => {
  const signal = new AbortController().signal;
  await jobApi.previewCalendarCancel('54', { signal });
  await jobApi.cancelCalendarExecutions(
    '54',
    {
      requestId: 'cancel-preview-1',
      calendarVersion: 8,
      contentHash: 'c'.repeat(64),
      reason: 'Holiday',
    },
    { signal },
  );
  assert.equal(calls[0].url, '/api/v1/admin/job/calendars/54/executions/cancel-preview');
  assert.deepEqual(JSON.parse(String(calls[0].data)), {});
  assert.deepEqual(JSON.parse(String(calls[1].data)), {
    requestId: 'cancel-preview-1',
    calendarVersion: 8,
    contentHash: 'c'.repeat(64),
    reason: 'Holiday',
  });
  assert.equal(calls[1].signal, signal);
});

test('dependency replay posts trigger and definition versions with retained source event', async () => {
  const signal = new AbortController().signal;
  await jobApi.replayTrigger(
    '41',
    {
      requestId: 'replay-1',
      expectedVersion: 3,
      expectedDefinitionVersion: 9,
      eventId: 'event-7',
      reason: 'Recover',
    },
    { signal },
  );
  await jobApi.triggerAction('41', 'reset-anchor', { expectedVersion: 4, requestId: 'anchor-1' });
  assert.equal(calls[0].url, '/api/v1/admin/job/triggers/41/replay');
  assert.deepEqual(JSON.parse(String(calls[0].data)), {
    requestId: 'replay-1',
    expectedVersion: 3,
    expectedDefinitionVersion: 9,
    eventId: 'event-7',
    reason: 'Recover',
  });
  assert.equal(calls[0].signal, signal);
  assert.equal(calls[1].url, '/api/v1/admin/job/triggers/41/reset-anchor');
});

test('cookie import includes optional browser local storage alongside required cookies', async () => {
  const browserStorage = {
    origins: [
      {
        origin: 'https://a.example.com',
        localStorage: [{ name: 'session', value: 'private-value' }],
      },
    ],
  };
  await checkinApi.cookieImport('21', {
    targetOrigin: 'https://a.example.com',
    header: 'k=v',
    browserStorage,
  });
  assert.deepEqual(JSON.parse(String(calls[0].data)), {
    targetOrigin: 'https://a.example.com',
    header: 'k=v',
    browserStorage,
  });
});

test('detailed trigger preview preserves the legacy route and forwards an explicit UTC query clock', async () => {
  const signal = new AbortController().signal;
  const body = {
    name: 'Fixture',
    type: 'CRON',
    timezone: 'UTC',
    expression: '30 8 * * *',
    count: 2,
  };
  const asOf = '2026-01-01T00:00:00Z';
  payload = {
    moments: [],
    normalizedExpression: '0 30 8 * * *',
    stopReason: 'NO_NEXT_FIRE',
    scannedCandidates: 1,
    asOfUtc: asOf,
    horizonUtc: '2031-01-01T00:00:00Z',
    eventDriven: false,
    continuationRequiresCompletion: false,
    randomWindowFixed: true,
  };
  const result = await jobApi.previewTriggerDetailed(body, { signal }, asOf);
  assert.equal(calls[0].url, '/api/v1/admin/job/triggers/preview-details');
  assert.deepEqual(calls[0].params, { asOf });
  assert.equal(calls[0].signal, signal);
  assert.deepEqual(JSON.parse(String(calls[0].data)), body);
  assert.deepEqual(result.data, payload);
  await jobApi.previewTrigger(body, { signal });
  assert.equal(calls[1].url, '/api/v1/admin/job/triggers/preview');
});

test('daily summary GET/PUT use site-scoped paths, three versions and only writable fields', async () => {
  const signal = new AbortController().signal;
  await checkinApi.dailySummary('site/21', { signal });
  await checkinApi.saveDailySummary(
    '21',
    {
      expectedSiteVersion: 3,
      expectedDefinitionVersion: 5,
      expectedTriggerVersion: 7,
      enabled: false,
      localTime: '00:15:30',
      timezone: 'forbidden',
      siteId: 999,
    } as Parameters<typeof checkinApi.saveDailySummary>[1],
    { signal },
  );
  assert.equal(calls[0].url, '/api/v1/admin/plugin/checkin/sites/site%2F21/daily-summary');
  assert.equal(calls[0].signal, signal);
  assert.equal(calls[1].url, '/api/v1/admin/plugin/checkin/sites/21/daily-summary');
  assert.equal(calls[1].method, 'put');
  assert.deepEqual(JSON.parse(String(calls[1].data)), {
    expectedSiteVersion: 3,
    expectedDefinitionVersion: 5,
    expectedTriggerVersion: 7,
    enabled: false,
    localTime: '00:15:30',
  });
  assert.equal(calls[1].signal, signal);
  await checkinApi.saveDailySummary('21', {
    expectedSiteVersion: 4,
    expectedDefinitionVersion: null,
    expectedTriggerVersion: null,
    enabled: true,
    localTime: null,
  });
  assert.deepEqual(JSON.parse(String(calls[2].data)), {
    expectedSiteVersion: 4,
    enabled: true,
    localTime: null,
  });
});
