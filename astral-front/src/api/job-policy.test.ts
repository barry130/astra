/** 从 astral-front 运行：
 * node -e "require('./tests/helpers/load-typescript.cjs').createSourceLoader()('api/job-policy.test.ts')"
 * 纯模块闭环测试：草稿初始化/序列化/严格校验，不依赖 axios 与 React。 */
import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { JobPolicyPatch } from './job';
import {
  buildPolicy,
  initPolicyDraft,
  JOB_CONCURRENCY_POLICIES,
  parsePolicyNumber,
  parseRetentionDays,
  policyDraftError,
  RETENTION_FIELDS,
} from './job-policy';

const RICH_BASE: JobPolicyPatch = {
  retry: { maxAttempts: 3, strategy: 'FIXED', baseSeconds: 30, maxSeconds: 600 },
  timeout: { attemptSeconds: 180, executionTtlSeconds: 3600 },
  circuit: {
    enabled: false,
    failureThreshold: 5,
    cooldownSeconds: 300,
    halfOpenPermits: 1,
    recoverySuccesses: 1,
    failureWindowSeconds: 300,
    errorCategories: ['NETWORK', 'REMOTE_SERVICE', 'TIMEOUT'],
  },
  retention: {
    executionDays: 90,
    logDays: 30,
    artifactDays: 7,
    dailyResultDays: 400,
    dedupDays: 30,
    auditDays: 365,
  },
  notification: { windowSeconds: 600 },
};

test('initPolicyDraft(null)：全部字段继承，覆盖六键+重试+超时+熔断共17键', () => {
  const draft = initPolicyDraft(null);
  const keys = [
    'retry.maxAttempts',
    'retry.strategy',
    'retry.baseSeconds',
    'retry.maxSeconds',
    'timeout.attemptSeconds',
    'timeout.executionTtlSeconds',
    'circuit.enabled',
    'circuit.failureThreshold',
    'circuit.cooldownSeconds',
    'circuit.halfOpenPermits',
    'circuit.recoverySuccesses',
    ...RETENTION_FIELDS.map((f) => f.key),
  ];
  assert.equal(keys.length, 17);
  for (const key of keys) {
    assert.ok(draft[key], `缺少草稿键 ${key}`);
    assert.equal(draft[key].inherit, true, `${key} 应默认继承`);
  }
});

test('未编辑草稿序列化等于冻结 base（diff 基线不变式，notification/未展示 circuit 键保留）', () => {
  const draft = initPolicyDraft(RICH_BASE);
  assert.equal(JSON.stringify(buildPolicy(draft, RICH_BASE)), JSON.stringify(RICH_BASE));
});

test('circuit.enabled 显式 false 是覆盖值不是继承（root ②③修复回归）', () => {
  const draft = initPolicyDraft({ circuit: { enabled: false } });
  assert.equal(draft['circuit.enabled'].inherit, false);
  assert.equal(draft['circuit.enabled'].value, 'false');
  const built = buildPolicy(draft, { circuit: { enabled: false } });
  assert.equal(built.circuit?.enabled, false);
});

test('保留六键覆盖完整下发，0=永久保留原样通过', () => {
  const draft = initPolicyDraft(null);
  const values: Record<string, string> = {
    'retention.executionDays': '90',
    'retention.logDays': '30',
    'retention.artifactDays': '7',
    'retention.dailyResultDays': '400',
    'retention.dedupDays': '30',
    'retention.auditDays': '0',
  };
  for (const [key, value] of Object.entries(values)) draft[key] = { inherit: false, value };
  const built = buildPolicy(draft, null);
  assert.deepEqual(built.retention, {
    executionDays: 90,
    logDays: 30,
    artifactDays: 7,
    dailyResultDays: 400,
    dedupDays: 30,
    auditDays: 0,
  });
});

test('继承键显式 null 恢复继承，其余 base 字段不动（root ③修复回归）', () => {
  const base: JobPolicyPatch = { retry: { maxAttempts: 3, strategy: 'FIXED' } };
  const draft = initPolicyDraft(base);
  draft['retry.maxAttempts'].inherit = true;
  draft['retry.strategy'].inherit = true;
  const built = buildPolicy(draft, base);
  assert.deepEqual(built.retry, { maxAttempts: null, strategy: null });
});

test('base 未出现过的键继承时不下发 null（空 base 全继承序列化为空对象）', () => {
  assert.equal(JSON.stringify(buildPolicy(initPolicyDraft(null), null)), '{}');
  assert.equal(JSON.stringify(buildPolicy(initPolicyDraft(undefined), undefined)), '{}');
});

test('notification 未编辑原样保留；base 无 notification 不凭空捏造', () => {
  const draft = initPolicyDraft(RICH_BASE);
  draft['retry.maxAttempts'] = { inherit: false, value: '5' };
  const built = buildPolicy(draft, RICH_BASE);
  assert.deepEqual(built.notification, { windowSeconds: 600 });
  assert.deepEqual(built.circuit?.errorCategories, ['NETWORK', 'REMOTE_SERVICE', 'TIMEOUT']);
  assert.equal(built.circuit?.failureWindowSeconds, 300);
  const withoutNotification = buildPolicy(initPolicyDraft(null), { retry: { maxAttempts: 3 } });
  assert.equal(withoutNotification.notification, undefined);
});

test('坏数拒绝：小数/空串/越界/混入字符全部抛错，绝不静默替换', () => {
  assert.throws(
    () => parseRetentionDays('3.5', '执行记录保留天数'),
    /需为 0（永久保留）或 1~3650 的整数/,
  );
  assert.throws(() => parseRetentionDays('', '执行记录保留天数'), /覆盖模式未填写数值/);
  assert.throws(() => parseRetentionDays('-1', '执行记录保留天数'), /需为 0（永久保留）/);
  assert.throws(() => parseRetentionDays('3660', '执行记录保留天数'), /3650/);
  assert.throws(() => parsePolicyNumber('abc', '最大尝试数', 1, 10), /需为 1~10 的整数/);
  assert.throws(() => parsePolicyNumber('', '最大尝试数', 1, 10), /覆盖模式未填写数值/);
  assert.throws(() => parsePolicyNumber('11', '半开探测额度', 1, 10), /需为 1~10 的整数/);
  assert.equal(parsePolicyNumber(' 7 ', '优先级', 0, 9), 7);
});

test('policyDraftError：覆盖坏值返回首个可读错误，合法草稿返回空串', () => {
  const bad = initPolicyDraft(null);
  bad['retry.maxAttempts'] = { inherit: false, value: '3.5' };
  assert.match(policyDraftError(bad), /最大尝试数/);
  const strategy = initPolicyDraft(null);
  strategy['retry.strategy'] = { inherit: false, value: 'BAD' };
  assert.match(policyDraftError(strategy), /FIXED\/LINEAR\/EXPONENTIAL/);
  const cross = initPolicyDraft(null);
  cross['retry.baseSeconds'] = { inherit: false, value: '30' };
  cross['retry.maxSeconds'] = { inherit: false, value: '10' };
  assert.equal(policyDraftError(cross), '退避上限秒不能小于退避基数秒');
  const enabled = initPolicyDraft(null);
  enabled['circuit.enabled'] = { inherit: false, value: 'yes' };
  assert.match(policyDraftError(enabled), /启用或停用/);
  const ok = initPolicyDraft(RICH_BASE);
  ok['retention.auditDays'] = { inherit: false, value: '0' };
  assert.equal(policyDraftError(ok), '');
});

test('并发策略白名单与后端枚举一致：SKIP/QUEUE 非法', () => {
  assert.deepEqual(
    [...JOB_CONCURRENCY_POLICIES],
    ['SERIAL', 'SKIP_IF_RUNNING', 'PARALLEL', 'REPLACE'],
  );
  assert.equal((JOB_CONCURRENCY_POLICIES as readonly string[]).includes('SKIP'), false);
  assert.equal((JOB_CONCURRENCY_POLICIES as readonly string[]).includes('QUEUE'), false);
});
