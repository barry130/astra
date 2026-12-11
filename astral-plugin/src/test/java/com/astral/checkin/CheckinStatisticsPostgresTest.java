package com.astral.checkin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.auth.security.PermissionChecker;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResult;
import com.astral.checkin.CheckinExecutionPersistence.CheckinDailyResultMapper;
import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinAccountMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.exception.BusinessException;
import com.astral.common.util.SqlIdentifiers;
import com.astral.dao.entity.JobCalendar;
import com.astral.dao.entity.JobCalendarDate;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.mapper.JobAuditEventMapper;
import com.astral.dao.mapper.JobCalendarDateMapper;
import com.astral.dao.mapper.JobCalendarMapper;
import com.astral.dao.mapper.JobCommandReceiptMapper;
import com.astral.dao.mapper.JobDefinitionMapper;
import com.astral.dao.mapper.JobDependencySubscriptionMapper;
import com.astral.dao.mapper.JobExecutionMapper;
import com.astral.dao.mapper.JobTriggerMapper;
import com.astral.dao.mapper.SysConfigMapper;
import com.astral.job.api.JobHandler;
import com.astral.job.api.JobHandlerRegistry;
import com.astral.job.api.JobResult;
import com.astral.job.audit.JobAuditService;
import com.astral.job.config.JobSettingsService;
import com.astral.job.definition.JobDefinitionService;
import com.astral.job.schedule.JobScheduleService;
import com.astral.plugin.api.PluginRegistry;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Real-PostgreSQL regression for the check-in statistics read model: snapshot attribution,
 * ExecutionState counting, business-date derivation, calendar-denied planned cohorts,
 * FIXED_DELAY empirical coverage with completeness=false, range validation, cross-site overview
 * under a view timezone, reward-provided-row counting (never summed), streaks, the plugin gate,
 * cohort evidence rules (late-binding clipping; unbind/disable/archive/pause/revision →
 * coverageComplete=false with rate=null), the ledger-gated hard rule (immutable coverage ledger
 * absent → coverageComplete=false with rate=null on ALL windows, current day included — E1~E4 only
 * falsify, never prove; the elapsed part of today is history too), and the dense per-day matrix
 * endpoint whose covered judgment depends only on daily_result rows.
 */
@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class CheckinStatisticsPostgresTest {
    private Fixture fixture;

    @BeforeEach
    void setUp() {
        fixture = new Fixture();
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    @Test
    void todayAttributesBySnapshotAndCountsStatesCoverageAndStreaks() {
        long siteId = fixture.site("stats-a");
        long accountId = fixture.account(siteId, "acct-a");
        long definitionId = fixture.definitionOf(accountId);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-a-1");
        fixture.activate(definitionId);
        long triggerId = fixture.triggerIdOf(definitionId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(accountId, definitionId, today.atTime(12, 0));
        fixture.execution(definitionId, triggerId, "SUCCEEDED", today, siteId, accountId, "stat-a-s");
        fixture.execution(definitionId, triggerId, "FAILED", today, siteId, accountId, "stat-a-f");
        fixture.execution(definitionId, triggerId, "CANCELLED", today, siteId, accountId, "stat-a-c");
        fixture.execution(definitionId, triggerId, "SKIPPED", today, siteId, accountId, "stat-a-k");
        fixture.execution(definitionId, triggerId, "WAITING_AUTH", today, siteId, accountId, "stat-a-w");
        // 今日错误累计回归：昨日行留在回看窗口里，today 执行态不得把它累计进来。
        fixture.execution(definitionId, triggerId, "SUCCEEDED", today.minusDays(1), siteId, accountId, "stat-a-y");
        // Snapshot carries a different site: current binding filters must not pull it in (C2).
        fixture.execution(definitionId, triggerId, "SUCCEEDED", today, siteId + 1, accountId, "stat-a-x");
        fixture.dailyResult(siteId, accountId, today, "VERIFIED_SUCCESS", "{\"points\":10}");

        var stats = fixture.statistics.today(siteId);
        assertThat(stats.businessDate()).isEqualTo(today);
        assertThat(stats.executions().total()).isEqualTo(5);
        assertThat(stats.executions().succeeded()).isEqualTo(1);
        assertThat(stats.executions().failed()).isEqualTo(1);
        assertThat(stats.executions().cancelled()).isEqualTo(1);
        assertThat(stats.executions().skipped()).isEqualTo(1);
        assertThat(stats.executions().waitingAuth()).isEqualTo(1);
        // 分母 = terminal 五态（成功+失败+超时+取消+跳过）：1/(1+1+0+1+1)=0.25。
        assertThat(stats.executions().successRate()).isEqualTo(0.25);
        assertThat(stats.dailyResults().total()).isEqualTo(1);
        assertThat(stats.dailyResults().verifiedSuccess()).isEqualTo(1);
        assertThat(stats.dailyResults().rewardProvidedRows()).isEqualTo(1);
        // 触发器/绑定创建晚于今日计划时刻（09:00）：按 create_time 裁剪，今日不伪造计划机会；
        // 手工成果行如实落在计划外（extra）；expected=0 时 rate=null 而非 0（C5）。
        assertThat(stats.coverage().expectedAccountDays()).isZero();
        assertThat(stats.coverage().coveredAccountDays()).isZero();
        assertThat(stats.coverage().extraCoveredAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coverageRate()).isNull();
        // 账本缺失硬边界：当日已过去时段同样是历史，当前 ACTIVE 不能证明日内未暂停/改版 → 恒 false。
        assertThat(stats.coverage().coverageComplete()).isFalse();
        assertThat(stats.streaks().accounts()).hasSize(1);
        var accountStreak = stats.streaks().accounts().get(0);
        assertThat(accountStreak.accountId()).isEqualTo(Long.toString(accountId));
        assertThat(accountStreak.calendarStreak()).isEqualTo(1);
        // 窗口内无计划日（裁剪后），计划连击如实为 0；回看下限不受绑定早晚影响，不误报 truncated。
        assertThat(accountStreak.plannedStreak()).isZero();
        assertThat(accountStreak.truncated()).isFalse();
    }

    @Test
    void calendarDenyRemovesPlannedOpportunityWithoutFabricatingCoverage() {
        long siteId = fixture.site("stats-b");
        long accountId = fixture.account(siteId, "acct-b");
        long definitionId = fixture.definitionOf(accountId);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-b-1");
        fixture.activate(definitionId);
        // 绑定/触发器回拨到窗口前：单测只剩"日历排除"这一个变量，避免被 create_time 裁剪掩盖。
        fixture.backdateBinding(
                accountId,
                definitionId,
                LocalDate.now(ZoneOffset.UTC).minusDays(10).atTime(12, 0));
        fixture.denyCalendar(definitionId, LocalDate.now(ZoneOffset.UTC));

        var stats = fixture.statistics.today(siteId);
        assertThat(stats.coverage().expectedAccountDays()).isZero();
        assertThat(stats.coverage().coveredAccountDays()).isZero();
        assertThat(stats.coverage().extraCoveredAccountDays()).isZero();
        // No expected opportunities means no computable rate: null, never 0 (C5).
        assertThat(stats.coverage().coverageRate()).isNull();
        // 账本缺失硬边界：所有窗口恒 false（日历排除只是计划推演的一部分，不构成完整性证据）。
        assertThat(stats.coverage().coverageComplete()).isFalse();
        // 计划被日历全排除时不伪造连击：按账号如实为 0。
        assertThat(stats.streaks().accounts()).hasSize(1);
        assertThat(stats.streaks().accounts().get(0).calendarStreak()).isZero();
        assertThat(stats.streaks().accounts().get(0).plannedStreak()).isZero();
        assertThat(stats.streaks().accounts().get(0).truncated()).isFalse();
    }

    @Test
    void fixedDelayCohortIsEmpiricalAndIncomplete() {
        long siteId = fixture.site("stats-c");
        long accountId = fixture.account(siteId, "acct-c");
        long definitionId = fixture.definitionOf(accountId);
        Map<String, Object> trigger = new LinkedHashMap<>();
        trigger.put("name", "fd");
        trigger.put("type", "FIXED_DELAY");
        trigger.put("intervalSeconds", 3600);
        trigger.put("timezone", "UTC");
        fixture.saveTrigger(siteId, trigger);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-c-1");
        fixture.activate(definitionId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.execution(
                definitionId, fixture.triggerIdOf(definitionId), "SUCCEEDED", today, siteId, accountId, "stat-c-s");
        fixture.dailyResult(siteId, accountId, today, "VERIFIED_SUCCESS", null);

        var stats = fixture.statistics.summary(siteId, today.minusDays(2), today);
        // FIXED_DELAY history cannot be rebuilt from the plan: complete=false, empirical pairs only (C3/C4).
        assertThat(stats.coverage().coverageComplete()).isFalse();
        assertThat(stats.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coveredAccountDays()).isEqualTo(1);
        // 覆盖不完整时分子分母都不全，比例不保证任何界：比率置 null，只保留实证计数。
        assertThat(stats.coverage().coverageRate()).isNull();
    }

    @Test
    void summaryValidatesRangeAndListsExtraCoveredPairs() {
        long siteId = fixture.site("stats-d");
        long plannedAccount = fixture.account(siteId, "acct-ok");
        long plannedDefinition = fixture.definitionOf(plannedAccount);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, plannedAccount, plannedDefinition, "stat-d-1");
        fixture.activate(plannedDefinition);
        // This account keeps its trigger PAUSED: its daily pair is covered but never planned (C5 extra);
        // PAUSED has no immutable timing → coverageComplete=false with rate=null (E3).
        long extraAccount = fixture.account(siteId, "acct-extra");
        long extraDefinition = fixture.definitionOf(extraAccount);
        fixture.applyTemplate(siteId, extraAccount, extraDefinition, "stat-d-2");
        fixture.activateDefinition(extraDefinition);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(
                plannedAccount, plannedDefinition, today.minusDays(10).atTime(12, 0));
        fixture.backdateBinding(
                extraAccount, extraDefinition, today.minusDays(10).atTime(12, 0));
        fixture.dailyResult(siteId, plannedAccount, today, "VERIFIED_SUCCESS", null);
        fixture.dailyResult(siteId, extraAccount, today, "VERIFIED_ALREADY_DONE", null);

        assertThatThrownBy(() -> fixture.statistics.summary(siteId, today.plusDays(1), today))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixture.statistics.summary(siteId, today.minusDays(400), today))
                .isInstanceOf(IllegalArgumentException.class);

        var stats = fixture.statistics.summary(siteId, today, today);
        assertThat(stats.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coveredAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().extraCoveredAccountDays()).isEqualTo(1);
        // 停用触发器缺状态时刻证据：完整度 false，比率一律 null（分子分母都不全，不保证界）。
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
        assertThat(stats.dailyResults().verifiedAlreadyDone()).isEqualTo(1);
        assertThat(stats.dailyResults().rewardProvidedRows()).isZero();
    }

    @Test
    void overviewUsesMomentWindowsAcrossTimezones() {
        // 窗口 = 视图时区 UTC 的 D-1 整天（前闭后开）；数据刻意落在跨午夜边界两侧。
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        long siteA = fixture.site("stats-e-a");
        long accountA = fixture.account(siteA, "acct-ea");
        long definitionA = fixture.definitionOf(accountA);
        fixture.saveDailyTrigger(siteA);
        fixture.applyTemplate(siteA, accountA, definitionA, "stat-e-1");
        fixture.activate(definitionA);
        fixture.backdateBinding(accountA, definitionA, day.minusDays(2).atTime(12, 0));
        long siteB = fixture.site("stats-e-b", "Asia/Shanghai");
        long accountB = fixture.account(siteB, "acct-eb");
        long definitionB = fixture.definitionOf(accountB);
        fixture.saveDailyTrigger(siteB);
        fixture.applyTemplate(siteB, accountB, definitionB, "stat-e-2");
        fixture.activate(definitionB);
        fixture.backdateBinding(accountB, definitionB, day.minusDays(2).atTime(12, 0));
        long siteC = fixture.site("stats-e-c", "America/Los_Angeles");
        long accountC = fixture.account(siteC, "acct-ec");
        long definitionC = fixture.definitionOf(accountC);
        fixture.saveDailyTrigger(siteC);
        fixture.applyTemplate(siteC, accountC, definitionC, "stat-e-3");
        fixture.activate(definitionC);
        fixture.backdateBinding(accountC, definitionC, day.minusDays(2).atTime(12, 0));
        // 上海：D-1 20:00Z 落在 UTC 窗口内，但按站点业务日列是次日——旧 business_date 过滤会漏掉。
        fixture.executionScheduled(
                definitionB,
                fixture.triggerIdOf(definitionB),
                "SUCCEEDED",
                siteB,
                accountB,
                "ov-b",
                day.atTime(20, 0),
                day.plusDays(1));
        fixture.dailyResultVerified(siteB, accountB, day.plusDays(1), "VERIFIED_SUCCESS", null, day.atTime(20, 0));
        // 洛杉矾：D 02:00Z 在 UTC 窗口外，但按站点业务日列是 D-1——旧 business_date 过滤会错算进来。
        fixture.executionScheduled(
                definitionC,
                fixture.triggerIdOf(definitionC),
                "SUCCEEDED",
                siteC,
                accountC,
                "ov-c",
                day.plusDays(1).atTime(2, 0),
                day);
        fixture.dailyResultVerified(
                siteC, accountC, day, "VERIFIED_SUCCESS", null, day.plusDays(1).atTime(2, 0));
        // UTC 站点：窗口内的常规对照。
        fixture.executionScheduled(
                definitionA,
                fixture.triggerIdOf(definitionA),
                "SUCCEEDED",
                siteA,
                accountA,
                "ov-a",
                day.atTime(9, 0),
                day);
        fixture.dailyResultVerified(siteA, accountA, day, "VERIFIED_SUCCESS", null, day.atTime(9, 0));

        var stats = fixture.statistics.overview(day, day, "UTC");
        assertThat(stats.viewTimezone()).isEqualTo("UTC");
        assertThat(stats.sites()).hasSize(3);
        assertThat(stats.executions().total()).isEqualTo(2);
        assertThat(stats.executions().succeeded()).isEqualTo(2);
        assertThat(stats.dailyResults().total()).isEqualTo(2);
        assertThat(stats.coverage().expectedAccountDays()).isEqualTo(3);
        assertThat(stats.coverage().coveredAccountDays()).isEqualTo(2);
        assertThat(stats.coverage().extraCoveredAccountDays()).isZero();
        // D-1 是历史窗口：缺不可变覆盖账本 → 恒 false + rate=null（E1~E4 只证伪不证明）。
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
        var rollupB = stats.sites().stream()
                .filter(rollup -> rollup.siteId().equals(Long.toString(siteB)))
                .findFirst()
                .orElseThrow();
        // 旧口径（business_date 原始过滤）此处为 0：时刻窗口按 scheduled_for 纠偏。
        assertThat(rollupB.executions().total()).isEqualTo(1);
        assertThat(rollupB.coverage().coveredAccountDays()).isEqualTo(1);
        assertThat(rollupB.coverage().coverageRate()).isNull();
        var rollupC = stats.sites().stream()
                .filter(rollup -> rollup.siteId().equals(Long.toString(siteC)))
                .findFirst()
                .orElseThrow();
        // 旧口径此处为 1：窗口外执行不得计入。
        assertThat(rollupC.executions().total()).isZero();
        assertThat(rollupC.coverage().coveredAccountDays()).isZero();
        assertThat(rollupC.coverage().coverageRate()).isNull();
        assertThatThrownBy(() -> fixture.statistics.overview(day, day, "Not/AZone"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void perAccountStreaksAvoidUnionFabricationAndHonorCalendarExclusion() {
        long siteId = fixture.site("stats-g");
        long accountA = fixture.account(siteId, "acct-ga");
        long definitionA = fixture.definitionOf(accountA);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountA, definitionA, "stat-g-1");
        fixture.activate(definitionA);
        long accountB = fixture.account(siteId, "acct-gb");
        long definitionB = fixture.definitionOf(accountB);
        fixture.applyTemplate(siteId, accountB, definitionB, "stat-g-2");
        fixture.activate(definitionB);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        // 绑定/触发器回拨到计划日之前：单测连击语义本身（否则 create_time 裁剪会吃掉全部计划日）。
        fixture.backdateBinding(accountA, definitionA, today.minusDays(10).atTime(12, 0));
        fixture.backdateBinding(accountB, definitionB, today.minusDays(10).atTime(12, 0));
        // B：昨日/前昨日有成果，中间日被日历 DENY——排除日透明跳过，计划连击跨排除日仍为 2。
        fixture.denyCalendar(definitionB, today.minusDays(2));
        fixture.dailyResult(siteId, accountB, today.minusDays(1), "VERIFIED_SUCCESS", null);
        fixture.dailyResult(siteId, accountB, today.minusDays(3), "VERIFIED_SUCCESS", null);
        // A：只有今天有成果——账号并集会拼出 2 天的假站点连击，按账号必须各自如实。
        fixture.dailyResult(siteId, accountA, today, "VERIFIED_SUCCESS", null);

        var stats = fixture.statistics.today(siteId);
        assertThat(stats.streaks().accounts()).hasSize(2);
        var streakA = stats.streaks().accounts().stream()
                .filter(streak -> streak.accountId().equals(Long.toString(accountA)))
                .findFirst()
                .orElseThrow();
        var streakB = stats.streaks().accounts().stream()
                .filter(streak -> streak.accountId().equals(Long.toString(accountB)))
                .findFirst()
                .orElseThrow();
        // A：今天已验证→日连击 1；昨日计划而未完成→计划连击 0（asOf 当日待定不计）。
        assertThat(streakA.calendarStreak()).isEqualTo(1);
        assertThat(streakA.plannedStreak()).isZero();
        assertThat(streakA.truncated()).isFalse();
        // B：今日无行从昨日倒推→日连击 1；计划连击=昨日(1)+排除日透明+前昨日(2)。
        assertThat(streakB.calendarStreak()).isEqualTo(1);
        assertThat(streakB.plannedStreak()).isEqualTo(2);
        assertThat(streakB.truncated()).isFalse();
    }

    @Test
    void lateBindingClipsPreCreationFiresInsteadOfFabricatingExpected() {
        long siteId = fixture.site("stats-h");
        long accountId = fixture.account(siteId, "acct-h");
        long definitionId = fixture.definitionOf(accountId);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-h-1");
        fixture.activate(definitionId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(accountId, definitionId, today.atTime(12, 0));
        fixture.dailyResult(siteId, accountId, today, "VERIFIED_SUCCESS", null);

        // 绑定/触发器创建于窗口内：窗口内更早的计划时刻按 create_time 裁剪，不伪造 expected；
        // 账本缺失硬边界：E1~E4 只证伪，任何窗口（含当日）恒 false + rate=null。
        var stats = fixture.statistics.summary(siteId, today.minusDays(3), today);
        assertThat(stats.coverage().expectedAccountDays()).isZero();
        assertThat(stats.coverage().coveredAccountDays()).isZero();
        assertThat(stats.coverage().extraCoveredAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
        // 对照：同一夹具只查当日窗口——口径一致恒 false（不存在"当日可证 true"分支）。
        var live = fixture.statistics.summary(siteId, today, today);
        assertThat(live.coverage().expectedAccountDays()).isZero();
        assertThat(live.coverage().extraCoveredAccountDays()).isEqualTo(1);
        assertThat(live.coverage().coverageRate()).isNull();
        assertThat(live.coverage().coverageComplete()).isFalse();
    }

    @Test
    void unbindInsideWindowForcesIncompleteCoverageWithNullRate() {
        long siteId = fixture.site("stats-i");
        long accountId = fixture.account(siteId, "acct-i");
        long definitionId = fixture.definitionOf(accountId);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-i-1");
        fixture.activate(definitionId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(accountId, definitionId, today.minusDays(10).atTime(12, 0));
        fixture.dailyResult(siteId, accountId, today, "VERIFIED_SUCCESS", null);
        fixture.archiveAccountAt(accountId, today.atStartOfDay());

        // E1 解绑：archived_at 落在窗口内 → 该账号的计划对从分母消失且不可重建，比率必须 null。
        var stats = fixture.statistics.summary(siteId, today, today);
        assertThat(stats.coverage().expectedAccountDays()).isZero();
        assertThat(stats.coverage().coveredAccountDays()).isZero();
        assertThat(stats.coverage().extraCoveredAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
    }

    @Test
    void disabledAccountWithoutTimestampForcesIncompleteCoverage() {
        long siteId = fixture.site("stats-j");
        long accountId = fixture.account(siteId, "acct-j");
        long definitionId = fixture.definitionOf(accountId);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-j-1");
        fixture.activate(definitionId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(accountId, definitionId, today.minusDays(10).atTime(12, 0));
        fixture.dailyResult(siteId, accountId, today, "VERIFIED_SUCCESS", null);
        fixture.pauseAccount(accountId);

        // E1 停用：enabled=FALSE 无时刻证据，无法证明窗口内未变化；停用账号也不进连击集合。
        var stats = fixture.statistics.summary(siteId, today, today);
        assertThat(stats.coverage().expectedAccountDays()).isZero();
        assertThat(stats.coverage().coveredAccountDays()).isZero();
        assertThat(stats.coverage().extraCoveredAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
        assertThat(fixture.statistics.today(siteId).streaks().accounts()).isEmpty();
    }

    @Test
    void archivedOrPausedTriggerForcesIncompleteCoverage() {
        long siteId = fixture.site("stats-k");
        long archivedAccount = fixture.account(siteId, "acct-ka");
        long archivedDefinition = fixture.definitionOf(archivedAccount);
        long pausedAccount = fixture.account(siteId, "acct-kb");
        long pausedDefinition = fixture.definitionOf(pausedAccount);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, archivedAccount, archivedDefinition, "stat-k-1");
        fixture.applyTemplate(siteId, pausedAccount, pausedDefinition, "stat-k-2");
        fixture.activate(archivedDefinition);
        fixture.activate(pausedDefinition);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(
                archivedAccount, archivedDefinition, today.minusDays(10).atTime(12, 0));
        fixture.backdateBinding(
                pausedAccount, pausedDefinition, today.minusDays(10).atTime(12, 0));
        fixture.dailyResult(siteId, archivedAccount, today, "VERIFIED_SUCCESS", null);
        fixture.dailyResult(siteId, pausedAccount, today, "VERIFIED_SUCCESS", null);
        fixture.archiveTrigger(archivedDefinition);
        fixture.pauseTrigger(pausedDefinition);

        // E3：ARCHIVED（删除）时刻在窗口内 / PAUSED（暂停）无时刻证据 → 分母不可重建，rate=null。
        var stats = fixture.statistics.summary(siteId, today, today);
        assertThat(stats.coverage().expectedAccountDays()).isZero();
        assertThat(stats.coverage().extraCoveredAccountDays()).isEqualTo(2);
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
    }

    @Test
    void triggerScheduleRevisionProvenByFrozenExecutionVersionForcesIncomplete() {
        long siteId = fixture.site("stats-l");
        long accountId = fixture.account(siteId, "acct-l");
        long definitionId = fixture.definitionOf(accountId);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-l-1");
        fixture.activate(definitionId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(accountId, definitionId, today.minusDays(10).atTime(12, 0));
        long triggerId = fixture.triggerIdOf(definitionId);
        fixture.executionVersioned(
                definitionId,
                triggerId,
                "SUCCEEDED",
                today,
                siteId,
                accountId,
                "stat-l-e1",
                fixture.scheduleVersionOf(definitionId));
        // 改版：schedule_version 前进；窗口内执行冻结的是旧版本 → 当前态重建必然失真（E4）。
        fixture.reviseTriggerSchedule(definitionId);

        var stats = fixture.statistics.summary(siteId, today, today);
        // 实证计数保留（尽力而为当前态读数），但完整度被证伪，比率必须 null。
        assertThat(stats.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coveredAccountDays()).isZero();
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
    }

    @Test
    void coverageCompleteIsLedgerGatedFalseOnAllWindowsWhileCountsStayFaithful() {
        long siteId = fixture.site("stats-m");
        long liveAccount = fixture.account(siteId, "acct-ma");
        long liveDefinition = fixture.definitionOf(liveAccount);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, liveAccount, liveDefinition, "stat-m-1");
        fixture.activate(liveDefinition);
        long goneAccount = fixture.account(siteId, "acct-mb");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(liveAccount, liveDefinition, today.minusDays(10).atTime(12, 0));
        LocalDate from = today.minusDays(1);
        // 解绑早于窗口起点：窗口内该账号本就无计划（E1 无害分支）——但稳定证据不构成历史正控。
        fixture.archiveAccountAt(goneAccount, today.minusDays(2).atTime(12, 0));
        fixture.dailyResult(siteId, liveAccount, from, "VERIFIED_SUCCESS", null);
        fixture.dailyResult(siteId, liveAccount, today, "VERIFIED_SUCCESS", null);

        // 账本缺失硬边界：回拨 create_time、全 ACTIVE、解绑早于窗口——稳定证据不构成正向证明，
        // 过去窗口恒 complete=false + rate=null，计数仍如实返回。
        var past = fixture.statistics.summary(siteId, from, from);
        assertThat(past.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(past.coverage().coveredAccountDays()).isEqualTo(1);
        assertThat(past.coverage().extraCoveredAccountDays()).isZero();
        assertThat(past.coverage().coverageRate()).isNull();
        assertThat(past.coverage().coverageComplete()).isFalse();

        // 当日窗口同样 false：当日已过去时段也是历史，当前 ACTIVE 不能证明日内未暂停/改版；
        // 当前时刻向未来只是计划推演，不是覆盖事实。covered 是 daily_result 事实行，如实计数。
        var live = fixture.statistics.summary(siteId, today, today);
        assertThat(live.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(live.coverage().coveredAccountDays()).isEqualTo(1);
        assertThat(live.coverage().coverageRate()).isNull();
        assertThat(live.coverage().coverageComplete()).isFalse();
    }

    @Test
    void overviewFlagsSiteArchivedInsideWindowAsIncomplete() {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(1);
        long siteA = fixture.site("stats-n-a");
        long accountA = fixture.account(siteA, "acct-na");
        long definitionA = fixture.definitionOf(accountA);
        fixture.saveDailyTrigger(siteA);
        fixture.applyTemplate(siteA, accountA, definitionA, "stat-n-1");
        fixture.activate(definitionA);
        fixture.backdateBinding(accountA, definitionA, day.minusDays(1).atTime(12, 0));
        long siteB = fixture.site("stats-n-b");
        fixture.account(siteB, "acct-nb");
        // 站点解绑落在窗口内或之后：站点整体从总览消失，分母失真不可重建（E1 站点级）。
        fixture.archiveSite(siteB);

        var stats = fixture.statistics.overview(day, day, "UTC");
        assertThat(stats.sites()).hasSize(1);
        assertThat(stats.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(stats.coverage().coverageRate()).isNull();
        assertThat(stats.coverage().coverageComplete()).isFalse();
    }

    @Test
    void dailySeriesIsDenseWithAccountCellsAndIndependentOfExecutions() {
        long siteId = fixture.site("stats-o");
        long plannedAccount = fixture.account(siteId, "acct-oa");
        long plannedDefinition = fixture.definitionOf(plannedAccount);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, plannedAccount, plannedDefinition, "stat-o-1");
        fixture.activate(plannedDefinition);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(
                plannedAccount, plannedDefinition, today.minusDays(10).atTime(12, 0));
        // 解绑账号的已验证行：矩阵单元必须如实出现（planned=false, covered=true），
        // 判定只依赖 daily_result，与 execution 存在与否无关。
        long goneAccount = fixture.account(siteId, "acct-ob");
        fixture.archiveAccountAt(goneAccount, today.minusDays(1).atTime(23, 0));
        fixture.dailyResult(siteId, plannedAccount, today.minusDays(1), "VERIFIED_SUCCESS", null);
        fixture.dailyResult(siteId, goneAccount, today.minusDays(1), "VERIFIED_ALREADY_DONE", null);

        assertThatThrownBy(() -> fixture.statistics.daily(siteId, today, today.minusDays(1)))
                .isInstanceOf(IllegalArgumentException.class);

        var stats = fixture.statistics.daily(siteId, today.minusDays(2), today);
        assertThat(stats.days()).hasSize(3);
        var yesterday = stats.days().get(1);
        assertThat(yesterday.businessDate()).isEqualTo(today.minusDays(1));
        assertThat(yesterday.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(yesterday.coverage().coveredAccountDays()).isEqualTo(1);
        assertThat(yesterday.coverage().extraCoveredAccountDays()).isEqualTo(1);
        // 账本缺失硬边界：所有天恒 false + rate=null（当日已过去时段同样是历史），计数如实。
        assertThat(yesterday.coverage().coverageRate()).isNull();
        assertThat(yesterday.coverage().coverageComplete()).isFalse();
        assertThat(yesterday.dailyResults().verifiedAlreadyDone()).isEqualTo(1);
        assertThat(yesterday.accounts()).hasSize(2);
        var plannedCell = yesterday.accounts().stream()
                .filter(cell -> cell.accountId().equals(Long.toString(plannedAccount)))
                .findFirst()
                .orElseThrow();
        assertThat(plannedCell.planned()).isTrue();
        assertThat(plannedCell.covered()).isTrue();
        assertThat(plannedCell.status()).isEqualTo("VERIFIED_SUCCESS");
        var goneCell = yesterday.accounts().stream()
                .filter(cell -> cell.accountId().equals(Long.toString(goneAccount)))
                .findFirst()
                .orElseThrow();
        assertThat(goneCell.planned()).isFalse();
        assertThat(goneCell.covered()).isTrue();
        assertThat(goneCell.status()).isEqualTo("VERIFIED_ALREADY_DONE");
        var todayRow = stats.days().get(2);
        assertThat(todayRow.businessDate()).isEqualTo(today);
        assertThat(todayRow.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(todayRow.coverage().coveredAccountDays()).isZero();
        assertThat(todayRow.coverage().coverageComplete()).isFalse();
        assertThat(todayRow.coverage().coverageRate()).isNull();
        assertThat(todayRow.accounts()).hasSize(1);
        assertThat(todayRow.accounts().get(0).planned()).isTrue();
        assertThat(todayRow.accounts().get(0).covered()).isFalse();
        assertThat(todayRow.accounts().get(0).status()).isNull();
    }

    @Test
    void dailyRowsReportFaithfulCountsWithCoverageUnprovableOnAllDays() {
        long siteId = fixture.site("stats-p");
        long accountId = fixture.account(siteId, "acct-p");
        long definitionId = fixture.definitionOf(accountId);
        fixture.saveDailyTrigger(siteId);
        fixture.applyTemplate(siteId, accountId, definitionId, "stat-p-1");
        fixture.activate(definitionId);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        fixture.backdateBinding(accountId, definitionId, today.minusDays(10).atTime(12, 0));
        fixture.dailyResult(siteId, accountId, today, "VERIFIED_SUCCESS", null);

        var stats = fixture.statistics.daily(siteId, today.minusDays(1), today);
        assertThat(stats.days()).hasSize(2);
        // 账本缺失硬边界：过去业务日恒 false + rate=null（计数仍如实）。
        var past = stats.days().get(0);
        assertThat(past.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(past.coverage().coverageComplete()).isFalse();
        assertThat(past.coverage().coverageRate()).isNull();
        // 当日行同样 false（当日已过去时段也是历史）；covered 是 daily_result 事实行，计数如实。
        var live = stats.days().get(1);
        assertThat(live.coverage().expectedAccountDays()).isEqualTo(1);
        assertThat(live.coverage().coveredAccountDays()).isEqualTo(1);
        assertThat(live.coverage().coverageComplete()).isFalse();
        assertThat(live.coverage().coverageRate()).isNull();
    }

    @Test
    void pluginGateBlocksAllStatisticsWhenDisabled() {
        long siteId = fixture.site("stats-f");
        fixture.setPluginsEnabled(false);
        assertThatThrownBy(() -> fixture.statistics.today(siteId))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("Check-in plugin unavailable");
    }

    private static final class Fixture implements AutoCloseable {
        private final String schema = SqlIdentifiers.requireSafe(
                "job_stats_" + UUID.randomUUID().toString().replace("-", ""));
        private final JdbcTemplate admin;
        private final JdbcTemplate jdbc;
        private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
        private final JsonBridge json = new JsonBridge();
        private final DataSourceTransactionManager manager;
        private final TransactionTemplate transactions;
        private final CheckinSiteMapper sites;
        private final CheckinAccountMapper accounts;
        private final CheckinDailyResultMapper dailyResults;
        private final JobExecutionMapper executions;
        private final JobCalendarMapper calendars;
        private final JobCalendarDateMapper calendarDates;
        private final PluginRegistry plugins;
        private final JobDefinitionService jobDefinitions;
        private final CheckinJobTemplateService templates;
        private final CheckinStatisticsService statistics;
        private final CheckinCoverageLedgerService coverageLedger;

        private Fixture() {
            String url = "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres";
            admin = new JdbcTemplate(new DriverManagerDataSource(url, "astral_audit", ""));
            admin.execute(String.format("CREATE SCHEMA %s", SqlIdentifiers.requireSafe(schema)));
            try {
                var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "astral_audit", "");
                jdbc = new JdbcTemplate(source);
                manager = new DataSourceTransactionManager(source);
                transactions = new TransactionTemplate(manager);
                transactions.executeWithoutResult(tx -> {
                    for (String script : List.of(
                            "V20261119001__job_checkin_tables.sql",
                            "V20261119002__job_checkin_constraints.sql",
                            "V20261120009__checkin_coverage_ledger.sql")) {
                        try {
                            jdbc.execute(Files.readString(Path.of(
                                    System.getProperty("basedir"),
                                    "..",
                                    "astral-server",
                                    "src",
                                    "main",
                                    "resources",
                                    "db",
                                    "migration",
                                    script)));
                        } catch (IOException missing) {
                            throw new IllegalStateException("Required migration fixture cannot be read", missing);
                        }
                    }
                    jdbc.execute(
                            "CREATE TABLE sys_config(id BIGINT PRIMARY KEY,config_key VARCHAR(128),config_value TEXT)");
                });
                var configuration = new MybatisConfiguration();
                configuration.setEnvironment(
                        new Environment("checkin-statistics", new SpringManagedTransactionFactory(), source));
                configuration.setMapUnderscoreToCamelCase(true);
                var ids = new AtomicLong(1_000_000);
                GlobalConfigUtils.setGlobalConfig(
                        configuration,
                        new GlobalConfig()
                                .setDbConfig(new GlobalConfig.DbConfig())
                                .setMetaObjectHandler(new MetaObjectHandler() {
                                    @Override
                                    public void insertFill(org.apache.ibatis.reflection.MetaObject row) {
                                        LocalDateTime now = jdbc.queryForObject(
                                                "SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class);
                                        if (row.getValue("id") == null) row.setValue("id", ids.incrementAndGet());
                                        if (row.hasSetter("createTime")) row.setValue("createTime", now);
                                        if (row.hasSetter("updateTime")) row.setValue("updateTime", now);
                                    }

                                    @Override
                                    public void updateFill(org.apache.ibatis.reflection.MetaObject row) {
                                        /* Statistics only read rows; updates never happen here. */
                                    }
                                }));
                configuration.addMapper(CheckinSiteMapper.class);
                configuration.addMapper(CheckinAccountMapper.class);
                configuration.addMapper(CheckinDailyResultMapper.class);
                configuration.addMapper(JobDefinitionMapper.class);
                configuration.addMapper(JobTriggerMapper.class);
                configuration.addMapper(JobCalendarMapper.class);
                configuration.addMapper(JobCalendarDateMapper.class);
                configuration.addMapper(JobDependencySubscriptionMapper.class);
                configuration.addMapper(JobCommandReceiptMapper.class);
                configuration.addMapper(JobAuditEventMapper.class);
                configuration.addMapper(JobExecutionMapper.class);
                configuration.addMapper(SysConfigMapper.class);
                configuration.addMapper(CheckinCoveragePersistence.CheckinCoverageEventMapper.class);
                configuration.addMapper(CheckinCoveragePersistence.CheckinCoverageSettlementMapper.class);
                configuration.addMapper(CheckinCoveragePersistence.CheckinCoveragePlanMapper.class);
                configuration.addMapper(CheckinCoveragePersistence.CheckinCoverageFenceMapper.class);
                SqlSessionTemplate session =
                        new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
                sites = session.getMapper(CheckinSiteMapper.class);
                accounts = session.getMapper(CheckinAccountMapper.class);
                dailyResults = session.getMapper(CheckinDailyResultMapper.class);
                executions = session.getMapper(JobExecutionMapper.class);
                calendars = session.getMapper(JobCalendarMapper.class);
                calendarDates = session.getMapper(JobCalendarDateMapper.class);
                plugins = mock(PluginRegistry.class);
                when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(true);
                PermissionChecker permissionChecker = mock(PermissionChecker.class);
                JobHandlerRegistry registry = new JobHandlerRegistry(List.of(new TestHandler()));
                CheckinOwnerPolicy owner = new CheckinOwnerPolicy(jdbc, plugins, registry, permissionChecker);
                var audit = new JobAuditService(
                        session.getMapper(JobAuditEventMapper.class), jdbc, json.mapper(), validation.getValidator());
                var settings = new JobSettingsService(
                        jdbc, session.getMapper(SysConfigMapper.class), json.mapper(), audit, manager);
                jobDefinitions = new JobDefinitionService(
                        jdbc,
                        manager,
                        session.getMapper(JobDefinitionMapper.class),
                        registry,
                        List.of(owner),
                        json.mapper(),
                        validation.getValidator(),
                        audit,
                        settings);
                var schedules = new JobScheduleService(
                        jdbc,
                        manager,
                        session.getMapper(JobTriggerMapper.class),
                        session.getMapper(JobCalendarMapper.class),
                        session.getMapper(JobCalendarDateMapper.class),
                        session.getMapper(JobDependencySubscriptionMapper.class),
                        jobDefinitions,
                        audit,
                        settings,
                        json.mapper(),
                        validation.getValidator());
                templates = new CheckinJobTemplateService(
                        sites,
                        accounts,
                        jdbc,
                        manager,
                        jobDefinitions,
                        schedules,
                        session.getMapper(JobCommandReceiptMapper.class),
                        audit,
                        settings,
                        json.mapper());
                coverageLedger = new CheckinCoverageLedgerService(
                        session.getMapper(CheckinCoveragePersistence.CheckinCoverageEventMapper.class),
                        session.getMapper(CheckinCoveragePersistence.CheckinCoverageSettlementMapper.class),
                        session.getMapper(CheckinCoveragePersistence.CheckinCoveragePlanMapper.class),
                        session.getMapper(CheckinCoveragePersistence.CheckinCoverageFenceMapper.class),
                        sites,
                        jdbc,
                        manager,
                        json.mapper());
                statistics = new CheckinStatisticsService(
                        plugins,
                        sites,
                        accounts,
                        dailyResults,
                        session.getMapper(JobTriggerMapper.class),
                        executions,
                        session.getMapper(JobDefinitionMapper.class),
                        schedules,
                        json.mapper(),
                        coverageLedger);
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        void setPluginsEnabled(boolean enabled) {
            when(plugins.isEnabled(CheckinPlugin.ID)).thenReturn(enabled);
        }

        long site(String code) {
            return site(code, "UTC");
        }

        long site(String code, String timezone) {
            CheckinSite site = new CheckinSite();
            site.setSiteCode(code);
            site.setName(code);
            site.setBaseUrl("https://site.example.com/");
            site.setAllowedOriginsJson("[]");
            site.setTemplateType("SIMPLE");
            site.setExecutorType("HTTP");
            site.setBusinessTimezone(timezone);
            site.setDayResetAt("00:00");
            site.setEnabled(true);
            sites.insert(site);
            return site.getId();
        }

        long account(long siteId, String label) {
            return transactions.execute(status -> {
                CheckinAccount account = new CheckinAccount();
                account.setSiteId(siteId);
                account.setLabel(label);
                account.setAuthType("DEVICE_CODE");
                account.setSiteAdapterType("FIXTURE");
                account.setEnabled(true);
                accounts.insert(account);
                JobDefinition definition = jobDefinitions.createOwnedDraft(
                        CheckinPlugin.ID,
                        "account:" + account.getId(),
                        label,
                        "CHECKIN",
                        Map.of("accountId", Long.toString(account.getId()), "workflowSelection", "FOLLOW_PUBLISHED"),
                        1L);
                jdbc.update(
                        "UPDATE checkin_account SET job_definition_id=? WHERE id=?",
                        definition.getId(),
                        account.getId());
                return account.getId();
            });
        }

        long definitionOf(long accountId) {
            return jdbc.queryForObject(
                    "SELECT job_definition_id FROM checkin_account WHERE id=?", Long.class, accountId);
        }

        void saveDailyTrigger(long siteId) {
            Map<String, Object> trigger = new LinkedHashMap<>();
            trigger.put("name", "daily");
            trigger.put("type", "CRON");
            trigger.put("expression", "0 0 9 * * *");
            trigger.put("timezone", "UTC");
            saveTrigger(siteId, trigger);
        }

        void saveTrigger(long siteId, Map<String, Object> trigger) {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("expectedSiteVersion", 1);
            input.put("priority", 5);
            input.put("maxParallel", 4);
            input.put("concurrencyPolicy", "SERIAL");
            input.put("policy", null);
            input.put("triggers", List.of(trigger));
            templates.save(1L, siteId, input);
        }

        void applyTemplate(long siteId, long accountId, long definitionId, String requestId) {
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("accountId", Long.toString(accountId));
            target.put("definitionId", Long.toString(definitionId));
            target.put("expectedVersion", 1);
            target.put("triggers", List.of());
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("expectedSiteVersion", 2);
            command.put("targets", List.of(target));
            command.put("reason", "statistics");
            command.put("requestId", requestId);
            templates.apply(1L, siteId, command);
        }

        void activate(long definitionId) {
            jdbc.update("UPDATE job_trigger SET status='ACTIVE' WHERE definition_id=?", definitionId);
            activateDefinition(definitionId);
        }

        /** E2 证据夹具：定义须 ACTIVE（DRAFT/PAUSED 无状态时刻证据，会把完整度拉成 false）。 */
        void activateDefinition(long definitionId) {
            jdbc.update("UPDATE job_definition SET status='ACTIVE' WHERE id=?", definitionId);
        }

        /** 绑定/触发器创建时刻回拨：cohort 证据规则的"窗口前稳定"夹具（不可变 create_time 证据）。 */
        void backdateBinding(long accountId, long definitionId, LocalDateTime at) {
            jdbc.update("UPDATE checkin_account SET create_time=? WHERE id=?", at, accountId);
            jdbc.update("UPDATE job_trigger SET create_time=? WHERE definition_id=?", at, definitionId);
        }

        /** E1 解绑回归：enabled=FALSE + archived_at（与解绑落库同构）。 */
        void archiveAccountAt(long accountId, LocalDateTime at) {
            jdbc.update("UPDATE checkin_account SET enabled=FALSE, archived_at=? WHERE id=?", at, accountId);
        }

        /** E1 停用回归：enabled=FALSE、无 archived_at（缺时刻证据）。 */
        void pauseAccount(long accountId) {
            jdbc.update("UPDATE checkin_account SET enabled=FALSE WHERE id=?", accountId);
        }

        /** E3 暂停触发器回归（缺状态时刻证据）。 */
        void pauseTrigger(long definitionId) {
            jdbc.update("UPDATE job_trigger SET status='PAUSED' WHERE definition_id=?", definitionId);
        }

        /** E3 归档（删除）触发器回归。 */
        void archiveTrigger(long definitionId) {
            jdbc.update("""
                    UPDATE job_trigger
                    SET status='ARCHIVED',
                        archived_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC',
                        next_fire_at=NULL,
                        delay_pending=FALSE
                    WHERE definition_id=?
                    """, definitionId);
        }

        /** E1 站点级解绑回归。 */
        void archiveSite(long siteId) {
            jdbc.update("""
                    UPDATE checkin_site
                    SET enabled=FALSE,
                        archived_at=CURRENT_TIMESTAMP AT TIME ZONE 'UTC'
                    WHERE id=?
                    """, siteId);
        }

        /** E4 改版回归：触发器 schedule_version 前进。 */
        void reviseTriggerSchedule(long definitionId) {
            jdbc.update(
                    "UPDATE job_trigger SET schedule_version=schedule_version+1 WHERE definition_id=?", definitionId);
        }

        int scheduleVersionOf(long definitionId) {
            return jdbc.queryForObject(
                    "SELECT schedule_version FROM job_trigger WHERE definition_id=?", Integer.class, definitionId);
        }

        long triggerIdOf(long definitionId) {
            return jdbc.queryForObject("SELECT id FROM job_trigger WHERE definition_id=?", Long.class, definitionId);
        }

        void denyCalendar(long definitionId, LocalDate date) {
            JobCalendar calendar = new JobCalendar();
            calendar.setName("deny");
            calendar.setTimezone("UTC");
            calendar.setEnabled(true);
            calendars.insert(calendar);
            JobCalendarDate deny = new JobCalendarDate();
            deny.setCalendarId(calendar.getId());
            deny.setLocalDate(date);
            deny.setAction("DENY");
            calendarDates.insert(deny);
            jdbc.update("UPDATE job_trigger SET calendar_id=? WHERE definition_id=?", calendar.getId(), definitionId);
        }

        void execution(
                long definitionId,
                long triggerId,
                String state,
                LocalDate businessDate,
                long siteId,
                long accountId,
                String key) {
            JobExecution execution = new JobExecution();
            execution.setDefinitionId(definitionId);
            execution.setTriggerId(triggerId);
            execution.setExecutionKey(key);
            execution.setDedupKind("MANUAL");
            execution.setSource("MANUAL");
            execution.setState(state);
            execution.setScheduledFor(businessDate.atTime(9, 0));
            execution.setAvailableAt(businessDate.atTime(9, 0));
            execution.setDeadlineAt(businessDate.atTime(9, 30));
            execution.setDefinitionVersion(1);
            execution.setBusinessDate(businessDate);
            execution.setSnapshotJson("{\"siteId\":\"" + siteId + "\",\"accountId\":\"" + accountId + "\"}");
            execution.setVersion(1);
            executions.insert(execution);
        }

        /** E4 改版回归用：在 execution() 基础上显式冻结 schedule_version。 */
        void executionVersioned(
                long definitionId,
                long triggerId,
                String state,
                LocalDate businessDate,
                long siteId,
                long accountId,
                String key,
                int scheduleVersion) {
            JobExecution execution = new JobExecution();
            execution.setDefinitionId(definitionId);
            execution.setTriggerId(triggerId);
            execution.setExecutionKey(key);
            execution.setDedupKind("MANUAL");
            execution.setSource("MANUAL");
            execution.setState(state);
            execution.setScheduledFor(businessDate.atTime(9, 0));
            execution.setAvailableAt(businessDate.atTime(9, 0));
            execution.setDeadlineAt(businessDate.atTime(9, 30));
            execution.setDefinitionVersion(1);
            execution.setScheduleVersion(scheduleVersion);
            execution.setBusinessDate(businessDate);
            execution.setSnapshotJson("{\"siteId\":\"" + siteId + "\",\"accountId\":\"" + accountId + "\"}");
            execution.setVersion(1);
            executions.insert(execution);
        }

        void dailyResult(long siteId, long accountId, LocalDate businessDate, String status, String rewardJson) {
            CheckinDailyResult row = new CheckinDailyResult();
            row.setSiteId(siteId);
            row.setAccountId(accountId);
            row.setBusinessDate(businessDate);
            row.setStatus(status);
            row.setExecutionRef("exec-ref-" + accountId + "-" + businessDate);
            row.setRemoteSubject("subject-" + accountId);
            row.setVerifiedAt(LocalDateTime.now(ZoneOffset.UTC));
            row.setRetentionSource("RULE");
            row.setRetentionVersion(1);
            row.setEvidenceJson("{}");
            row.setRewardSummaryJson(rewardJson);
            dailyResults.insert(row);
        }

        /** 总览时刻口径用：显式 scheduled_for + 显式业务日列（跨时区边界回归专用）。 */
        void executionScheduled(
                long definitionId,
                long triggerId,
                String state,
                long siteId,
                long accountId,
                String key,
                LocalDateTime scheduledFor,
                LocalDate businessDate) {
            JobExecution execution = new JobExecution();
            execution.setDefinitionId(definitionId);
            execution.setTriggerId(triggerId);
            execution.setExecutionKey(key);
            execution.setDedupKind("MANUAL");
            execution.setSource("MANUAL");
            execution.setState(state);
            execution.setScheduledFor(scheduledFor);
            execution.setAvailableAt(scheduledFor);
            execution.setDeadlineAt(scheduledFor.plusMinutes(30));
            execution.setDefinitionVersion(1);
            execution.setBusinessDate(businessDate);
            execution.setSnapshotJson("{\"siteId\":\"" + siteId + "\",\"accountId\":\"" + accountId + "\"}");
            execution.setVersion(1);
            executions.insert(execution);
        }

        /** 总览时刻口径用：显式 verified_at（跨时区边界回归专用）。 */
        void dailyResultVerified(
                long siteId,
                long accountId,
                LocalDate businessDate,
                String status,
                String rewardJson,
                LocalDateTime verifiedAt) {
            CheckinDailyResult row = new CheckinDailyResult();
            row.setSiteId(siteId);
            row.setAccountId(accountId);
            row.setBusinessDate(businessDate);
            row.setStatus(status);
            row.setExecutionRef("exec-ref-" + accountId + "-" + businessDate + "-" + verifiedAt);
            row.setRemoteSubject("subject-" + accountId);
            row.setVerifiedAt(verifiedAt);
            row.setRetentionSource("RULE");
            row.setRetentionVersion(1);
            row.setEvidenceJson("{}");
            row.setRewardSummaryJson(rewardJson);
            dailyResults.insert(row);
        }

        @Override
        public void close() {
            validation.close();
            admin.execute(String.format("DROP SCHEMA %s CASCADE", SqlIdentifiers.requireSafe(schema)));
        }
    }

    /** Minimal mapper holder so the shared JsonMapper instance is created once per fixture. */
    private static final class JsonBridge {
        private final tools.jackson.databind.json.JsonMapper mapper =
                tools.jackson.databind.json.JsonMapper.builder().build();

        tools.jackson.databind.json.JsonMapper mapper() {
            return mapper;
        }
    }

    private static final class TestHandler implements JobHandler {
        @Override
        public String type() {
            return "CHECKIN";
        }

        @Override
        public Map<String, Object> parameterSchema() {
            return Map.of("type", "object");
        }

        @Override
        public Set<Capability> capabilities() {
            return Set.of(Capability.HTTP, Capability.RECONCILABLE);
        }

        @Override
        public void validate(Map<String, Object> parameters) {
            if (!parameters.containsKey("accountId")) throw new IllegalArgumentException("accountId required");
        }

        @Override
        public JobResult execute(com.astral.job.api.JobContext context) {
            return new JobResult(JobResult.Outcome.BLOCKED, "FIXTURE", "TEST", null, Map.of(), Map.of());
        }

        @Override
        public JobResult reconcile(com.astral.job.api.JobContext context) {
            return new JobResult(JobResult.Outcome.UNKNOWN, "FIXTURE", "TEST", null, Map.of(), Map.of());
        }
    }
}
