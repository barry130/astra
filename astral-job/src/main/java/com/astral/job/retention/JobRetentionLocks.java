package com.astral.job.retention;

import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.api.JobRetentionParticipant;
import com.astral.job.execution.JobExecutionKernel;
import com.astral.job.schedule.JobScheduleService;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Internal cleanup protocol. It acquires configuration parents without invoking public authorization or plugin gates. */
@Service
public final class JobRetentionLocks {
    private final JdbcTemplate jdbc;
    private final JobScheduleService schedules;
    private final ObjectProvider<JobExecutionKernel> kernels;
    private final Map<String, JobOwnerPolicy> owners;
    private final Map<String, JobRetentionParticipant> participants;

    public JobRetentionLocks(
            JdbcTemplate jdbc,
            JobScheduleService schedules,
            ObjectProvider<JobExecutionKernel> kernels,
            List<JobOwnerPolicy> owners,
            List<JobRetentionParticipant> participants) {
        this.jdbc = jdbc;
        this.schedules = schedules;
        this.kernels = kernels;
        this.owners =
                owners.stream().collect(Collectors.toUnmodifiableMap(JobOwnerPolicy::namespace, Function.identity()));
        this.participants = participants.stream()
                .collect(Collectors.toUnmodifiableMap(JobRetentionParticipant::namespace, Function.identity()));
    }

    public record ExecutionParents(JobDefinition definition, JobExecution execution) {}

    /** Same graph/all calendars/Definition/Trigger ordering as manual enqueue and generation cleanup. */
    public JobDefinition definition(long id) {
        requireTransaction();
        JobDefinition hint = one(JobDefinition.class, "SELECT * FROM job_definition WHERE id=?", id);
        if (hint == null) return null;
        schedules.graphLock(hint.getOwnerNamespace(), false);
        List<Long> calendars = jdbc.queryForList(
                "SELECT DISTINCT calendar_id FROM job_trigger WHERE definition_id=? AND calendar_id IS NOT NULL ORDER BY calendar_id",
                Long.class,
                id);
        for (long calendar : calendars) schedules.calendarLock(calendar, false);
        JobDefinition definition = one(JobDefinition.class, "SELECT * FROM job_definition WHERE id=? FOR UPDATE", id);
        if (definition == null) return null;
        jdbc.queryForList("SELECT id FROM job_trigger WHERE definition_id=? ORDER BY id FOR UPDATE", Long.class, id);
        JobRetentionParticipant participant = participants.get(definition.getOwnerNamespace());
        if (participant != null) participant.lockDefinitionParents(id);
        else if (!"system".equals(definition.getOwnerNamespace()))
            throw new IllegalStateException("Retention domain lock participant unavailable");
        return definition;
    }

    public ExecutionParents execution(long id) {
        requireTransaction();
        JobExecution hint = one(JobExecution.class, "SELECT * FROM job_execution WHERE id=?", id);
        if (hint == null) return null;
        JobDefinition definition = definition(hint.getDefinitionId());
        if (definition == null) return null;
        JobOwnerPolicy owner = owners.get(definition.getOwnerNamespace());
        if (owner != null) owner.lockExecutionParents(kernels.getObject().identityContext(hint));
        JobExecution execution = one(JobExecution.class, "SELECT * FROM job_execution WHERE id=? FOR UPDATE", id);
        return execution == null ? null : new ExecutionParents(definition, execution);
    }

    public void namespace(String namespace) {
        requireTransaction();
        schedules.graphLock(namespace, false);
    }

    private <T> T one(Class<T> type, String sql, Object... args) {
        List<T> rows = jdbc.query(sql, BeanPropertyRowMapper.newInstance(type), args);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Retention locks require a transaction");
    }
}
