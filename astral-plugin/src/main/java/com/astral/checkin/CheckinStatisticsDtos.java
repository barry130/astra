package com.astral.checkin;

import java.time.LocalDate;
import java.util.List;

/** 签到统计只读视图契约（docs/checkin-design.md §16.3/§17.1 口径）。ID 一律十进制字符串；
 * 未计算数据用 null/完整度字段表达，前端不得把 null 显示成 0 或造单位。 */
public final class CheckinStatisticsDtos {
    private CheckinStatisticsDtos() {}

    /** 执行态聚合（口径 C2）：按快照归属站点/账号，终态集合 = ExecutionState.terminal()
     * 五态（SUCCEEDED/FAILED/TIMED_OUT/CANCELLED/SKIPPED）；ALREADY_DONE 经内核已并入 SUCCEEDED；
     * WAITING_AUTH 按状态而非 outcome 计数。 */
    public record ExecutionStats(
            long total,
            long succeeded,
            long failed,
            long timedOut,
            long cancelled,
            long skipped,
            long waitingAuth,
            long running,
            long scheduled,
            long retryWait,
            long blocked,
            long unknown,
            /** 分母 = succeeded+failed+timedOut+cancelled+skipped（已终结实例），为 0 时 null（未计算）。 */
            Double successRate) {}

    /** 每日成果聚合（口径 C6）：奖励只统计"提供了 reward_summary_json 的行数"，不汇总未知单位。 */
    public record DailyResultStats(
            long total,
            long verifiedSuccess,
            long verifiedAlreadyDone,
            long coveredAccountDays,
            long verifiedAccounts,
            long rewardProvidedRows) {}

    /** 覆盖率（口径 C3/C5）：expected = 真实触发器+日历推得的计划机会 (账号,业务日) 对集；
     * covered 只数落在计划内的对；计划外已验证对单独列出。 */
    public record CoverageStats(
            long expectedAccountDays,
            long coveredAccountDays,
            long extraCoveredAccountDays,
            /** expected 为 0，或 coverageComplete=false（分子分母都不全，比例不保证任何界）时为 null；
             * 实证计数仍如实返回。 */
            Double coverageRate,
            /** true 仅当窗口覆盖的每个站点业务日都有不可变覆盖账本结算且链复核通过
             * （V20261120009）；当日/未来日无结算、bootstrap 之前的历史、未结算/复核失败的天
             * 一律 false——E1~E4 只证伪；FIXED_DELAY/DEPENDENCY 实证补集同样 false。 */
            boolean coverageComplete) {}

    /** 单账号连击（口径 C4）：calendarStreak = 连续已验证日（asOf 当日已验证才计入）；
     * plannedStreak = 连续"计划且已验证"的机会日——非计划日（日历排除）透明跳过不中断，
     * 计划而未完成日中断，绝不把 0 签到的计划日计入。 */
    public record AccountStreak(
            String accountId,
            long calendarStreak,
            long plannedStreak,
            /** 该账号连续区间触及回看下限时 true，真实连续可能更长。 */
            boolean truncated) {}

    /** 连击集合：按绑定账号逐一返回。多账号日期并集会拼出不存在的账号连击，禁止聚合站点级单一值。 */
    public record StreakStats(List<AccountStreak> accounts, String asOf, int lookbackDays) {}

    /** GET /site/{siteId}/daily 的账号×业务日矩阵单元：planned=该日在计划机会集内；
     * covered=该日存在日成果行（只依赖 daily_result，与 execution 存在与否无关——execution
     * 清理不破坏判定）；status 为该行状态（字典 checkin_daily_result_status），无行为 null。 */
    public record AccountDay(String accountId, boolean planned, boolean covered, String status) {}

    /** 逐日行：executions/dailyResults/coverage 均为单日聚合；未结算/复核失败的天（含当日）
     * coverageComplete=false、coverageRate=null，结算且链复核通过的历史天可为 true 并给出可计算
     * rate，计数（expected 为计划推演）始终如实返回。 */
    public record DailyRow(
            LocalDate businessDate,
            ExecutionStats executions,
            DailyResultStats dailyResults,
            CoverageStats coverage,
            List<AccountDay> accounts) {}

    /** GET /site/{siteId}/daily?fromDate&toDate：站点业务日口径的稠密逐日序列
     * （升序、跨度 ≤ 400 天，无数据日也返回零值行）。 */
    public record DailyStatistics(
            String siteId,
            String siteCode,
            String name,
            String businessTimezone,
            String dayResetAt,
            LocalDate fromDate,
            LocalDate toDate,
            List<DailyRow> days) {}

    /** GET /site/{siteId}/today：站点自身业务时区 + dayResetAt 推导当日业务日；
     * 执行态只统计当日业务日，回看窗口仅用于连击；覆盖完整度只按当日业务窗口的证据评估。 */
    public record TodayStatistics(
            String siteId,
            String siteCode,
            LocalDate businessDate,
            String businessTimezone,
            String dayResetAt,
            ExecutionStats executions,
            DailyResultStats dailyResults,
            CoverageStats coverage,
            StreakStats streaks) {}

    /** GET /site/{siteId}/summary?fromDate&toDate：必填成对 ISO 日期，跨度 ≤ 400 天。 */
    public record SummaryStatistics(
            String siteId,
            String siteCode,
            String name,
            LocalDate fromDate,
            LocalDate toDate,
            ExecutionStats executions,
            DailyResultStats dailyResults,
            CoverageStats coverage) {}

    /** GET /overview 的单站点滚动汇总。 */
    public record SiteRollup(
            String siteId, String siteCode, String name, ExecutionStats executions, CoverageStats coverage) {}

    /** GET /overview?viewTimezone&fromDate&toDate：viewTimezone（IANA）必填。执行按 scheduled_at、
     * 日成果按 verified_at 落入视图时区换算的 UTC 窗口（明确时刻口径）；窗口内两侧覆盖对的"日期"
     * 均为时刻在视图时区下的映射日期，与计划窗口同口径，不混用各站点 business_date 列。 */
    public record OverviewStatistics(
            LocalDate fromDate,
            LocalDate toDate,
            String viewTimezone,
            ExecutionStats executions,
            DailyResultStats dailyResults,
            CoverageStats coverage,
            List<SiteRollup> sites) {}
}
