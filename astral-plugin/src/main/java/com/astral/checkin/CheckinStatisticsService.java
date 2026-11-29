package com.astral.checkin;

import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResult;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.checkin.CheckinStatisticsDtos.AccountDay;
import com.astral.checkin.CheckinStatisticsDtos.AccountStreak;
import com.astral.checkin.CheckinStatisticsDtos.CoverageStats;
import com.astral.checkin.CheckinStatisticsDtos.DailyResultStats;
import com.astral.checkin.CheckinStatisticsDtos.DailyRow;
import com.astral.checkin.CheckinStatisticsDtos.DailyStatistics;
import com.astral.checkin.CheckinStatisticsDtos.ExecutionStats;
import com.astral.checkin.CheckinStatisticsDtos.OverviewStatistics;
import com.astral.checkin.CheckinStatisticsDtos.SiteRollup;
import com.astral.checkin.CheckinStatisticsDtos.StreakStats;
import com.astral.checkin.CheckinStatisticsDtos.SummaryStatistics;
import com.astral.checkin.CheckinStatisticsDtos.TodayStatistics;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.entity.JobTrigger;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.job.execution.ExecutionState;
import com.astral.job.schedule.JobScheduleService;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 签到统计只读服务（口径 docs/checkin-design.md §16.3/§17.1）：执行态按快照归属站点/账号，
 * 成功率分母 = ExecutionState.terminal() 五态；计划机会对集由真实触发器+日历推导（CRON/FIXED_RATE/
 * DAILY_WINDOW/ONCE 精确重建），FIXED_DELAY/DEPENDENCY 只能以实证执行补集且 coverageComplete=false，
 * 覆盖不完整时比率置 null（分子分母都不全，不保证界），绝不伪造计划覆盖；奖励只数提供了
 * reward_summary_json 的行数，不汇总未知单位；连击按账号逐一计算，禁止账号并集伪连击。
 * 覆盖完整度硬边界：E1~E4 证据规则只是【证伪】，不是不可变覆盖证明——当前绑定 + ACTIVE 且执行
 * 未见版本差异，不能反推窗口内未发生暂停/改版/晚绑定又解绑（当日已过去时段同样是历史，
 * 漏物化的日子根本没有执行证据）；当前时刻向未来只是计划推演，不是覆盖事实。因此
 * coverageComplete=false 且 coverageRate=null 在缺证据时一律成立；不可变覆盖账本
 * （V20261120009）落地后，结算且链复核通过的过去业务日接通正向证据（true/可计算 rate），
 * 当日/未来/未结算/复核失败的天仍恒 false。E1~E4 仍保留：
 * 解绑时刻（archived_at）在窗口内或之后、停用/未绑定（无时刻证据）、非 ACTIVE 定义/触发器
 * （PAUSED/COMPLETED 无状态时刻）、窗口内执行冻结的 schedule/calendar 版本与当前不一致
 * （改版证伪）一律 false；绑定/触发器创建时刻之前的点火按 create_time 裁剪（有证据，不伪造机会），
 * 连击下限同源对齐，不因绑定晚于回看下限误报 truncated。执行未冻结版本列时改版证据不可用，
 * 是本口径的已知保守边界。 */
@Service
public class CheckinStatisticsService {

    private static final int MAX_SPAN_DAYS = 400;
    private static final int LOOKBACK_DAYS = 400;
    private static final int MAX_FIRES_PER_TRIGGER = 2000;
    private static final Set<String> PRECISE_TRIGGER_TYPES = Set.of("CRON", "FIXED_RATE", "DAILY_WINDOW", "ONCE");

    /** 不可变覆盖账本（V20261120009）：L1 事件捕获/三表/结算复核已落地，但正向证据尚未接通——
     * 当前 settleDay/planRow 冻结的是"当前配置"而非基线+before/after 事件按有效时刻重放的
     * 当日状态（配置变更后结算会把今日状态当成昨日计划，browser review P1），planRow 亦未按
     * 业务日核算真实点火（cron 星期/once/窗口/起止）；统计读侧尚未消费 L2 冻结计划作分母。
     * 重放与分母接通前置 false：不可仅有结算 header/hash 就正向证明，一律 false/rate=null。 */
    private static final boolean IMMUTABLE_COVERAGE_LEDGER = false;

    private final PluginRegistry plugins;
    private final CheckinSiteMapper sites;
    private final CheckinAccountMapper accounts;
    private final CheckinDailyResultMapper dailyResults;
    private final JobTriggerMapper triggers;
    private final JobExecutionMapper executions;
    private final JobDefinitionMapper definitions;
    private final JobScheduleService schedules;
    private final JsonMapper json;
    private final CheckinCoverageLedgerService coverageLedger;

    public CheckinStatisticsService(
            PluginRegistry plugins,
            CheckinSiteMapper sites,
            CheckinAccountMapper accounts,
            CheckinDailyResultMapper dailyResults,
            JobTriggerMapper triggers,
            JobExecutionMapper executions,
            JobDefinitionMapper definitions,
            JobScheduleService schedules,
            JsonMapper json,
            CheckinCoverageLedgerService coverageLedger) {
        this.plugins = plugins;
        this.sites = sites;
        this.accounts = accounts;
        this.dailyResults = dailyResults;
        this.triggers = triggers;
        this.executions = executions;
        this.definitions = definitions;
        this.schedules = schedules;
        this.json = json;
        this.coverageLedger = coverageLedger;
    }

    /** 站点当日统计：业务日由站点 businessTimezone+dayResetAt 推导，不接受日期参数；
     * 执行态只统计当日业务日的行，回看窗口仅供连击使用；覆盖完整度只按当日业务窗口的证据评估。 */
    public TodayStatistics today(long siteId) {
        requireEnabled();
        CheckinSite site = requireSite(siteId);
        LocalDate today = businessDate(site, LocalDateTime.now(ZoneOffset.UTC));
        LocalDate from = today.minusDays(LOOKBACK_DAYS - 1L);
        List<JobExecution> executions = executionsInBusinessRange(from, today);
        List<CheckinDailyResult> daily = dailyResultsOf(site.getId(), from, today);
        Cohort currentDay = cohort(
                site,
                windowStartUtc(site, today),
                windowEndUtc(site, today),
                executions.stream()
                        .filter(row -> today.equals(row.getBusinessDate()))
                        .toList(),
                fire -> businessDate(site, fire),
                row -> row.getBusinessDate());
        Cohort lookback = cohort(
                site,
                windowStartUtc(site, from),
                windowEndUtc(site, today),
                executions,
                fire -> businessDate(site, fire),
                row -> row.getBusinessDate());
        List<JobExecution> ownedToday = executions.stream()
                .filter(row -> belongsToSite(row, site.getId()) && today.equals(row.getBusinessDate()))
                .toList();
        List<CheckinDailyResult> dailyToday = daily.stream()
                .filter(row -> today.equals(row.getBusinessDate()))
                .toList();
        return new TodayStatistics(
                Long.toString(site.getId()),
                site.getSiteCode(),
                today,
                site.getBusinessTimezone(),
                site.getDayResetAt(),
                executionStats(ownedToday),
                dailyResultStats(dailyToday),
                coverageStats(
                        currentDay.pairs(),
                        pairsOf(dailyToday),
                        // 当日业务日尚未结算（结算只发生在日结束后的 CHECKIN_DAILY_SUMMARY）→ 恒不可证。
                        currentDay.complete()
                                && IMMUTABLE_COVERAGE_LEDGER
                                && windowProvable(site, windowStartUtc(site, today), windowEndUtc(site, today))),
                streaks(daily, lookback, today, fire -> businessDate(site, fire)));
    }

    /** 站点区间统计：必填成对 ISO 日期，跨度 ≤ 400 天；单站点视图沿用 business_date 列（本站点时区口径）。
     * 覆盖完整度硬边界：缺不可变覆盖账本 → 恒 false（当日已过去时段同样是历史，见类注释）。 */
    public SummaryStatistics summary(long siteId, LocalDate fromDate, LocalDate toDate) {
        requireEnabled();
        CheckinSite site = requireSite(siteId);
        validateRange(fromDate, toDate);
        List<JobExecution> executions = executionsInBusinessRange(fromDate, toDate);
        List<CheckinDailyResult> daily = dailyResultsOf(site.getId(), fromDate, toDate);
        Cohort cohort = cohort(
                site,
                windowStartUtc(site, fromDate),
                windowEndUtc(site, toDate),
                executions,
                fire -> businessDate(site, fire),
                row -> row.getBusinessDate());
        List<JobExecution> owned = executions.stream()
                .filter(row -> belongsToSite(row, site.getId()))
                .toList();
        return new SummaryStatistics(
                Long.toString(site.getId()),
                site.getSiteCode(),
                site.getName(),
                fromDate,
                toDate,
                executionStats(owned),
                dailyResultStats(daily),
                coverageStats(
                        cohort.pairs(),
                        pairsOf(daily),
                        cohort.complete()
                                && IMMUTABLE_COVERAGE_LEDGER
                                && windowProvable(site, windowStartUtc(site, fromDate), windowEndUtc(site, toDate))));
    }

    /** 跨站点总览（明确时刻口径）：执行按 scheduled_at、日成果按 verified_at 落入 viewTimezone
     * 换算的 UTC 窗口；覆盖对两侧（计划机会与已验证）的日期均为时刻在视图时区下的映射，
     * 与计划窗口同口径，不混用各站点 business_date 列；只统计未归档站点。 */
    public OverviewStatistics overview(LocalDate fromDate, LocalDate toDate, String viewTimezone) {
        requireEnabled();
        ZoneId viewZone = parseZone(viewTimezone);
        validateRange(fromDate, toDate);
        LocalDateTime windowStart =
                LocalDateTime.ofInstant(fromDate.atStartOfDay(viewZone).toInstant(), ZoneOffset.UTC);
        LocalDateTime windowEnd = LocalDateTime.ofInstant(
                toDate.plusDays(1).atStartOfDay(viewZone).toInstant(), ZoneOffset.UTC);
        Function<LocalDateTime, LocalDate> fireDate =
                moment -> moment.toInstant(ZoneOffset.UTC).atZone(viewZone).toLocalDate();
        Function<JobExecution, LocalDate> executionDate =
                row -> row.getScheduledFor() == null ? null : fireDate.apply(row.getScheduledFor());
        List<CheckinSite> siteRows = sites.selectList(new QueryWrapper<CheckinSite>().isNull("archived_at"));
        // E1（站点级）：窗口内或之后解绑的站点整体从总览消失，其计划对从分母失真且不可从不可变数据重建。
        Long archivedSites = sites.selectCount(
                new QueryWrapper<CheckinSite>().isNotNull("archived_at").ge("archived_at", windowStart));
        List<JobExecution> executions = executionsInScheduledWindow(windowStart, windowEnd);
        List<CheckinDailyResult> daily = dailyResultsInVerifiedWindow(windowStart, windowEnd);
        List<JobExecution> allOwned = new ArrayList<>();
        List<CheckinDailyResult> allCovered = new ArrayList<>();
        List<SiteRollup> rollups = new ArrayList<>();
        long expected = 0;
        long covered = 0;
        long extra = 0;
        // 账本正向证据按站点业务日逐日复核（windowProvable）；站点解绑另作 E1 站点级证伪。
        boolean complete = (archivedSites == null || archivedSites == 0) && IMMUTABLE_COVERAGE_LEDGER;
        for (CheckinSite site : siteRows) {
            List<JobExecution> owned = executions.stream()
                    .filter(row -> belongsToSite(row, site.getId()))
                    .toList();
            List<CheckinDailyResult> siteDaily = daily.stream()
                    .filter(row -> site.getId().equals(row.getSiteId()))
                    .toList();
            Cohort cohort = cohort(site, windowStart, windowEnd, executions, fireDate, executionDate);
            // 站点级 rollup 与顶层同口径：逐日结算复核（修复 lead66 L316 泄漏的同位门控）。
            CoverageStats siteCoverage = coverageStats(
                    cohort.pairs(),
                    viewPairsOf(siteDaily, viewZone),
                    cohort.complete() && IMMUTABLE_COVERAGE_LEDGER && windowProvable(site, windowStart, windowEnd));
            allOwned.addAll(owned);
            allCovered.addAll(siteDaily);
            expected += siteCoverage.expectedAccountDays();
            covered += siteCoverage.coveredAccountDays();
            extra += siteCoverage.extraCoveredAccountDays();
            complete &= siteCoverage.coverageComplete();
            rollups.add(new SiteRollup(
                    Long.toString(site.getId()),
                    site.getSiteCode(),
                    site.getName(),
                    executionStats(owned),
                    siteCoverage));
        }
        Double rate = (!complete || expected == 0) ? null : (double) covered / (double) expected;
        return new OverviewStatistics(
                fromDate,
                toDate,
                viewTimezone,
                executionStats(allOwned),
                dailyResultStats(allCovered),
                new CoverageStats(expected, covered, extra, rate, complete),
                rollups);
    }

    /** 站点逐日矩阵：每天一组聚合 + 账号×日单元；计划对集对整个区间一次重建；完整度按账本硬边界
     * 统一给出（缺不可变覆盖账本 → 所有天恒 false，含当日；见类注释）；
     * days 按业务日升序稠密返回，跨度 ≤ 400 天。 */
    public DailyStatistics daily(long siteId, LocalDate fromDate, LocalDate toDate) {
        requireEnabled();
        CheckinSite site = requireSite(siteId);
        validateRange(fromDate, toDate);
        List<JobExecution> executions = executionsInBusinessRange(fromDate, toDate);
        List<CheckinDailyResult> daily = dailyResultsOf(site.getId(), fromDate, toDate);
        Cohort cohort = cohort(
                site,
                windowStartUtc(site, fromDate),
                windowEndUtc(site, toDate),
                executions,
                fire -> businessDate(site, fire),
                row -> row.getBusinessDate());
        Map<LocalDate, List<CheckinDailyResult>> dailyByDate = new LinkedHashMap<>();
        for (CheckinDailyResult row : daily) {
            dailyByDate
                    .computeIfAbsent(row.getBusinessDate(), key -> new ArrayList<>())
                    .add(row);
        }
        Map<LocalDate, List<JobExecution>> ownedByDate = new LinkedHashMap<>();
        for (JobExecution row : executions) {
            if (belongsToSite(row, site.getId())) {
                ownedByDate
                        .computeIfAbsent(row.getBusinessDate(), key -> new ArrayList<>())
                        .add(row);
            }
        }
        Map<LocalDate, CheckinCoverageLedgerService.DayProof> proofs =
                IMMUTABLE_COVERAGE_LEDGER ? coverageLedger.verifyRange(site.getId(), fromDate, toDate) : Map.of();
        List<DailyRow> days = new ArrayList<>();
        for (LocalDate date = fromDate; !date.isAfter(toDate); date = date.plusDays(1)) {
            List<CheckinDailyResult> rows = dailyByDate.getOrDefault(date, List.of());
            days.add(new DailyRow(
                    date,
                    executionStats(ownedByDate.getOrDefault(date, List.of())),
                    dailyResultStats(rows),
                    coverageStats(
                            pairsOf(cohort, date),
                            pairsOf(rows),
                            cohort.complete()
                                    && IMMUTABLE_COVERAGE_LEDGER
                                    && proofs.get(date).provable()),
                    accountDays(cohort, date, rows)));
        }
        return new DailyStatistics(
                Long.toString(site.getId()),
                site.getSiteCode(),
                site.getName(),
                site.getBusinessTimezone(),
                site.getDayResetAt(),
                fromDate,
                toDate,
                days);
    }

    /** 账本正向证据：窗口覆盖的每个站点业务日都必须有结算行且链复核通过；当日/未来日无结算、
     * bootstrap 之前的历史、任一天复核失败（结算/计划行被删改、事件链缺行）都使整个窗口回退 false。 */
    private boolean windowProvable(CheckinSite site, LocalDateTime windowStart, LocalDateTime windowEnd) {
        LocalDate from = businessDate(site, windowStart);
        LocalDate to = businessDate(site, windowEnd.minusSeconds(1));
        if (!IMMUTABLE_COVERAGE_LEDGER
                || from.isAfter(to)
                || to.toEpochDay() - from.toEpochDay() > MAX_SPAN_DAYS + 1L) {
            return false;
        }
        Map<LocalDate, CheckinCoverageLedgerService.DayProof> proofs =
                coverageLedger.verifyRange(site.getId(), from, to);
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            if (!proofs.get(date).provable()) {
                return false;
            }
        }
        return true;
    }

    /** 计划对集中属于指定业务日的子集。 */
    private Set<String> pairsOf(Cohort cohort, LocalDate date) {
        return cohort.pairs().stream()
                .filter(pair -> pair.endsWith("|" + date))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** 账号×日单元：计划成员 ∪ 当日有日成果行的账号。解绑账号的已验证行如实出现（planned=false）；
     * covered 只依赖 daily_result，与 execution 存在与否无关（execution 清理不影响判定）。 */
    private List<AccountDay> accountDays(Cohort cohort, LocalDate date, List<CheckinDailyResult> rows) {
        Map<Long, String> statusByAccount = new LinkedHashMap<>();
        for (CheckinDailyResult row : rows) {
            statusByAccount.putIfAbsent(row.getAccountId(), row.getStatus());
        }
        Set<Long> accountIds = new LinkedHashSet<>();
        for (CheckinAccount member : cohort.members()) {
            accountIds.add(member.getId());
        }
        accountIds.addAll(statusByAccount.keySet());
        List<AccountDay> cells = new ArrayList<>();
        for (Long accountId : accountIds) {
            cells.add(new AccountDay(
                    Long.toString(accountId),
                    cohort.pairs().contains(pair(accountId, date)),
                    statusByAccount.containsKey(accountId),
                    statusByAccount.get(accountId)));
        }
        return cells;
    }

    private void requireEnabled() {
        if (!plugins.isEnabled(CheckinPlugin.ID)) {
            throw BusinessException.of("Check-in plugin unavailable");
        }
    }

    private CheckinSite requireSite(long siteId) {
        if (siteId <= 0) {
            throw new IllegalArgumentException("ID must be positive");
        }
        CheckinSite site = sites.selectById(siteId);
        if (site == null) {
            throw BusinessException.of("Check-in site not found");
        }
        return site;
    }

    private void validateRange(LocalDate fromDate, LocalDate toDate) {
        if (fromDate == null || toDate == null) {
            throw new IllegalArgumentException("fromDate and toDate are required");
        }
        if (fromDate.isAfter(toDate)) {
            throw new IllegalArgumentException("fromDate must not be after toDate");
        }
        if (ChronoUnit.DAYS.between(fromDate, toDate) + 1 > MAX_SPAN_DAYS) {
            throw new IllegalArgumentException("Date range must be within " + MAX_SPAN_DAYS + " days");
        }
    }

    private ZoneId parseZone(String viewTimezone) {
        if (viewTimezone == null || viewTimezone.isBlank()) {
            throw new IllegalArgumentException("viewTimezone is required");
        }
        try {
            return ZoneId.of(viewTimezone);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid viewTimezone");
        }
    }

    private ZoneId zone(CheckinSite site) {
        try {
            return ZoneId.of(site.getBusinessTimezone());
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Check-in site has invalid business timezone");
        }
    }

    private LocalTime resetTime(CheckinSite site) {
        try {
            return LocalTime.parse(site.getDayResetAt());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Check-in site has invalid day reset time");
        }
    }

    /** 与 CheckinOwnerPolicy 同口径的业务日：站点时区内本地时刻早于 dayResetAt 归前一日。 */
    private LocalDate businessDate(CheckinSite site, LocalDateTime utc) {
        ZonedDateTime local = utc.toInstant(ZoneOffset.UTC).atZone(zone(site));
        return local.toLocalTime().isBefore(resetTime(site))
                ? local.toLocalDate().minusDays(1)
                : local.toLocalDate();
    }

    private LocalDateTime windowStartUtc(CheckinSite site, LocalDate from) {
        return LocalDateTime.ofInstant(businessStart(site, from), ZoneOffset.UTC);
    }

    private LocalDateTime windowEndUtc(CheckinSite site, LocalDate to) {
        return LocalDateTime.ofInstant(businessStart(site, to.plusDays(1)), ZoneOffset.UTC);
    }

    private Instant businessStart(CheckinSite site, LocalDate date) {
        return date.atTime(resetTime(site)).atZone(zone(site)).toInstant();
    }

    private List<JobExecution> executionsInBusinessRange(LocalDate from, LocalDate to) {
        return executions.selectList(
                new QueryWrapper<JobExecution>().ge("business_date", from).le("business_date", to));
    }

    /** 总览的明确时刻口径：执行按 scheduled_at 落入 UTC 窗口（前闭后开）。 */
    private List<JobExecution> executionsInScheduledWindow(LocalDateTime from, LocalDateTime to) {
        return executions.selectList(
                new QueryWrapper<JobExecution>().ge("scheduled_for", from).lt("scheduled_for", to));
    }

    private List<CheckinDailyResult> dailyResultsOf(long siteId, LocalDate from, LocalDate to) {
        return dailyResults.selectList(new QueryWrapper<CheckinDailyResult>()
                .eq("site_id", siteId)
                .ge("business_date", from)
                .le("business_date", to));
    }

    /** 总览的明确时刻口径：日成果按 verified_at 落入 UTC 窗口（前闭后开）。 */
    private List<CheckinDailyResult> dailyResultsInVerifiedWindow(LocalDateTime from, LocalDateTime to) {
        return dailyResults.selectList(new QueryWrapper<CheckinDailyResult>()
                .isNotNull("verified_at")
                .ge("verified_at", from)
                .lt("verified_at", to));
    }

    /** 执行归属只看快照（口径 C2）：当前绑定/启停变更不重写历史统计。 */
    private boolean belongsToSite(JobExecution execution, long siteId) {
        String snapshot = execution.getSnapshotJson();
        if (snapshot == null || snapshot.isBlank()) {
            return false;
        }
        try {
            JsonNode node = json.readTree(snapshot);
            return Long.toString(siteId).equals(node.path("siteId").asString(""));
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private ExecutionStats executionStats(List<JobExecution> rows) {
        long total = 0;
        long succeeded = 0;
        long failed = 0;
        long timedOut = 0;
        long cancelled = 0;
        long skipped = 0;
        long waitingAuth = 0;
        long running = 0;
        long scheduled = 0;
        long retryWait = 0;
        long blocked = 0;
        long unknown = 0;
        for (JobExecution row : rows) {
            total++;
            ExecutionState state;
            try {
                state = ExecutionState.valueOf(row.getState());
            } catch (RuntimeException ex) {
                unknown++;
                continue;
            }
            switch (state) {
                case SUCCEEDED -> succeeded++;
                case FAILED -> failed++;
                case TIMED_OUT -> timedOut++;
                case CANCELLED -> cancelled++;
                case SKIPPED -> skipped++;
                case WAITING_AUTH -> waitingAuth++;
                case RUNNING -> running++;
                case SCHEDULED, READY -> scheduled++;
                case RETRY_WAIT -> retryWait++;
                case BLOCKED -> blocked++;
                case UNKNOWN -> unknown++;
            }
        }
        long denominator = succeeded + failed + timedOut + cancelled + skipped;
        Double successRate = denominator == 0 ? null : (double) succeeded / (double) denominator;
        return new ExecutionStats(
                total,
                succeeded,
                failed,
                timedOut,
                cancelled,
                skipped,
                waitingAuth,
                running,
                scheduled,
                retryWait,
                blocked,
                unknown,
                successRate);
    }

    private DailyResultStats dailyResultStats(List<CheckinDailyResult> rows) {
        long verifiedSuccess = 0;
        long verifiedAlreadyDone = 0;
        long rewardProvidedRows = 0;
        Set<Long> verifiedAccounts = new LinkedHashSet<>();
        Set<String> coveredPairs = new LinkedHashSet<>();
        for (CheckinDailyResult row : rows) {
            if ("VERIFIED_SUCCESS".equals(row.getStatus())) {
                verifiedSuccess++;
            } else if ("VERIFIED_ALREADY_DONE".equals(row.getStatus())) {
                verifiedAlreadyDone++;
            }
            if (row.getRewardSummaryJson() != null
                    && !row.getRewardSummaryJson().isBlank()) {
                rewardProvidedRows++;
            }
            verifiedAccounts.add(row.getAccountId());
            coveredPairs.add(pair(row.getAccountId(), row.getBusinessDate()));
        }
        return new DailyResultStats(
                rows.size(),
                verifiedSuccess,
                verifiedAlreadyDone,
                coveredPairs.size(),
                verifiedAccounts.size(),
                rewardProvidedRows);
    }

    private Set<String> pairsOf(List<CheckinDailyResult> rows) {
        return rows.stream()
                .map(row -> pair(row.getAccountId(), row.getBusinessDate()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** 总览的覆盖对：以 verified_at 时刻映射视图时区日期，与计划窗口同口径。 */
    private Set<String> viewPairsOf(List<CheckinDailyResult> rows, ZoneId viewZone) {
        Set<String> pairs = new LinkedHashSet<>();
        for (CheckinDailyResult row : rows) {
            if (row.getVerifiedAt() == null) {
                continue;
            }
            LocalDate date = row.getVerifiedAt()
                    .toInstant(ZoneOffset.UTC)
                    .atZone(viewZone)
                    .toLocalDate();
            pairs.add(pair(row.getAccountId(), date));
        }
        return pairs;
    }

    /** 覆盖不完整（FIXED_DELAY/DEPENDENCY/日历不可读/迭代截断）时分子分母都不全，比例不保证任何界，
     * 因此 coverageRate 一律置 null；实证计数如实保留。expected 为 0 同样是未计算而非 0%。 */
    private CoverageStats coverageStats(Set<String> expectedPairs, Set<String> coveredPairs, boolean complete) {
        Set<String> inPlan = new HashSet<>(coveredPairs);
        inPlan.retainAll(expectedPairs);
        Set<String> extra = new HashSet<>(coveredPairs);
        extra.removeAll(expectedPairs);
        long expected = expectedPairs.size();
        Double rate = (!complete || expected == 0) ? null : (double) inPlan.size() / (double) expected;
        return new CoverageStats(expected, inPlan.size(), extra.size(), rate, complete);
    }

    /** 计划机会对集（口径 C3/C4/C5）：CRON/FIXED_RATE/DAILY_WINDOW/ONCE 用真实调度器逐次推演并过日历；
     * FIXED_DELAY/DEPENDENCY 无法精确重建历史计划日，只以实证执行补集并把 coverageComplete 置 false。
     * fireDate/executionDate 决定"时刻→日期"的映射：单站点视图用站点业务日（含日重置口径），
     * 总览用视图时区日期，保证覆盖对两侧同口径。 */
    private Cohort cohort(
            CheckinSite site,
            LocalDateTime windowStart,
            LocalDateTime windowEnd,
            List<JobExecution> executions,
            Function<LocalDateTime, LocalDate> fireDate,
            Function<JobExecution, LocalDate> executionDate) {
        Set<String> pairs = new LinkedHashSet<>();
        boolean complete = true;
        List<CheckinAccount> siteAccounts =
                accounts.selectList(new QueryWrapper<CheckinAccount>().eq("site_id", site.getId()));
        List<CheckinAccount> bound = new ArrayList<>();
        for (CheckinAccount account : siteAccounts) {
            if (account.getArchivedAt() != null) {
                // E1：解绑时刻在窗口内或之后 → 该账号窗口内的计划对已从分母消失，不可重建。
                if (!account.getArchivedAt().isBefore(windowStart)) {
                    complete = false;
                }
                continue;
            }
            if (!Boolean.TRUE.equals(account.getEnabled()) || account.getJobDefinitionId() == null) {
                // E1：停用/未绑定没有时刻证据，无法证明窗口内状态未变化。
                complete = false;
                continue;
            }
            bound.add(account);
        }
        for (CheckinAccount account : bound) {
            JobDefinition definition = definitions.selectById(account.getJobDefinitionId());
            if (definition == null || !definitionStable(definition, windowStart)) {
                // E2：定义状态证据缺失（DRAFT/PAUSED 无状态时刻）。
                complete = false;
            }
            List<JobTrigger> rows = triggers.selectList(
                    new QueryWrapper<JobTrigger>().eq("definition_id", account.getJobDefinitionId()));
            for (JobTrigger trigger : rows) {
                if (!triggerStable(trigger, windowStart)) {
                    // E3：PAUSED/COMPLETED 无状态时刻；ARCHIVED 时刻在窗口内或之后。
                    complete = false;
                }
                if (!"ACTIVE".equals(trigger.getStatus())) {
                    // ARCHIVED 早于窗口起点的触发器窗口内无计划；其余非 ACTIVE 状态不参与重建。
                    continue;
                }
                if (revisionDetected(account.getJobDefinitionId(), trigger, executions)) {
                    // E4：改版证伪——窗口内执行冻结版本与当前不一致，当前态重建必然失真。
                    complete = false;
                }
                if (PRECISE_TRIGGER_TYPES.contains(trigger.getType())) {
                    complete &= precisePlannedFires(
                            account.getId(),
                            bindingStart(account, trigger),
                            trigger,
                            windowStart,
                            windowEnd,
                            pairs,
                            fireDate);
                } else {
                    complete = false;
                    empiricalPlannedDays(
                            account.getJobDefinitionId(), account.getId(), executions, pairs, executionDate);
                }
            }
        }
        return new Cohort(pairs, bound, complete);
    }

    /** E2：ACTIVE 为当前态读数；ARCHIVED 需归档时刻早于窗口起点，其余状态无时刻证据。 */
    private boolean definitionStable(JobDefinition definition, LocalDateTime windowStart) {
        if ("ACTIVE".equals(definition.getStatus())) {
            return true;
        }
        return "ARCHIVED".equals(definition.getStatus())
                && definition.getArchivedAt() != null
                && definition.getArchivedAt().isBefore(windowStart);
    }

    /** E3：ACTIVE 为当前态读数；ARCHIVED 需归档时刻早于窗口起点，其余状态无时刻证据。 */
    private boolean triggerStable(JobTrigger trigger, LocalDateTime windowStart) {
        if ("ACTIVE".equals(trigger.getStatus())) {
            return true;
        }
        return "ARCHIVED".equals(trigger.getStatus())
                && trigger.getArchivedAt() != null
                && trigger.getArchivedAt().isBefore(windowStart);
    }

    /** E4：窗口内任一执行冻结的 schedule/calendar 版本与当前触发器不一致 → 当前配置并非该执行
     * 时刻的配置，当前态重建必然失真。执行未冻结版本列时无证据可用（保守边界见类注释）。 */
    private boolean revisionDetected(Long definitionId, JobTrigger trigger, List<JobExecution> window) {
        for (JobExecution execution : window) {
            if (!definitionId.equals(execution.getDefinitionId())
                    || !trigger.getId().equals(execution.getTriggerId())) {
                continue;
            }
            if (execution.getScheduleVersion() != null
                    && !execution.getScheduleVersion().equals(trigger.getScheduleVersion())) {
                return true;
            }
            if (execution.getCalendarVersion() != null
                    && !execution.getCalendarVersion().equals(trigger.getCalendarVersion())) {
                return true;
            }
        }
        return false;
    }

    /** 计划点火的有效起点：绑定与触发器创建时刻（不可变证据）的较晚者，更早时刻不伪造机会。 */
    private LocalDateTime bindingStart(CheckinAccount account, JobTrigger trigger) {
        if (account.getCreateTime() == null) {
            return trigger.getCreateTime();
        }
        if (trigger.getCreateTime() == null) {
            return account.getCreateTime();
        }
        return account.getCreateTime().isAfter(trigger.getCreateTime())
                ? account.getCreateTime()
                : trigger.getCreateTime();
    }

    /** 逐次推演单触发器的计划点火；返回该触发器的计划集是否完整。
     * evidenceStart 之前的点火按绑定/触发器创建时刻裁剪：创建前不存在计划机会，不伪造。 */
    private boolean precisePlannedFires(
            long accountId,
            LocalDateTime evidenceStart,
            JobTrigger trigger,
            LocalDateTime windowStart,
            LocalDateTime windowEnd,
            Set<String> pairs,
            Function<LocalDateTime, LocalDate> fireDate) {
        LocalDateTime cursor = windowStart.minusSeconds(1);
        for (int fires = 0; fires < MAX_FIRES_PER_TRIGGER; fires++) {
            LocalDateTime fire;
            try {
                fire = schedules.next(trigger, cursor);
            } catch (RuntimeException ex) {
                // 触发器/日历配置损坏时无法给出可信计划集：置不完整并停止推演，不伪造。
                return false;
            }
            if (fire == null || !fire.isBefore(windowEnd)) {
                return true;
            }
            cursor = fire;
            if (evidenceStart != null && fire.isBefore(evidenceStart)) {
                continue;
            }
            Boolean allowed = calendarAllows(trigger.getCalendarId(), fire);
            if (allowed == null) {
                return false;
            }
            if (!allowed) {
                continue;
            }
            pairs.add(pair(accountId, fireDate.apply(fire)));
        }
        // 迭代截断（高频触发器超出上限）：只保留已推演部分并标记不完整。
        return false;
    }

    /** 日历闸门：null 日历直接放行；不可读返回 null 由调用方标记不完整，不伪造计划。 */
    private Boolean calendarAllows(Long calendarId, LocalDateTime fire) {
        if (calendarId == null) {
            return Boolean.TRUE;
        }
        try {
            return schedules.allowed(calendarId, fire);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** FIXED_DELAY/DEPENDENCY 的实证计划日：以已落执行的时刻映射补集（单站点=业务日列，总览=视图时区日期）。 */
    private void empiricalPlannedDays(
            Long definitionId,
            long accountId,
            List<JobExecution> executions,
            Set<String> pairs,
            Function<JobExecution, LocalDate> executionDate) {
        for (JobExecution execution : executions) {
            if (definitionId.equals(execution.getDefinitionId())) {
                LocalDate date = executionDate.apply(execution);
                if (date != null) {
                    pairs.add(pair(accountId, date));
                }
            }
        }
    }

    /** 连击按账号逐一计算（口径 C4）：多账号日期并集会拼出不存在的账号连击，禁止站点级聚合。
     * businessDate 用于把绑定创建时刻映射成业务日下限：计划连击走到绑定起点即为完整计数，
     * 不因绑定晚于回看下限而误报 truncated。 */
    private StreakStats streaks(
            List<CheckinDailyResult> daily,
            Cohort cohort,
            LocalDate today,
            Function<LocalDateTime, LocalDate> businessDate) {
        Map<Long, Set<LocalDate>> resultsByAccount = new LinkedHashMap<>();
        for (CheckinDailyResult row : daily) {
            resultsByAccount
                    .computeIfAbsent(row.getAccountId(), id -> new LinkedHashSet<>())
                    .add(row.getBusinessDate());
        }
        List<AccountStreak> accounts = new ArrayList<>();
        LocalDate hardLower = today.minusDays(LOOKBACK_DAYS - 1L);
        for (CheckinAccount member : cohort.members()) {
            Set<LocalDate> results = resultsByAccount.getOrDefault(member.getId(), Set.of());
            Set<LocalDate> planned = plannedDatesOf(cohort.pairs(), member.getId());
            LocalDate floor = hardLower;
            if (member.getCreateTime() != null
                    && !member.getCreateTime().toLocalDate().isBefore(hardLower)) {
                floor = businessDate.apply(member.getCreateTime());
            }
            StreakCount calendar = calendarStreak(results, today);
            StreakCount plannedCount = plannedStreak(planned, results, today, floor);
            accounts.add(new AccountStreak(
                    Long.toString(member.getId()),
                    calendar.days(),
                    plannedCount.days(),
                    calendar.truncated() || plannedCount.truncated()));
        }
        return new StreakStats(accounts, Instant.now().toString(), LOOKBACK_DAYS);
    }

    private Set<LocalDate> plannedDatesOf(Set<String> pairs, long accountId) {
        String prefix = accountId + "|";
        return pairs.stream()
                .filter(pair -> pair.startsWith(prefix))
                .map(pair -> LocalDate.parse(pair.substring(prefix.length())))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /** 日结果连击：连续已验证日；asOf 当日已验证才计入，首个缺口即中断；触及回看下限时 truncated。 */
    private StreakCount calendarStreak(Set<LocalDate> results, LocalDate today) {
        LocalDate lower = today.minusDays(LOOKBACK_DAYS - 1L);
        LocalDate cursor = results.contains(today) ? today : today.minusDays(1);
        long days = 0;
        while (!cursor.isBefore(lower) && results.contains(cursor)) {
            days++;
            cursor = cursor.minusDays(1);
        }
        return new StreakCount(days, days > 0 && cursor.isBefore(lower));
    }

    /** 计划连击：连续"计划且已验证"的机会日，从 asOf 前一日倒推（当日一律待定）；
     * 非计划日（日历排除、绑定前）透明跳过不中断，计划而未完成日中断——绝不把 0 签到的计划日计入连击。
     * floor=绑定起点业务日：走到 floor 即完整计数，不误报 truncated；回看硬下限仍如实标记。 */
    private StreakCount plannedStreak(
            Set<LocalDate> planned, Set<LocalDate> results, LocalDate today, LocalDate floor) {
        LocalDate hardLower = today.minusDays(LOOKBACK_DAYS - 1L);
        LocalDate lower = floor.isAfter(hardLower) ? floor : hardLower;
        LocalDate cursor = today.minusDays(1);
        long days = 0;
        while (!cursor.isBefore(lower)) {
            if (!planned.contains(cursor)) {
                cursor = cursor.minusDays(1);
                continue;
            }
            if (!results.contains(cursor)) {
                break;
            }
            days++;
            cursor = cursor.minusDays(1);
        }
        return new StreakCount(days, days > 0 && cursor.isBefore(hardLower));
    }

    private String pair(long accountId, LocalDate businessDate) {
        return accountId + "|" + businessDate;
    }

    private record Cohort(Set<String> pairs, List<CheckinAccount> members, boolean complete) {}

    private record StreakCount(long days, boolean truncated) {}
}
