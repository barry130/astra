package com.astral.checkin;

import com.astral.checkin.CheckinStatisticsDtos.DailyStatistics;
import com.astral.checkin.CheckinStatisticsDtos.OverviewStatistics;
import com.astral.checkin.CheckinStatisticsDtos.SummaryStatistics;
import com.astral.checkin.CheckinStatisticsDtos.TodayStatistics;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import java.time.LocalDate;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 签到统计只读接口（docs/checkin-design.md §16.3/§17.1）：四端点全部挂 admin:checkin:run:view，
 * 响应统一 Result.success，失败全部走异常出口；ID 用十进制字符串。 */
@RestController
@RequestMapping("/api/v1/admin/plugin/checkin/statistics")
public class CheckinStatisticsController {

    private static final String RUN_VIEW = "admin:checkin:run:view";

    private final CheckinStatisticsService statistics;

    public CheckinStatisticsController(CheckinStatisticsService statistics) {
        this.statistics = statistics;
    }

    /** 站点当日统计：业务日由站点 businessTimezone+dayResetAt 推导，不接受日期参数。 */
    @GetMapping("/site/{siteId}/today")
    @RequiresPermission(RUN_VIEW)
    public Result<TodayStatistics> today(@PathVariable("siteId") long siteId) {
        return Result.success(statistics.today(siteId));
    }

    /** 站点区间统计：必填成对 ISO 日期，跨度 ≤ 400 天。 */
    @GetMapping("/site/{siteId}/summary")
    @RequiresPermission(RUN_VIEW)
    public Result<SummaryStatistics> summary(
            @PathVariable("siteId") long siteId,
            @RequestParam("fromDate") @DateTimeFormat(iso = ISO.DATE) LocalDate fromDate,
            @RequestParam("toDate") @DateTimeFormat(iso = ISO.DATE) LocalDate toDate) {
        return Result.success(statistics.summary(siteId, fromDate, toDate));
    }

    /** 站点逐日矩阵：每天聚合 + 账号×日单元；必填成对 ISO 日期，跨度 ≤ 400 天；
     * covered 判定只依赖 daily_result，与 execution 存在与否无关。 */
    @GetMapping("/site/{siteId}/daily")
    @RequiresPermission(RUN_VIEW)
    public Result<DailyStatistics> daily(
            @PathVariable("siteId") long siteId,
            @RequestParam("fromDate") @DateTimeFormat(iso = ISO.DATE) LocalDate fromDate,
            @RequestParam("toDate") @DateTimeFormat(iso = ISO.DATE) LocalDate toDate) {
        return Result.success(statistics.daily(siteId, fromDate, toDate));
    }

    /** 跨站点总览：viewTimezone（IANA）必填，负责把报告期转成 UTC 窗口构建计划机会对集。 */
    @GetMapping("/overview")
    @RequiresPermission(RUN_VIEW)
    public Result<OverviewStatistics> overview(
            @RequestParam("viewTimezone") String viewTimezone,
            @RequestParam("fromDate") @DateTimeFormat(iso = ISO.DATE) LocalDate fromDate,
            @RequestParam("toDate") @DateTimeFormat(iso = ISO.DATE) LocalDate toDate) {
        return Result.success(statistics.overview(fromDate, toDate, viewTimezone));
    }
}
