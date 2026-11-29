/** 设备码授权恢复/轮询的可测纯逻辑：不持有 React 状态；行为由 api/job-checkin.test.ts 锁定。
 * 规则：Provider 已确认的轮询间隔跨 tick 保留，瞬时读取失败不退避到更快的间隔；
 * 恢复 GET 异常只可重试，绝不发起新授权覆盖既有活动尝试；取消后的终态以后端 Attempt.state 为准。 */

/** 恢复决策所需的最小授权尝试合同（与 api/checkin.ts 的 CheckinAuthAttempt 结构对齐）。 */
export interface AuthAttemptLike {
  id: string;
}

export const AUTH_POLL_MIN_INTERVAL_SECONDS = 2;

/** 成功 tick 观测到 Provider interval 时刷新确认间隔（不快于下限）；失败/缺失 tick 沿用上次确认值。 */
export function confirmedPollInterval(
  observed: number | null | undefined,
  lastConfirmed: number | null,
): number | null {
  if (typeof observed === 'number' && Number.isFinite(observed) && observed > 0) {
    return Math.max(observed, AUTH_POLL_MIN_INTERVAL_SECONDS);
  }
  return lastConfirmed;
}

/** 下一次轮询延迟：无任何确认值时用下限，已知确认值不快于下限。 */
export function pollDelaySeconds(confirmed: number | null): number {
  return Math.max(confirmed ?? AUTH_POLL_MIN_INTERVAL_SECONDS, AUTH_POLL_MIN_INTERVAL_SECONDS);
}

export type AuthRecoveryDecision = 'adopt' | 'start' | 'retry';

/** 重开恢复决策：读取异常或响应载荷缺失（data undefined）都不是明确 null，只能重试恢复；
 * 仅明确 data===null 才允许发起新授权；带 id 的活动 attempt 直接接管，残缺 attempt 归重试。 */
export function authRecoveryDecision(
  outcome: { data?: AuthAttemptLike | null; error?: unknown } | null | undefined,
): AuthRecoveryDecision {
  if (!outcome || outcome.error !== undefined || outcome.data === undefined) return 'retry';
  if (outcome.data && outcome.data.id) return 'adopt';
  if (outcome.data === null) return 'start';
  return 'retry';
}

/** 取消授权后的终态以后端返回的 Attempt.state 为准（服务可能已 VERIFIED 竞态）；
 * 响应缺失 state 必须视为命令失败（缺失≠取消已提交），由调用方保持可恢复/可重读。 */
export function cancelOutcome(serverState: string | null | undefined): string {
  if (typeof serverState === 'string' && serverState) return serverState;
  throw new Error('取消响应缺失终态，请重读授权状态');
}
