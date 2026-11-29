import { request, type ApiRequestConfig } from './client';

/** 签到统计 API 合同（docs/checkin-design.md §16.3/§17.1）：只读四端点，全部挂 admin:checkin:run:view。
 * 与后端 CheckinStatisticsDtos 一一对应：ID 为十进制字符串；日期为 ISO yyyy-MM-dd；
 * successRate/coverageRate 分母为 0、或覆盖不完整（coverageComplete=false）时为 null——UI 必须显示
 * 「未提供/未计算」，不得折算成 0。 */

export interface ExecutionStats {
  total: number;
  succeeded: number;
  failed: number;
  timedOut: number;
  cancelled: number;
  skipped: number;
  waitingAuth: number;
  running: number;
  scheduled: number;
  retryWait: number;
  blocked: number;
  unknown: number;
  /** 成功率 = succeeded/(succeeded+failed+timedOut+cancelled+skipped)（已终结五态）；分母为 0 时为 null。 */
  successRate: number | null;
}

export interface DailyResultStats {
  total: number;
  verifiedSuccess: number;
  verifiedAlreadyDone: number;
  /** 覆盖的 (账号, 业务日) 对数（去重）。 */
  coveredAccountDays: number;
  verifiedAccounts: number;
  /** 仅计数提供了奖励摘要的行数；不汇总、不折算单位。 */
  rewardProvidedRows: number;
}

export interface CoverageStats {
  /** 计划机会 (账号, 业务日) 对数：计划推演；与已验证成果及计划外实证分别展示。 */
  expectedAccountDays: number;
  coveredAccountDays: number;
  /** 计划外覆盖（如停用/暂停账号产生的历史日结果），单列不计入覆盖率分母。 */
  extraCoveredAccountDays: number;
  /** expectedAccountDays 为 0、或 coverageComplete=false（分子分母都不全，比例不保证界）时为 null，绝不为 0。 */
  coverageRate: number | null;
  /** 完整性由服务端正向证据判定；不完整时显示未计算，不按日期或触发器类型猜测。 */
  coverageComplete: boolean;
}

/** 单账号连击：非计划日（日历排除）透明跳过，计划而未完成日中断，绝不计入 0 签到的计划日。 */
export interface AccountStreak {
  accountId: string;
  calendarStreak: number;
  plannedStreak: number;
  truncated: boolean;
}

/** 连击集合：按绑定账号逐一返回；多账号并集会拼出不存在的账号连击，禁止聚合站点级单一值。 */
export interface StreakStats {
  accounts: AccountStreak[];
  /** asOf 时刻（ISO 8601 时间戳），连击按此时点计算。 */
  asOf: string;
  lookbackDays: number;
}

/** 逐日矩阵的单账号单元：planned=该日计划机会包含此账号；covered=该日存在 daily_result 行；
 * status=该行 status（无行为 null，展示走 checkin_daily_result_status 字典，未知值原样显示）。
 * 「已验证」只由 covered 判定，与 execution 是否仍保留无关（日成果独立保留）。 */
export interface DailyAccountCell {
  accountId: string;
  planned: boolean;
  covered: boolean;
  status: string | null;
}

/** 单日汇总：三组聚合与 today/summary 同构，另附该日账号矩阵单元。 */
export interface DailySiteDay {
  businessDate: string;
  executions: ExecutionStats;
  dailyResults: DailyResultStats;
  coverage: CoverageStats;
  accounts: DailyAccountCell[];
}

/** GET /site/{siteId}/daily?fromDate&toDate：逐日汇总（跨度 ≤ 400 天，日期成对必填）。
 * days 由后端按业务日给出；coverageRate 为 null 表示未计算或 coverageComplete=false，绝不为 0。 */
export interface DailySiteStatistics {
  siteId: string;
  siteCode: string;
  name: string;
  businessTimezone: string;
  dayResetAt: string;
  fromDate: string;
  toDate: string;
  days: DailySiteDay[];
}

export interface TodayStatistics {
  siteId: string;
  siteCode: string;
  businessDate: string;
  businessTimezone: string;
  dayResetAt: string;
  executions: ExecutionStats;
  dailyResults: DailyResultStats;
  coverage: CoverageStats;
  streaks: StreakStats;
}

export interface SummaryStatistics {
  siteId: string;
  siteCode: string;
  name: string;
  fromDate: string;
  toDate: string;
  executions: ExecutionStats;
  dailyResults: DailyResultStats;
  coverage: CoverageStats;
}

export interface SiteRollup {
  siteId: string;
  siteCode: string;
  name: string;
  executions: ExecutionStats;
  coverage: CoverageStats;
}

export interface OverviewStatistics {
  fromDate: string;
  toDate: string;
  viewTimezone: string;
  executions: ExecutionStats;
  dailyResults: DailyResultStats;
  coverage: CoverageStats;
  sites: SiteRollup[];
}

const ROOT = '/api/v1/admin/plugin/checkin/statistics';
const idPath = (id: string | number) => encodeURIComponent(String(id));

export const statisticsApi = {
  /** 站点当日统计：业务日由站点 businessTimezone+dayResetAt 推导，无日期参数。 */
  today: (siteId: string | number, config?: ApiRequestConfig) =>
    request.get<TodayStatistics>(`${ROOT}/site/${idPath(siteId)}/today`, config),
  /** 站点区间统计：fromDate/toDate 必填成对 ISO 日期，跨度 ≤ 400 天。 */
  summary: (siteId: string | number, fromDate: string, toDate: string, config?: ApiRequestConfig) =>
    request.get<SummaryStatistics>(`${ROOT}/site/${idPath(siteId)}/summary`, {
      ...config,
      params: { fromDate, toDate },
    }),
  /** 站点逐日汇总：fromDate/toDate 必填成对 ISO 日期，跨度 ≤ 400 天。 */
  daily: (siteId: string | number, fromDate: string, toDate: string, config?: ApiRequestConfig) =>
    request.get<DailySiteStatistics>(`${ROOT}/site/${idPath(siteId)}/daily`, {
      ...config,
      params: { fromDate, toDate },
    }),
  /** 跨站点总览：viewTimezone 必填 IANA 时区，负责把报告期转成 UTC 窗口。 */
  overview: (viewTimezone: string, fromDate: string, toDate: string, config?: ApiRequestConfig) =>
    request.get<OverviewStatistics>(`${ROOT}/overview`, {
      ...config,
      params: { viewTimezone, fromDate, toDate },
    }),
};
