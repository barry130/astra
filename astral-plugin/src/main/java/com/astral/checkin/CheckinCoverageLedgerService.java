package com.astral.checkin;

import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageEvent;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageEventMapper;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageFence;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageFenceMapper;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoveragePlan;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoveragePlanMapper;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageSettlement;
import com.astral.checkin.CheckinCoveragePersistence.CheckinCoverageSettlementMapper;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.CheckinPersistence.CheckinSiteMapper;
import com.astral.common.exception.BusinessException;
import com.astral.job.database.JobTransactionTemplate;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 签到不可变覆盖账本服务（statistics 域，V20261120009）：bootstrap 基线、前一完整业务日的
 * 日结算（稠密 cohort 计划行 + 内容 hash + 事件链水位）与逐日可证性校验。
 *
 * <p>正向证据链：L1 转换账本由数据库触发器同事务捕获六表白名单投影（Java 入口无法绕过），
 * 每行在事件段行锁内串行追加并携带滚动 chain_hash 与 prev_event_id 前驱锚（id 允许缺口，
 * 链由哈希证明，空区间合法）→ CHECKIN_DAILY_SUMMARY handler 在 outbox 发布前经事件重放
 * 结算前一业务日 → 统计读侧对"结算存在且 plan 密度/计数/hash 吻合、链哈希在 watermark_end
 * 对齐、bootstrap 早于 dayStart"的过去业务日给 coverageComplete=true 与可计算 rate。
 * 当日/未来日与 bootstrap 之前的历史仍恒 false（推演，不是事实）。结算行与计划行只插入；
 * 任何篡改（删行/改行）都会使 verify 复核失败回退 false。</p>
 *
 * <p>事务边界：settleDay 不自建事务，强制要求调用方事务（与 job_outbox 冻结 payload 同
 * 事务原子提交——结算先落、outbox 后写，任一失败整体回滚）；锁序固定 site 行锁 →
 * account 行锁 → 事件段行锁（段锁永远是链上最后一把，杜绝锁环）。</p>
 */
@Service
public class CheckinCoverageLedgerService {

    private static final String SETTLE_SOURCE = "CHECKIN_DAILY_SUMMARY";

    private final CheckinCoverageEventMapper events;
    private final CheckinCoverageSettlementMapper settlements;
    private final CheckinCoveragePlanMapper plans;
    private final CheckinCoverageFenceMapper fences;
    private final CheckinSiteMapper sites;
    private final JdbcTemplate jdbc;
    private final JobTransactionTemplate transactions;
    private final JsonMapper json;

    public CheckinCoverageLedgerService(
            CheckinCoverageEventMapper events,
            CheckinCoverageSettlementMapper settlements,
            CheckinCoveragePlanMapper plans,
            CheckinCoverageFenceMapper fences,
            CheckinSiteMapper sites,
            JdbcTemplate jdbc,
            PlatformTransactionManager manager,
            JsonMapper json) {
        this.events = events;
        this.settlements = settlements;
        this.plans = plans;
        this.fences = fences;
        this.sites = sites;
        this.jdbc = jdbc;
        this.transactions = new JobTransactionTemplate(manager);
        this.json = json;
    }

    /** 单日可证性结论：provable=false 时统计读侧必须回到证伪口径（complete=false/rate=null）。 */
    public record DayProof(
            long siteId,
            LocalDate businessDate,
            boolean provable,
            boolean settlementPresent,
            long cohortCount,
            long plannedCount,
            long coveredCount,
            Double rate) {}

    /** 结算结果：settled=false 表示当日已有结算行（幂等跳过），返回既有 header 供复核。 */
    public record SettlementOutcome(long siteId, LocalDate businessDate, boolean settled, boolean provable) {}

    /**
     * 记录账本启用时刻与真实基线（幂等）：走 009 的 checkin_coverage_bootstrap()——六表 SHARE
     * 锁内各写一行 op='B' 全行白名单投影（jsonb 数组，行 id 升序，::text 显式转换），经
     * capture_append 进入同一滚动链，并落首条观察围栏。全行基线是事件重放重建单行状态的起点，
     * 仅计数无法重建。正向覆盖仅对 bootstrap 之后开始（dayStart 晚于最新基线锚）的完整业务日
     * 成立。
     */
    public boolean bootstrap() {
        return transactions.execute(status ->
                Boolean.TRUE.equals(jdbc.queryForObject("SELECT checkin_coverage_bootstrap()", Boolean.class)));
    }

    /**
     * 结算站点前一完整业务日（稠密 cohort + 计划行 + 链哈希锚 + 围栏定界）。幂等：已有已证
     * （complete=true）结算行直接返回；complete=false 候选行不锁死日幂等，可重结算补记。
     * 只插入，永不更新；计划行由事件重放（CheckinCoverageReplay.replayObserved）
     * 构造——绝不读当前配置冻结历史。强制调用方事务（与 outbox 同事务原子提交）；锁序说明：
     * 本方法只取 site 行锁一把（入口 FOR UPDATE）——历史重放/结果表读取均为 MVCC 无锁读，
     * 不需要 account 行锁，也不写六源表、不取段锁；调用方不得在持有更晚段行锁
     * （Execution/Attempt 等）后回调本方法造成倒序。流程：站点行锁 → 幂等检查 →
     * 写观察围栏（seen_through=当前最大事件 id，observed_at=提交上界）→ 滚动链复核 →
     * replayObserved 门（firstObservedAt 提交上界图：日内配置变更、提交时刻不确定、围栏
     * 缺失一律保守不可证；仅全部事件在 dayStart 前已观察的稳定日可正向证明）→ 完整过去日
     * 检查 → header + 计划行同事务原子插入。日内有变更但 cohort 完整的日落 complete=false
     * 的稠密候选行——仅按 capture 时刻推演的候选计划（诊断用），不构成已证分母，统计读侧
     * 对 complete=false 日一律不取用；cohort 无法重建则抛错不落盘。complete=false 不锁死
     * 幂等终点：后续重结算可在新围栏下补记已证结算行。
     */
    public SettlementOutcome settleDay(long siteId, LocalDate businessDate) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw BusinessException.of("settleDay 必须在调用方事务内执行：结算与 outbox 同事务原子提交");
        }
        requireSite(siteId);
        jdbc.queryForObject("SELECT id FROM checkin_site WHERE id = ? FOR UPDATE", Long.class, siteId);
        CheckinCoverageSettlement existing = findSettlement(siteId, businessDate);
        if (existing != null && Boolean.TRUE.equals(existing.getCoverageComplete())) {
            return new SettlementOutcome(
                    siteId, businessDate, false, verifyDay(siteId, businessDate).provable());
        }
        CheckinCoverageFence fence = new CheckinCoverageFence();
        fence.setSeenThrough(events.maxEventId());
        fence.setObservedAt(LocalDateTime.now(java.time.ZoneOffset.UTC));
        fences.insert(fence);
        long watermarkEnd = fence.getSeenThrough();
        ChainVerification chain = verifyChainUpTo(watermarkEnd);
        BaselineAndLast baseline = readBaseline();
        List<CheckinCoverageReplay.Change> changes = readChanges(watermarkEnd, baseline.lastEventId());
        CheckinCoverageReplay.Result result = CheckinCoverageReplay.replayObserved(
                siteId,
                businessDate,
                baseline.baseline(),
                changes,
                fence.getObservedAt().toInstant(java.time.ZoneOffset.UTC),
                firstObserved(chain.events()));
        if (result.cohort() == null || (result.cohort().isEmpty() && !result.reconstructable())) {
            throw BusinessException.of("覆盖业务日不可重放（" + result.reason() + "）：" + businessDate);
        }
        if (!result.end().isBefore(LocalDateTime.now(java.time.ZoneOffset.UTC).toInstant(java.time.ZoneOffset.UTC))) {
            throw BusinessException.of("只允许结算已完整过去的业务日：" + businessDate);
        }
        List<CheckinCoveragePlan> rows = new ArrayList<>();
        for (CheckinCoverageReplay.AccountPlan plan : result.cohort()) {
            CheckinCoveragePlan row = new CheckinCoveragePlan();
            row.setSiteId(siteId);
            row.setBusinessDate(businessDate);
            row.setAccountId(plan.accountId());
            row.setJobDefinitionId(plan.definitionId());
            row.setPlanned(plan.planned());
            row.setScheduleVersion(plan.scheduleVersion());
            row.setCalendarState(plan.calendarState());
            rows.add(row);
        }
        long plannedCount = rows.stream()
                .filter(row -> Boolean.TRUE.equals(row.getPlanned()))
                .count();
        Set<Long> verified = verifiedAccounts(siteId, businessDate);
        long coveredInPlan = rows.stream()
                .filter(row -> Boolean.TRUE.equals(row.getPlanned()))
                .filter(row -> verified.contains(row.getAccountId()))
                .count();
        boolean complete = chain.ok() && result.reconstructable();
        Double rate = complete && plannedCount > 0 ? (double) coveredInPlan / (double) plannedCount : null;
        CheckinCoverageSettlement previous = settlements.selectOne(new QueryWrapper<CheckinCoverageSettlement>()
                .eq("site_id", siteId)
                .lt("business_date", businessDate)
                .orderByDesc("business_date")
                .last("LIMIT 1"));
        CheckinCoverageSettlement header = new CheckinCoverageSettlement();
        header.setSiteId(siteId);
        header.setBusinessDate(businessDate);
        header.setCohortCount((long) rows.size());
        header.setPlannedCount(plannedCount);
        header.setCoveredCount(coveredInPlan);
        header.setCoverageComplete(complete);
        header.setCoverageRate(rate);
        header.setPlanHash(result.planHash());
        header.setEventWatermarkStart(
                previous != null ? previous.getEventWatermarkEnd() + 1 : baseline.lastEventId() + 1);
        header.setEventWatermarkEnd(watermarkEnd);
        header.setChainHashAtEnd(chain.ok() && chain.hashAtEnd() != null ? chain.hashAtEnd() : "");
        header.setPrevSettlementId(previous != null ? previous.getId() : null);
        header.setSettledAt(LocalDateTime.now(java.time.ZoneOffset.UTC));
        header.setSettleSource(SETTLE_SOURCE);
        settlements.insert(header);
        for (CheckinCoveragePlan row : rows) {
            row.setSettlementId(header.getId());
            plans.insert(row);
        }
        return new SettlementOutcome(siteId, businessDate, true, complete);
    }

    /**
     * 复核单日可证性：不信任结算行——用与结算同一套 replayObserved 门从事件链重算整日（基线、
     * 计划 hash、计数），叠加滚动链哈希重算与 header 链锚对齐。任何一项不成立即 false（含
     * 账本/结算被篡改的回退）。可证 ⟺ 结算行自称 complete 且链复核、重放复核、计数吻合全部
     * 通过。
     */
    public DayProof verifyDay(long siteId, LocalDate businessDate) {
        CheckinCoverageSettlement header = findSettlement(siteId, businessDate);
        if (header == null) {
            return new DayProof(siteId, businessDate, false, false, 0, 0, 0, null);
        }
        requireSite(siteId);
        ChainVerification chain = verifyChainUpTo(header.getEventWatermarkEnd());
        boolean chainOk = chain.ok()
                && header.getChainHashAtEnd() != null
                && header.getChainHashAtEnd().equals(chain.hashAtEnd());
        boolean replayOk = false;
        if (chainOk) {
            BaselineAndLast baseline = readBaseline();
            List<CheckinCoverageReplay.Change> changes =
                    readChanges(header.getEventWatermarkEnd(), baseline.lastEventId());
            LocalDateTime observed = fences.settlementObservation(header.getEventWatermarkEnd(), header.getSettledAt());
            if (observed != null) {
                CheckinCoverageReplay.Result result = CheckinCoverageReplay.replayObserved(
                        siteId,
                        businessDate,
                        baseline.baseline(),
                        changes,
                        observed.toInstant(java.time.ZoneOffset.UTC),
                        firstObserved(chain.events()));
                long planned = result.cohort() == null
                        ? 0
                        : result.cohort().stream()
                                .filter(CheckinCoverageReplay.AccountPlan::planned)
                                .count();
                replayOk = result.reconstructable()
                        && result.planHash() != null
                        && result.planHash().equals(header.getPlanHash())
                        && result.cohort() != null
                        && result.cohort().size() == header.getCohortCount()
                        && planned == header.getPlannedCount();
            }
        }
        boolean provable = Boolean.TRUE.equals(header.getCoverageComplete()) && chainOk && replayOk;
        return new DayProof(
                siteId,
                businessDate,
                provable,
                true,
                header.getCohortCount(),
                header.getPlannedCount(),
                header.getCoveredCount(),
                provable ? header.getCoverageRate() : null);
    }

    /** 区间逐日复核（供统计读侧 daily 系列接线）。 */
    public Map<LocalDate, DayProof> verifyRange(long siteId, LocalDate from, LocalDate to) {
        Map<LocalDate, DayProof> result = new LinkedHashMap<>();
        for (LocalDate date = from; !date.isAfter(to); date = date.plusDays(1)) {
            result.put(date, verifyDay(siteId, date));
        }
        return result;
    }

    private CheckinSite requireSite(long siteId) {
        CheckinSite site = sites.selectById(siteId);
        if (site == null) {
            throw BusinessException.of("站点不存在：" + siteId);
        }
        return site;
    }

    /** 同日多次结算（候选→已证补记）时取 id 最大者（最新）；complete=true 恒为最新终态。 */
    private CheckinCoverageSettlement findSettlement(long siteId, LocalDate businessDate) {
        return settlements.selectOne(new QueryWrapper<CheckinCoverageSettlement>()
                .eq("site_id", siteId)
                .eq("business_date", businessDate)
                .orderByDesc("id")
                .last("LIMIT 1"));
    }

    /** 滚动链复核结论：ok=全链前驱锚一致且哈希重算成功；hashAtEnd=watermark 处链哈希；
     * events=参与重算的事件（供 firstObserved 上界图复用，避免重复读取）。 */
    private record ChainVerification(boolean ok, String hashAtEnd, List<CheckinCoverageEvent> events) {
        ChainVerification {
            events = List.copyOf(events);
        }
    }

    /** 六表 op='B' 全行投影 → 重放基线；lastEventId = 基线链上最大事件 id（变更读取起点）。 */
    private record BaselineAndLast(CheckinCoverageReplay.Baseline baseline, long lastEventId) {}

    /**
     * 从首行起重算滚动链哈希直至 watermark：逐行校验 prev_event_id 前驱锚与
     * sha256(prev.chain_hash|table|op|row_id|site_id|before|after|occurred_at 微秒文本)，与
     * 009 checkin_coverage_capture_append 的 SQL canonical 完全同式。id 允许缺口（事务回滚
     * 烧号、Java 与触发器路径交错），链由前驱锚 + 哈希证明；末行缺失即截断。
     */
    private ChainVerification verifyChainUpTo(long watermarkEnd) {
        if (watermarkEnd <= 0) {
            return new ChainVerification(false, null, List.of());
        }
        List<CheckinCoverageEvent> chain = events.selectList(
                new QueryWrapper<CheckinCoverageEvent>().le("id", watermarkEnd).orderByAsc("id"));
        if (chain.isEmpty() || chain.getLast().getId() != watermarkEnd) {
            return new ChainVerification(false, null, List.of());
        }
        DateTimeFormatter micros = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");
        String prevHash = "";
        Long prevId = null;
        for (CheckinCoverageEvent event : chain) {
            if (!Objects.equals(event.getPrevEventId(), prevId)) {
                return new ChainVerification(false, null, List.copyOf(chain));
            }
            String canonical = prevHash
                    + '|'
                    + event.getTableName()
                    + '|'
                    + event.getOp()
                    + '|'
                    + event.getRowId()
                    + '|'
                    + (event.getSiteId() == null ? "" : event.getSiteId())
                    + '|'
                    + (event.getBeforeJson() == null ? "" : event.getBeforeJson())
                    + '|'
                    + (event.getAfterJson() == null ? "" : event.getAfterJson())
                    + '|'
                    + event.getOccurredAt().truncatedTo(ChronoUnit.MICROS).format(micros);
            String computed = sha256(canonical);
            // 逐行对账：重算哈希必须与账本行内 chain_hash 严格一致——只重算不比对会让被篡改的
            // 历史链用自己的数据给自己背书（browser review）。任何一行不一致即整链不可信。
            if (event.getChainHash() == null || !computed.equals(event.getChainHash())) {
                return new ChainVerification(false, null, List.copyOf(chain));
            }
            prevHash = computed;
            prevId = event.getId();
        }
        return new ChainVerification(true, prevHash, chain);
    }

    /** 读取六表 B 基线（行 id 升序）构造重放输入；缺表由 Replay facade 判 FULL_BASELINE_REQUIRED。 */
    private BaselineAndLast readBaseline() {
        List<CheckinCoverageEvent> rows = events.selectList(
                new QueryWrapper<CheckinCoverageEvent>().eq("op", "B").orderByAsc("id"));
        Map<String, CheckinCoverageReplay.TableBaseline> tables = new LinkedHashMap<>();
        long lastEventId = 0;
        for (CheckinCoverageEvent row : rows) {
            List<JsonNode> projected = new ArrayList<>();
            for (JsonNode node : json.readTree(row.getAfterJson())) {
                projected.add(node);
            }
            tables.put(
                    row.getTableName(),
                    new CheckinCoverageReplay.TableBaseline(
                            row.getId(), row.getOccurredAt().toInstant(java.time.ZoneOffset.UTC), projected));
            lastEventId = row.getId();
        }
        return new BaselineAndLast(new CheckinCoverageReplay.Baseline(tables), lastEventId);
    }

    /** 基线之后的 I/U/D 事件 → 重放变更（id 升序=提交序；predecessorEventId 由 DB 链列直供）。 */
    private List<CheckinCoverageReplay.Change> readChanges(long watermarkEnd, long afterId) {
        List<CheckinCoverageEvent> rows = events.selectList(new QueryWrapper<CheckinCoverageEvent>()
                .ne("op", "B")
                .gt("id", afterId)
                .le("id", watermarkEnd)
                .orderByAsc("id"));
        List<CheckinCoverageReplay.Change> changes = new ArrayList<>(rows.size());
        for (CheckinCoverageEvent row : rows) {
            changes.add(new CheckinCoverageReplay.Change(
                    row.getId(),
                    row.getPrevEventId(),
                    row.getOccurredAt().toInstant(java.time.ZoneOffset.UTC),
                    row.getTxId(),
                    row.getTableName(),
                    row.getOp(),
                    row.getRowId(),
                    row.getBeforeJson() == null ? null : json.readTree(row.getBeforeJson()),
                    row.getAfterJson() == null ? null : json.readTree(row.getAfterJson())));
        }
        return changes;
    }

    /** 事件 id → 最早覆盖围栏 observed_at（提交时刻保守上界；无覆盖围栏时 key 在、值为 null，
     * 由 replayObserved 判 COMMIT_OBSERVATION_MISSING）。 */
    private Map<Long, Instant> firstObserved(List<CheckinCoverageEvent> chainEvents) {
        Map<Long, Instant> map = new LinkedHashMap<>();
        for (CheckinCoverageEvent event : chainEvents) {
            LocalDateTime observed = fences.earliestObservation(event.getId());
            map.put(event.getId(), observed == null ? null : observed.toInstant(java.time.ZoneOffset.UTC));
        }
        return map;
    }

    /** 当日已验证成果账号集（业务结果表，非配置账本；结算时冻结为 covered_count）。 */
    private Set<Long> verifiedAccounts(long siteId, LocalDate businessDate) {
        return new java.util.LinkedHashSet<>(
                jdbc.queryForList("""
                SELECT DISTINCT account_id FROM checkin_daily_result
                WHERE site_id = ? AND business_date = ? AND status LIKE 'VERIFIED_%'
                """, Long.class, siteId, java.sql.Date.valueOf(businessDate)));
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }
}
