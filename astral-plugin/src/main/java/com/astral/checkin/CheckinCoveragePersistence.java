package com.astral.checkin;

import com.astral.checkin.CheckinPersistence.InsertedRow;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 签到不可变覆盖账本实体与 Mapper（statistics 域，V20261120009）。
 *
 * <p>三张表均 append-only：数据库守卫触发器拒绝任何 UPDATE/DELETE（迁移内置，Java 无法绕过）。
 * 本类只提供插入与读取，不提供修改/删除方法。事件行主键在数据库触发器内经
 * {@code checkin_coverage_next_id} 于 sequence_segment 行锁内取号（GREATEST(current_max_value,
 * max_value, MAX(id))+1 并同事务抬升两值），不消费 Java 号段内存缓冲；结算/计划行仍由宿主
 * {@code SequenceMetaObjectHandler} 按 {@code checkin_coverage_settlement_id} /
 * {@code checkin_coverage_plan_id} 常规填充。</p>
 */
public final class CheckinCoveragePersistence {

    private CheckinCoveragePersistence() {}

    /** L1 转换账本行。基线 B 行：op=B、rowId=0、tableName=六表各自真实表名（after_json=全行投影数组）。 */
    @Getter
    @Setter
    @TableName("checkin_coverage_event")
    public static final class CheckinCoverageEvent extends InsertedRow {
        private String tableName;
        private String op;
        private Long rowId;
        private Long siteId;

        @JsonIgnore
        private String beforeJson;

        @JsonIgnore
        private String afterJson;

        private LocalDateTime occurredAt;
        private Long txId;
        private String chainHash;
        private Long prevEventId;
    }

    @Mapper
    public interface CheckinCoverageEventMapper extends BaseMapper<CheckinCoverageEvent> {

        @Select("SELECT COALESCE(MAX(id), 0) FROM checkin_coverage_event")
        Long maxEventId();

        @Select("SELECT COUNT(*) FROM checkin_coverage_event WHERE op = 'B'")
        Long bootstrapCount();
    }

    /** L2 日结算 header。 */
    @Getter
    @Setter
    @TableName("checkin_coverage_settlement")
    public static final class CheckinCoverageSettlement extends InsertedRow {
        private Long siteId;
        private LocalDate businessDate;
        private Long cohortCount;
        private Long plannedCount;
        private Long coveredCount;
        private Boolean coverageComplete;
        private Double coverageRate;
        private String planHash;
        private Long eventWatermarkStart;
        private Long eventWatermarkEnd;
        private String chainHashAtEnd;
        private Long prevSettlementId;
        private LocalDateTime settledAt;
        private String settleSource;
    }

    @Mapper
    public interface CheckinCoverageSettlementMapper extends BaseMapper<CheckinCoverageSettlement> {

        @Select("SELECT COALESCE(MAX(event_watermark_end), 0) FROM checkin_coverage_settlement"
                + " WHERE site_id = #{siteId}")
        Long lastWatermark(@Param("siteId") long siteId);
    }

    /** 观察围栏行（append-only）：seenThrough（含）之前的事件 id 均已提交于 observedAt 前。 */
    @Getter
    @Setter
    @TableName("checkin_coverage_fence")
    public static final class CheckinCoverageFence extends InsertedRow {
        private Long seenThrough;
        private LocalDateTime observedAt;
    }

    @Mapper
    public interface CheckinCoverageFenceMapper extends BaseMapper<CheckinCoverageFence> {

        /** 最早覆盖该事件 id 的围栏观察时刻（= 该事件提交时刻的保守上界；无围栏覆盖返回 null）。 */
        @Select("SELECT MIN(observed_at) FROM checkin_coverage_fence WHERE seen_through >= #{eventId}")
        LocalDateTime earliestObservation(@Param("eventId") long eventId);

        @Select("SELECT MAX(observed_at) FROM checkin_coverage_fence"
                + " WHERE seen_through >= #{eventId} AND observed_at <= #{settledAt}")
        LocalDateTime settlementObservation(
                @Param("eventId") long eventId, @Param("settledAt") LocalDateTime settledAt);
    }

    /** L2 稠密计划行（账号 × 业务日，含 planned=false 墓碑）。 */
    @Getter
    @Setter
    @TableName("checkin_coverage_plan")
    public static final class CheckinCoveragePlan extends InsertedRow {
        private Long settlementId;
        private Long siteId;
        private LocalDate businessDate;
        private Long accountId;
        private Long jobDefinitionId;
        private Boolean planned;
        private Long scheduleVersion;
        private String calendarState;
    }

    @Mapper
    public interface CheckinCoveragePlanMapper extends BaseMapper<CheckinCoveragePlan> {}
}
