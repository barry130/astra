/** 任务策略草稿纯模块：字段表、严格解析、草稿初始化与序列化。
 * 被 JobEditDialog（UI）与 node loader 测试共同引用；不依赖 React 与 axios。
 * 数值边界镜像后端 com.astral.job.config.JobPolicyRules.validateEffective；
 * 保留六键 0=永久保留 / 1~3650=天数（设计 §17.1）。序列化以冻结 base 为基：
 * 未编辑组（notification、circuit 未展示键 failureWindowSeconds/errorCategories 等）
 * 原样保留；继承键在 base 存在时显式下发 null 恢复继承，base 未出现过的键不制造 null。 */
import type { JobPolicyPatch } from './job';

export interface PolicyFieldDraft {
  inherit: boolean;
  value: string;
}

export type PolicyDraft = Record<string, PolicyFieldDraft>;

export interface PolicyField {
  key: string;
  path: string;
  label: string;
  placeholder: string;
  min?: number;
  max?: number;
}

export const RETRY_STRATEGIES = ['FIXED', 'LINEAR', 'EXPONENTIAL'] as const;

/** 后端 ConcurrencyPolicy 枚举原序（astral-job schedule/ConcurrencyPolicy.java）；SKIP/QUEUE 非法。 */
export const JOB_CONCURRENCY_POLICIES = [
  'SERIAL',
  'SKIP_IF_RUNNING',
  'PARALLEL',
  'REPLACE',
] as const;

export const RETRY_FIELDS: PolicyField[] = [
  {
    key: 'retry.maxAttempts',
    path: 'maxAttempts',
    label: '最大尝试数（含首次，建议 3）',
    placeholder: '3',
    min: 1,
    max: 10,
  },
  { key: 'retry.strategy', path: 'strategy', label: '退避策略', placeholder: 'EXPONENTIAL' },
  {
    key: 'retry.baseSeconds',
    path: 'baseSeconds',
    label: '退避基数秒（建议 30）',
    placeholder: '30',
    min: 1,
    max: 86400,
  },
  {
    key: 'retry.maxSeconds',
    path: 'maxSeconds',
    label: '退避上限秒（建议 600）',
    placeholder: '600',
    min: 1,
    max: 86400,
  },
];

export const TIMEOUT_FIELDS: PolicyField[] = [
  {
    key: 'timeout.attemptSeconds',
    path: 'attemptSeconds',
    label: '单次尝试超时秒',
    placeholder: '300',
    min: 1,
    max: 3600,
  },
  {
    key: 'timeout.executionTtlSeconds',
    path: 'executionTtlSeconds',
    label: '执行有效期秒',
    placeholder: '86400',
    min: 1,
    max: 604800,
  },
];

export const CIRCUIT_FIELDS: PolicyField[] = [
  { key: 'circuit.enabled', path: 'enabled', label: '启用熔断', placeholder: 'true' },
  {
    key: 'circuit.failureThreshold',
    path: 'failureThreshold',
    label: '失败阈值',
    placeholder: '5',
    min: 1,
    max: 1000,
  },
  {
    key: 'circuit.cooldownSeconds',
    path: 'cooldownSeconds',
    label: '冷却秒数',
    placeholder: '300',
    min: 1,
    max: 86400,
  },
  {
    key: 'circuit.halfOpenPermits',
    path: 'halfOpenPermits',
    label: '半开探测额度',
    placeholder: '1',
    min: 1,
    max: 10,
  },
  {
    key: 'circuit.recoverySuccesses',
    path: 'recoverySuccesses',
    label: '恢复成功次数',
    placeholder: '2',
    min: 1,
    max: 1000,
  },
];

export const RETENTION_FIELDS: PolicyField[] = [
  {
    key: 'retention.executionDays',
    path: 'executionDays',
    label: '执行记录保留天数',
    placeholder: '90',
  },
  { key: 'retention.logDays', path: 'logDays', label: '日志保留天数', placeholder: '30' },
  { key: 'retention.artifactDays', path: 'artifactDays', label: '产物保留天数', placeholder: '7' },
  {
    key: 'retention.dailyResultDays',
    path: 'dailyResultDays',
    label: '每日结果保留天数',
    placeholder: '400',
  },
  { key: 'retention.dedupDays', path: 'dedupDays', label: '去重记录保留天数', placeholder: '30' },
  { key: 'retention.auditDays', path: 'auditDays', label: '审计保留天数', placeholder: '365' },
];

const POLICY_GROUPS: Array<[string, PolicyField[]]> = [
  ['retry', RETRY_FIELDS],
  ['timeout', TIMEOUT_FIELDS],
  ['circuit', CIRCUIT_FIELDS],
  ['retention', RETENTION_FIELDS],
];

/** 覆盖数值严格解析：留空即错（覆盖模式不允许空值），Number 全量解析，
 * 小数/混入字符/越界直接抛错，绝不静默替换为 0/1/null。 */
export function parsePolicyNumber(value: string, label: string, min: number, max: number): number {
  const trimmed = value.trim();
  if (!trimmed) throw new Error(`${label}：覆盖模式未填写数值；若要继承请切回「继承默认」`);
  const parsed = Number(trimmed);
  if (!Number.isSafeInteger(parsed) || parsed < min || parsed > max)
    throw new Error(`${label}需为 ${min}~${max} 的整数`);
  return parsed;
}

/** 保留天数覆盖值：0=永久保留、1~3650=天数；小数/混入字符直接报错（§17.1）。 */
export function parseRetentionDays(value: string, label: string): number {
  const trimmed = value.trim();
  if (!trimmed)
    throw new Error(
      `${label}：覆盖模式未填写数值；0=永久保留、1~3650=保留天数；若要继承请切回「继承默认」`,
    );
  const parsed = Number(trimmed);
  if (!Number.isSafeInteger(parsed) || parsed < 0 || parsed > 3650)
    throw new Error(`${label}需为 0（永久保留）或 1~3650 的整数`);
  return parsed;
}

function groupValues(
  policy: JobPolicyPatch | null | undefined,
  group: string,
): Record<string, unknown> | null | undefined {
  const value = policy?.[group as keyof JobPolicyPatch] as
    Record<string, unknown> | null | undefined;
  return value && typeof value === 'object' ? value : undefined;
}

/** 从既有策略覆盖初始化草稿。注意：circuit.enabled 的显式 false 是覆盖值，不是继承；
 * retry.strategy 非空字符串才覆盖，null/缺省一律继承。 */
export function initPolicyDraft(policy: JobPolicyPatch | null | undefined): PolicyDraft {
  const draft: PolicyDraft = {};
  for (const [group, fields] of POLICY_GROUPS) {
    const values = groupValues(policy, group);
    for (const field of fields) {
      if (field.path === 'enabled') {
        const enabled = values?.enabled;
        draft[field.key] =
          enabled === true || enabled === false
            ? { inherit: false, value: String(enabled) }
            : { inherit: true, value: '' };
        continue;
      }
      if (field.path === 'strategy') {
        const strategy = values?.strategy;
        draft[field.key] =
          typeof strategy === 'string' && strategy
            ? { inherit: false, value: strategy }
            : { inherit: true, value: '' };
        continue;
      }
      const current = values?.[field.path];
      draft[field.key] =
        typeof current === 'number'
          ? { inherit: false, value: String(current) }
          : { inherit: true, value: '' };
    }
  }
  return draft;
}

function draftFieldError(group: string, field: PolicyField, draft: PolicyDraft): string {
  const d = draft[field.key];
  if (!d || d.inherit) return '';
  try {
    if (field.path === 'enabled') {
      if (d.value !== 'true' && d.value !== 'false')
        throw new Error(`${field.label}：覆盖模式需选择启用或停用`);
    } else if (field.path === 'strategy') {
      if (!(RETRY_STRATEGIES as readonly string[]).includes(d.value.trim()))
        throw new Error(`${field.label}需为 FIXED/LINEAR/EXPONENTIAL 之一`);
    } else if (group === 'retention') {
      parseRetentionDays(d.value, field.label);
    } else if (field.min !== undefined && field.max !== undefined) {
      parsePolicyNumber(d.value, field.label, field.min, field.max);
    }
  } catch (error) {
    return error instanceof Error ? error.message : String(error);
  }
  return '';
}

/** 覆盖草稿整体校验：任一覆盖字段非法即返回可读错误；全部合法返回空串。 */
export function policyDraftError(draft: PolicyDraft): string {
  for (const [group, fields] of POLICY_GROUPS) {
    for (const field of fields) {
      const message = draftFieldError(group, field, draft);
      if (message) return message;
    }
  }
  const base = draft['retry.baseSeconds'];
  const max = draft['retry.maxSeconds'];
  if (base && max && !base.inherit && !max.inherit) {
    const baseSeconds = Number(base.value);
    const maxSeconds = Number(max.value);
    if (Number.isFinite(baseSeconds) && Number.isFinite(maxSeconds) && maxSeconds < baseSeconds)
      return '退避上限秒不能小于退避基数秒';
  }
  return '';
}

/** 以冻结 base 为基序列化草稿：未编辑组原样保留；继承键在 base 存在时显式 null 恢复继承，
 * base 未出现过的键不制造 null。覆盖键严格解析，坏值直接抛错。 */
export function buildPolicy(
  draft: PolicyDraft,
  base: JobPolicyPatch | null | undefined,
): JobPolicyPatch {
  const merged = JSON.parse(JSON.stringify(base ?? {})) as Record<
    string,
    Record<string, unknown> | null
  >;
  const write = (group: string, path: string, value: unknown) => {
    const target = merged[group];
    merged[group] =
      target && typeof target === 'object' ? { ...target, [path]: value } : { [path]: value };
  };
  for (const [group, fields] of POLICY_GROUPS) {
    for (const field of fields) {
      const d = draft[field.key];
      if (!d) continue;
      const target = merged[group];
      const baseGroup = target && typeof target === 'object' ? target : null;
      if (d.inherit) {
        if (baseGroup && Object.prototype.hasOwnProperty.call(baseGroup, field.path))
          baseGroup[field.path] = null;
        continue;
      }
      if (field.path === 'enabled') {
        if (d.value !== 'true' && d.value !== 'false')
          throw new Error(`${field.label}：覆盖模式需选择启用或停用`);
        write(group, field.path, d.value === 'true');
      } else if (field.path === 'strategy') {
        const strategy = d.value.trim();
        if (!(RETRY_STRATEGIES as readonly string[]).includes(strategy))
          throw new Error(`${field.label}需为 FIXED/LINEAR/EXPONENTIAL 之一`);
        write(group, field.path, strategy);
      } else if (group === 'retention') {
        write(group, field.path, parseRetentionDays(d.value, field.label));
      } else if (field.min !== undefined && field.max !== undefined) {
        write(group, field.path, parsePolicyNumber(d.value, field.label, field.min, field.max));
      }
    }
  }
  return merged as JobPolicyPatch;
}
