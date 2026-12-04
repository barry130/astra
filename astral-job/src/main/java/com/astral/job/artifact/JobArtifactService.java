package com.astral.job.artifact;

import com.astral.auth.security.PermissionChecker;
import com.astral.common.exception.BusinessException;
import com.astral.dao.entity.JobArtifact;
import com.astral.dao.entity.JobAttempt;
import com.astral.dao.entity.JobDefinition;
import com.astral.dao.entity.JobExecution;
import com.astral.dao.mapper.JobArtifactMapper;
import com.astral.job.api.JobArtifactStorage;
import com.astral.job.api.JobContext;
import com.astral.job.api.JobOwnerPolicy;
import com.astral.job.config.JobPolicyRules;
import com.astral.job.database.JobTransactionTemplate;
import com.astral.job.schedule.JobScheduleService;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Private artifact ledger. Every remote operation runs after its database transaction has committed. */
@Service
public final class JobArtifactService {
    private static final Logger LOG = LoggerFactory.getLogger(JobArtifactService.class);
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "CANCELLED", "SKIPPED");
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final JobArtifactMapper artifacts;
    private final JobScheduleService schedules;
    private final PermissionChecker permissions;
    private final JsonMapper json;
    private final TransactionTemplate transactions;
    private final ObjectProvider<JobArtifactStorage> storageProviders;
    private final ObjectProvider<JobOwnerPolicy> owners;
    private final ObjectProvider<ReferencePolicy> referencePolicies;

    public JobArtifactService(
            JdbcTemplate jdbc,
            JobArtifactMapper artifacts,
            JobScheduleService schedules,
            PermissionChecker permissions,
            JsonMapper json,
            PlatformTransactionManager manager,
            ObjectProvider<JobArtifactStorage> storageProviders,
            ObjectProvider<JobOwnerPolicy> owners,
            ObjectProvider<ReferencePolicy> referencePolicies) {
        this.jdbc = jdbc;
        this.artifacts = artifacts;
        this.schedules = schedules;
        this.permissions = permissions;
        this.json = json;
        this.storageProviders = storageProviders;
        this.owners = owners;
        this.referencePolicies = referencePolicies;
        this.transactions = new JobTransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transactions.setTimeout(5);
    }

    /** Plugin-owned ledgers supply their own reference query. Missing plugin protection fails closed during cleanup. */
    public interface ReferencePolicy {
        String namespace();

        boolean hasLiveReferences(Reference reference);
    }

    public record Reference(long artifactId, long executionId, long attemptId, String artifactKey) {}

    public record View(
            String artifactId,
            String executionId,
            String attemptId,
            String mime,
            long sizeBytes,
            String sha256,
            String state,
            String expiresAt) {}

    public record DeleteLease(
            long artifactId,
            long executionId,
            long attemptId,
            String ownerNamespace,
            String artifactKey,
            String ownerId,
            long epoch,
            Instant leaseUntil,
            JobArtifactStorage.Upload upload) {}

    public record CleanupResult(int scanned, int deleted, int protectedCount, int failed) {}

    public record Cursor(LocalDateTime expiresAt, long id) {
        public Cursor {
            if (expiresAt == null || id < 1) throw new IllegalArgumentException("Invalid artifact cursor");
        }
    }

    public record CleanupPage(
            int scanned,
            int deleted,
            int protectedCount,
            int failed,
            Cursor nextCursor,
            boolean hasMore,
            LocalDateTime retryAt) {}

    private record CleanupCandidate(
            long id, LocalDateTime dueAt, String state, LocalDateTime nextCleanupAt, String ownerId) {}

    private static final class RuntimeFenceFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final RuntimeException original;

        private RuntimeFenceFailure(RuntimeException original) {
            super(original);
            this.original = original;
        }
    }

    private record Parents(JobDefinition definition, JobExecution execution, JobOwnerPolicy owner) {}

    private record Pending(
            JobArtifact artifact,
            JobArtifactStorage.UploadRequest request,
            JobArtifactStorage.Upload upload,
            boolean newUpload) {}

    /** Called by a registered handler using its captured, fenced capability; never fabricates an admin session. */
    public View create(JobContext context, String artifactKey, String mime, byte[] content) {
        requireNoTransaction();
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(content, "content");
        if (content.length > MAX_BYTES)
            throw new IllegalArgumentException("Artifact exceeds its eight MiB content budget");
        JobArtifactStorage.UploadRequest input = new JobArtifactStorage.UploadRequest(
                new JobArtifactStorage.Principal(
                        namespace(context), context.executionId(), context.attemptId(), artifactKey),
                mime,
                content.length,
                digest(content));
        context.checkActive();
        Pending pending = localTx(tx -> {
            Parents parents = lockParents(context.executionId());
            JobExecution execution = parents.execution();
            verifyCapability(context, execution);
            if (!parents.definition()
                    .getOwnerNamespace()
                    .equals(input.principal().ownerNamespace())) throw new BusinessException("JOB_OWNER_MISMATCH");
            List<JobArtifact> prior = jdbc.query(
                    "SELECT * FROM job_artifact WHERE artifact_key=? FOR UPDATE",
                    BeanPropertyRowMapper.newInstance(JobArtifact.class),
                    artifactKey);
            if (!prior.isEmpty()) {
                JobArtifact row = prior.getFirst();
                requireIdentity(row, input);
                if ("DELETING".equals(row.getState()) || "DELETED".equals(row.getState()))
                    throw new BusinessException("ARTIFACT_NOT_AVAILABLE");
                return new Pending(row, input, upload(row), false);
            }
            JobArtifact row = new JobArtifact();
            row.setArtifactKey(artifactKey);
            row.setExecutionId(context.executionId());
            row.setAttemptId(context.attemptId());
            row.setOwnerNamespace(parents.definition().getOwnerNamespace());
            row.setMime(mime);
            row.setSizeBytes((long) content.length);
            row.setSha256(input.sha256());
            row.setState("UPLOADING");
            int days = artifactDays(execution);
            LocalDateTime now = now();
            row.setExpiresAt(days == 0 ? null : now.plusDays(days));
            row.setNextCleanupAt(now.plusHours(1));
            row.setCleanupAttempts(0);
            row.setDeleteEpoch(0L);
            row.setVersion(1);
            artifacts.insert(row);
            JobArtifactStorage.Upload prepared = storage().begin(input);
            jdbc.update(
                    "UPDATE job_artifact SET upload_ref=?,object_ref=?,storage_public_id=?,locator_json=?,version=version+1,update_time=? WHERE id=?",
                    prepared.uploadRef(),
                    prepared.locator().objectKey(),
                    prepared.locator().storagePublicId(),
                    json.writeValueAsString(prepared),
                    now,
                    row.getId());
            row.setUploadRef(prepared.uploadRef());
            row.setObjectRef(prepared.locator().objectKey());
            row.setStoragePublicId(prepared.locator().storagePublicId());
            row.setLocatorJson(json.writeValueAsString(prepared));
            return new Pending(row, input, prepared, true);
        });
        if ("AVAILABLE".equals(pending.artifact().getState())) return view(pending.artifact());
        if (!pending.newUpload())
            return recoverUpload(pending.artifact().getId())
                    .orElseThrow(() -> new BusinessException("ARTIFACT_UPLOAD_PENDING"));
        // All content is local and bounded. The durable upload reference was committed before any external I/O.
        try {
            context.checkActive();
            storage().put(input, pending.upload(), content);
            JobArtifactStorage.Verified verified = storage()
                    .verify(input, pending.upload())
                    .orElseThrow(() -> new IllegalStateException("Uploaded object is absent"));
            verifyContent(input, pending.upload(), verified);
            return localTx(tx -> {
                Parents current = lockParents(context.executionId());
                verifyCapability(context, current.execution());
                JobArtifact row = lockArtifact(pending.artifact().getId());
                requireIdentity(row, input);
                if (!"UPLOADING".equals(row.getState())) throw new BusinessException("ARTIFACT_NOT_AVAILABLE");
                storage().completeUpload(principal(row), verified);
                jdbc.update(
                        "UPDATE job_artifact SET state='AVAILABLE',locator_json=?,next_cleanup_at=NULL,version=version+1,update_time=? WHERE id=? AND state='UPLOADING'",
                        json.writeValueAsString(
                                new JobArtifactStorage.Upload(pending.upload().uploadRef(), verified.locator(), true)),
                        now(),
                        row.getId());
                row.setState("AVAILABLE");
                return view(row);
            });
        } catch (RuntimeException failure) {
            // Leave a durable UPLOADING record: a late successful PUT must be verified or deleted, never silently
            // orphaned.
            deferUpload(pending.artifact().getId(), context.executionId());
            throw failure;
        }
    }

    public View metadata(long executionId, long artifactId) {
        return localTx(tx -> {
            Parents parents = lockParents(executionId);
            authorizeRead(parents);
            JobArtifact row = lockArtifact(artifactId);
            requireExecution(row, executionId);
            return view(row);
        });
    }

    /** Only this method exposes a temporary private read capability, after both namespace/run and artifact authorization. */
    public JobArtifactStorage.PrivateRead read(long executionId, long artifactId) {
        requireNoTransaction();
        JobArtifact row = localTx(tx -> {
            Parents parents = lockParents(executionId);
            authorizeRead(parents);
            JobArtifact artifact = lockArtifact(artifactId);
            requireExecution(artifact, executionId);
            if (!"AVAILABLE".equals(artifact.getState())) throw new BusinessException("ARTIFACT_NOT_AVAILABLE");
            return artifact;
        });
        JobArtifactStorage.PrivateRead result =
                storage().read(principal(row), upload(row).locator(), Duration.ofSeconds(60));
        Instant now = Instant.now();
        if (result.expiresAt().isAfter(now.plusSeconds(60))
                || !result.expiresAt().isAfter(now))
            throw new IllegalStateException("Artifact store issued an invalid private read lifetime");
        return result;
    }

    /** A writer must persist its log/operation/audit reference inside this callback and the same existing transaction.
     * The shared Execution parent serializes it against DELETING; callbacks perform database work only. */
    public <T> T withAvailableReferenceInTransaction(long executionId, long artifactId, Function<Reference, T> writer) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Artifact references require the caller transaction");
        Objects.requireNonNull(writer, "writer");
        lockParents(executionId);
        JobArtifact row = lockArtifact(artifactId);
        requireExecution(row, executionId);
        if (!"AVAILABLE".equals(row.getState())) throw new BusinessException("ARTIFACT_NOT_AVAILABLE");
        return writer.apply(new Reference(row.getId(), row.getExecutionId(), row.getAttemptId(), row.getArtifactKey()));
    }

    /** Claims no more than one expired artifact. UNKNOWN/active/pending evidence protection precedes expiry checks. */
    public Optional<DeleteLease> claimDelete(long artifactId, String ownerId) {
        if (ownerId == null || ownerId.isBlank() || ownerId.length() > 64)
            throw new IllegalArgumentException("Invalid artifact cleanup owner");
        return Optional.ofNullable(
                localTx(tx -> claimLocked(artifactId, ownerId).lease()));
    }

    private record Claim(DeleteLease lease, LocalDateTime retryAt) {}

    private Claim claimLocked(long artifactId, String ownerId) {
        JobArtifact hint = artifact(artifactId);
        Parents parents = lockParents(hint.getExecutionId());
        JobArtifact row = lockArtifact(artifactId);
        LocalDateTime now = now();
        boolean uploadOrphan = ("UPLOADING".equals(row.getState())
                        || "DELETING".equals(row.getState()) && !upload(row).putConfirmed())
                && row.getCreateTime().plusHours(1).isBefore(now);
        if (protectedReference(parents.execution(), row, now)
                || !uploadOrphan
                        && (row.getExpiresAt() == null || row.getExpiresAt().isAfter(now))
                || "DELETED".equals(row.getState())
                || row.getDeleteLeaseUntil() != null
                        && row.getDeleteLeaseUntil().isAfter(now)
                || "UPLOADING".equals(row.getState())
                        && row.getCreateTime().plusHours(1).isAfter(now)) return new Claim(null, null);
        if (row.getNextCleanupAt() != null && row.getNextCleanupAt().isAfter(now))
            return new Claim(null, row.getNextCleanupAt());
        if (row.getLocatorJson() == null || row.getLocatorJson().isBlank())
            throw new IllegalStateException("Artifact has no recoverable object locator");
        long epoch = row.getDeleteEpoch() == null ? 1 : Math.addExact(row.getDeleteEpoch(), 1);
        int attempts = row.getCleanupAttempts() == null ? 1 : Math.addExact(row.getCleanupAttempts(), 1);
        jdbc.update(
                "UPDATE job_artifact SET state='DELETING',delete_owner=?,delete_epoch=?,delete_lease_until=?,cleanup_attempts=?,version=version+1,update_time=? WHERE id=?",
                ownerId,
                epoch,
                now.plusSeconds(60),
                attempts,
                now,
                row.getId());
        // Storage hook is database-only; the cleanup runtime fence was checked before entering this transaction.
        storage().beginDeletion(principal(row), upload(row).locator());
        return new Claim(
                new DeleteLease(
                        row.getId(),
                        row.getExecutionId(),
                        row.getAttemptId(),
                        row.getOwnerNamespace(),
                        row.getArtifactKey(),
                        ownerId,
                        epoch,
                        now.plusSeconds(60).toInstant(ZoneOffset.UTC),
                        upload(row)),
                null);
    }

    /** A confirmed missing remote object is idempotent success. Local metadata is not unbound before the epoch fence. */
    public boolean delete(DeleteLease lease) {
        return delete(lease, () -> {});
    }

    private boolean delete(DeleteLease lease, Runnable checkpoint) {
        requireNoTransaction();
        checkpoint.run();
        Objects.requireNonNull(lease, "lease");
        JobArtifact authoritative = localTx(tx -> {
            JobArtifact hint = artifact(lease.artifactId());
            Parents parents = lockParents(hint.getExecutionId());
            JobArtifact row = lockArtifact(lease.artifactId());
            return matches(row, lease, now()) && !protectedReference(parents.execution(), row, now()) ? row : null;
        });
        if (authoritative == null) return false;
        checkpoint.run();
        JobArtifactStorage.DeleteStatus outcome;
        try {
            outcome = storage()
                    .delete(principal(authoritative), upload(authoritative).locator());
        } catch (RuntimeException unavailable) {
            deferDelete(lease);
            return false;
        }
        if (outcome != JobArtifactStorage.DeleteStatus.CONFIRMED_ABSENT) {
            deferDelete(lease);
            return false;
        }
        checkpoint.run();
        return localTx(tx -> {
            JobArtifact hint = artifact(lease.artifactId());
            Parents parents = lockParents(hint.getExecutionId());
            JobArtifact row = lockArtifact(lease.artifactId());
            if (!matches(row, lease, now()) || protectedReference(parents.execution(), row, now())) return false;
            if (!upload(row).putConfirmed()) {
                // A timed-out PUT may still create the object after a 404. Preserve this durable tombstone and rescan.
                jdbc.update(
                        "UPDATE job_artifact SET delete_owner=NULL,delete_lease_until=NULL,next_cleanup_at=?,version=version+1,update_time=? WHERE id=? AND delete_epoch=?",
                        now().plusMinutes(5),
                        now(),
                        row.getId(),
                        lease.epoch());
                return false;
            }
            storage().completeDeletion(principal(row), upload(row).locator());
            int changed = jdbc.update(
                    "UPDATE job_artifact SET state='DELETED',storage_public_id=NULL,delete_owner=NULL,delete_lease_until=NULL,next_cleanup_at=NULL,version=version+1,update_time=? WHERE id=? AND state='DELETING' AND delete_owner=? AND delete_epoch=?",
                    now(),
                    row.getId(),
                    lease.ownerId(),
                    lease.epoch());
            return changed == 1;
        });
    }

    /** Compatibility single-page API. Runtime callers persist the cursor returned by the overload below. */
    public CleanupResult cleanupDue(String ownerId, int limit) {
        CleanupPage page = cleanupDue(ownerId, null, limit, () -> {});
        return new CleanupResult(page.scanned(), page.deleted(), page.protectedCount(), page.failed());
    }

    /** Stable effective expiry + id paging advances past protected records, never past a failed candidate.
     * retryAt represents a known deferred retry; it retains the cursor before that record without spinning. */
    public CleanupPage cleanupDue(String ownerId, Cursor after, int limit, Runnable checkpoint) {
        requireNoTransaction();
        Objects.requireNonNull(checkpoint, "checkpoint");
        if (ownerId == null || ownerId.isBlank() || ownerId.length() > 64 || limit < 1 || limit > 1000)
            throw new IllegalArgumentException("Invalid artifact cleanup page");
        checkpoint.run();
        LocalDateTime cutoff = localTx(tx -> now());
        List<Object> args = new ArrayList<>();
        args.add(cutoff);
        if (after != null) {
            args.add(after.expiresAt());
            args.add(after.id());
        }
        args.add(limit + 1);
        String candidateSql = after == null ? """
                  SELECT id,effective_due,state,next_cleanup_at,delete_owner
                  FROM (SELECT id,
                               CASE WHEN locator_json::jsonb->>'putConfirmed'='true' THEN expires_at
                                    ELSE LEAST(expires_at,create_time+INTERVAL '1 hour') END AS effective_due,
                               state,next_cleanup_at,delete_owner
                        FROM job_artifact WHERE state<>'DELETED') due
                  WHERE effective_due IS NOT NULL AND effective_due<=?
                  ORDER BY effective_due,id LIMIT ?
                  """ : """
                  SELECT id,effective_due,state,next_cleanup_at,delete_owner
                  FROM (SELECT id,
                               CASE WHEN locator_json::jsonb->>'putConfirmed'='true' THEN expires_at
                                    ELSE LEAST(expires_at,create_time+INTERVAL '1 hour') END AS effective_due,
                               state,next_cleanup_at,delete_owner
                        FROM job_artifact WHERE state<>'DELETED') due
                  WHERE effective_due IS NOT NULL AND effective_due<=? AND (effective_due,id)>(?,?)
                  ORDER BY effective_due,id LIMIT ?
                  """;
        List<CleanupCandidate> candidates = localTx(tx -> jdbc.query(
                candidateSql,
                (row, n) -> new CleanupCandidate(
                        row.getLong("id"),
                        row.getObject("effective_due", LocalDateTime.class),
                        row.getString("state"),
                        row.getObject("next_cleanup_at", LocalDateTime.class),
                        row.getString("delete_owner")),
                args.toArray()));
        int scanned = 0, deleted = 0, protectedCount = 0;
        Cursor next = after;
        Runnable fenced = () -> {
            try {
                checkpoint.run();
            } catch (RuntimeException failure) {
                throw new RuntimeFenceFailure(failure);
            }
        };
        for (CleanupCandidate candidate : candidates.subList(0, Math.min(limit, candidates.size()))) {
            checkpoint.run();
            scanned++;
            try {
                Claim claim = localTx(tx -> claimLocked(candidate.id(), ownerId));
                if (claim.retryAt() != null)
                    return new CleanupPage(scanned, deleted, protectedCount, 0, next, true, claim.retryAt());
                if (claim.lease() == null) protectedCount++;
                else if (delete(claim.lease(), fenced)) deleted++;
                else return new CleanupPage(scanned, deleted, protectedCount, 1, next, true, null);
                next = new Cursor(candidate.dueAt(), candidate.id());
            } catch (RuntimeFenceFailure lost) {
                throw lost.original;
            } catch (RuntimeException unavailable) {
                LOG.warn(
                        "Artifact cleanup deferred: id={}, cause={}",
                        candidate.id(),
                        unavailable.getClass().getSimpleName());
                return new CleanupPage(scanned, deleted, protectedCount, 1, next, true, null);
            }
        }
        return new CleanupPage(scanned, deleted, protectedCount, 0, next, candidates.size() > limit, null);
    }

    /** Reconcile an uploaded-but-not-registered object from its stable upload and object references. No re-upload occurs. */
    public Optional<View> recoverUpload(long artifactId) {
        requireNoTransaction();
        Pending pending = localTx(tx -> {
            JobArtifact hint = artifact(artifactId);
            lockParents(hint.getExecutionId());
            JobArtifact row = lockArtifact(artifactId);
            if (!"UPLOADING".equals(row.getState())) return null;
            return new Pending(
                    row,
                    new JobArtifactStorage.UploadRequest(
                            principal(row), row.getMime(), row.getSizeBytes(), row.getSha256()),
                    upload(row),
                    false);
        });
        if (pending == null) return Optional.empty();
        Optional<JobArtifactStorage.Verified> found = storage().verify(pending.request(), pending.upload());
        if (found.isEmpty()) return Optional.empty();
        verifyContent(pending.request(), pending.upload(), found.get());
        return Optional.ofNullable(localTx(tx -> {
            lockParents(pending.artifact().getExecutionId());
            JobArtifact row = lockArtifact(artifactId);
            if (!"UPLOADING".equals(row.getState())
                    || !Objects.equals(row.getVersion(), pending.artifact().getVersion())
                    || !Objects.equals(row.getDeleteEpoch(), pending.artifact().getDeleteEpoch())
                    || !upload(row).equals(pending.upload())) return null;
            storage().completeUpload(principal(row), found.get());
            jdbc.update(
                    "UPDATE job_artifact SET state='AVAILABLE',locator_json=?,next_cleanup_at=NULL,version=version+1,update_time=? WHERE id=?",
                    json.writeValueAsString(new JobArtifactStorage.Upload(
                            pending.upload().uploadRef(),
                            found.get().locator(),
                            pending.upload().putConfirmed())),
                    now(),
                    row.getId());
            row.setState("AVAILABLE");
            return view(row);
        }));
    }

    private Parents lockParents(long executionId) {
        JobExecution hint = one(JobExecution.class, "SELECT * FROM job_execution WHERE id=?", executionId);
        if (hint == null) throw new BusinessException("JOB_EXECUTION_NOT_FOUND");
        schedules.lockExecutionCoordination(hint);
        JobDefinition definition =
                one(JobDefinition.class, "SELECT * FROM job_definition WHERE id=? FOR UPDATE", hint.getDefinitionId());
        if (definition == null) throw new BusinessException("JOB_DEFINITION_NOT_FOUND");
        schedules.lockExecutionTrigger(hint);
        JobOwnerPolicy owner = owner(definition.getOwnerNamespace());
        if (owner != null) owner.lockExecutionParents(identity(hint));
        JobExecution execution =
                one(JobExecution.class, "SELECT * FROM job_execution WHERE id=? FOR UPDATE", executionId);
        if (execution == null) throw new BusinessException("JOB_EXECUTION_NOT_FOUND");
        return new Parents(definition, execution, owner);
    }

    private void verifyCapability(JobContext capability, JobExecution execution) {
        JobAttempt attempt =
                one(JobAttempt.class, "SELECT * FROM job_attempt WHERE id=? FOR UPDATE", capability.attemptId());
        LocalDateTime now = now();
        boolean reconciliation = capability.reconciliation();
        if (attempt == null
                || !Objects.equals(attempt.getExecutionId(), execution.getId())
                || !"RUNNING".equals(attempt.getState())
                || attempt.getOwnerEpoch() != capability.ownerEpoch()
                || !Objects.equals(
                        attempt.getOwnerId(), reconciliation ? execution.getReconcileOwner() : execution.getOwnerId())
                || !(reconciliation ? "RECONCILE" : "EXECUTE").equals(attempt.getKind())
                || !attempt.getAttemptDeadlineAt().isAfter(now)
                || !(reconciliation ? "UNKNOWN" : "RUNNING").equals(execution.getState())
                || (reconciliation ? execution.getReconcileEpoch() : execution.getOwnerEpoch())
                        != capability.ownerEpoch()
                || (reconciliation ? execution.getReconcileLeaseUntil() : execution.getLeaseUntil()) == null
                || !(reconciliation ? execution.getReconcileLeaseUntil() : execution.getLeaseUntil()).isAfter(now))
            throw new BusinessException("JOB_LEASE_LOST");
    }

    private boolean protectedReference(JobExecution execution, JobArtifact row, LocalDateTime now) {
        if (!TERMINAL.contains(execution.getState())
                || Boolean.TRUE.equals(execution.getHasPendingEffects())
                || "OPEN".equals(execution.getLogState())) return true;
        Integer pending = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_attempt WHERE execution_id=? AND state IN ('RUNNING','UNKNOWN')",
                Integer.class,
                execution.getId());
        if (pending != null && pending > 0) return true;
        Integer pendingEvents = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_outbox o WHERE o.aggregate_type='JOB_EXECUTION' AND o.aggregate_id=? AND (o.state NOT IN ('SENT','PARTIAL') OR o.finished_at IS NULL OR EXISTS(SELECT 1 FROM job_event_delivery d WHERE d.event_id=o.event_id AND (d.state NOT IN ('SUCCEEDED','FAILED_FINAL','SKIPPED') OR d.quota_state IN ('RESERVED','RELEASE_PENDING','CONSUME_PENDING'))) OR EXISTS(SELECT 1 FROM job_alert_bucket b WHERE b.state='OPEN' AND (b.first_event_id=o.event_id OR b.last_event_id=o.event_id)))",
                Integer.class,
                execution.getId());
        if (pendingEvents != null && pendingEvents > 0) return true;
        Integer references = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_artifact WHERE id<>? AND state<>'DELETED' AND (storage_public_id=? OR object_ref=?)",
                Integer.class,
                row.getId(),
                row.getStoragePublicId(),
                row.getObjectRef());
        if (references != null && references > 0) return true;
        Integer logs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_run_log WHERE artifact_id=? AND (expires_at IS NULL OR expires_at>?)",
                Integer.class,
                row.getId(),
                now);
        if (logs != null && logs > 0) return true;
        String variables = json.writeValueAsString(Map.of(
                "reference",
                "artifact:" + row.getId(),
                "id",
                row.getId(),
                "idString",
                row.getId().toString()));
        Integer audit = jdbc.queryForObject(
                "SELECT COUNT(*) FROM job_audit_event WHERE (expires_at IS NULL OR expires_at>?) AND (jsonb_path_exists(COALESCE(NULLIF(evidence_refs,'')::jsonb,'[]'::jsonb),'$.** ? (@ == $reference)',?::jsonb) OR jsonb_path_exists(COALESCE(NULLIF(change_summary_json,'')::jsonb,'{}'::jsonb),'$.** ? (@ == $reference)',?::jsonb) OR jsonb_path_exists(COALESCE(NULLIF(change_summary_json,'')::jsonb,'{}'::jsonb),'$.**.artifactId ? (@ == $id || @ == $idString)',?::jsonb))",
                Integer.class,
                now,
                variables,
                variables,
                variables);
        if (audit != null && audit > 0) return true;
        List<ReferencePolicy> policies = referencePolicies
                .orderedStream()
                .filter(policy -> row.getOwnerNamespace().equals(policy.namespace()))
                .toList();
        if (!"system".equals(row.getOwnerNamespace()) && policies.isEmpty()) return true;
        Reference referenceRow =
                new Reference(row.getId(), row.getExecutionId(), row.getAttemptId(), row.getArtifactKey());
        return policies.stream().anyMatch(policy -> policy.hasLiveReferences(referenceRow));
    }

    private void authorizeRead(Parents parents) {
        permissions.require("admin:job:execution:view");
        if (parents.owner() != null)
            parents.owner().authorize("VIEW", parents.definition().getId());
        if ("checkin".equals(parents.definition().getOwnerNamespace())) {
            permissions.require("admin:checkin:run:view");
            permissions.require("admin:checkin:artifact:view");
        }
    }

    private void deferUpload(long id, long executionId) {
        localTxVoid(tx -> {
            lockParents(executionId);
            JobArtifact row = lockArtifact(id);
            if ("UPLOADING".equals(row.getState()))
                jdbc.update(
                        "UPDATE job_artifact SET next_cleanup_at=COALESCE(next_cleanup_at,?),version=version+1,update_time=? WHERE id=?",
                        now().plusHours(1),
                        now(),
                        id);
        });
    }

    private void deferDelete(DeleteLease lease) {
        localTxVoid(tx -> {
            lockParents(lease.executionId());
            JobArtifact row = lockArtifact(lease.artifactId());
            if (!matches(row, lease, now())) return;
            long delay = Math.min(3600, 30L << Math.min(row.getCleanupAttempts(), 6));
            jdbc.update(
                    "UPDATE job_artifact SET delete_owner=NULL,delete_lease_until=NULL,next_cleanup_at=?,version=version+1,update_time=? WHERE id=? AND delete_epoch=?",
                    now().plusSeconds(delay),
                    now(),
                    row.getId(),
                    lease.epoch());
        });
    }

    private JobArtifact artifact(long id) {
        JobArtifact row = one(JobArtifact.class, "SELECT * FROM job_artifact WHERE id=?", id);
        if (row == null) throw new BusinessException("ARTIFACT_NOT_FOUND");
        return row;
    }

    private JobArtifact lockArtifact(long id) {
        JobArtifact row = one(JobArtifact.class, "SELECT * FROM job_artifact WHERE id=? FOR UPDATE", id);
        if (row == null) throw new BusinessException("ARTIFACT_NOT_FOUND");
        return row;
    }

    private JobArtifactStorage storage() {
        List<JobArtifactStorage> candidates = storageProviders.orderedStream().toList();
        if (candidates.size() != 1) throw new BusinessException("ARTIFACT_STORE_UNAVAILABLE");
        return candidates.getFirst();
    }

    private JobOwnerPolicy owner(String namespace) {
        List<JobOwnerPolicy> candidates = owners.orderedStream()
                .filter(policy -> namespace.equals(policy.namespace()))
                .toList();
        if (candidates.size() > 1) throw new IllegalStateException("Duplicate owner policy");
        if (candidates.isEmpty() && !"system".equals(namespace)) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        return candidates.isEmpty() ? null : candidates.getFirst();
    }

    private JobArtifactStorage.Upload upload(JobArtifact row) {
        if (row.getLocatorJson() == null) throw new IllegalStateException("Artifact upload locator missing");
        return json.readValue(row.getLocatorJson(), JobArtifactStorage.Upload.class);
    }

    private static JobArtifactStorage.Principal principal(JobArtifact row) {
        return new JobArtifactStorage.Principal(
                row.getOwnerNamespace(), row.getExecutionId(), row.getAttemptId(), row.getArtifactKey());
    }

    private static void requireExecution(JobArtifact row, long executionId) {
        if (row.getExecutionId() != executionId) throw new BusinessException("ARTIFACT_NOT_FOUND");
    }

    private static void requireIdentity(JobArtifact row, JobArtifactStorage.UploadRequest request) {
        if (row.getExecutionId() != request.principal().executionId()
                || row.getAttemptId() != request.principal().attemptId()
                || !row.getOwnerNamespace().equals(request.principal().ownerNamespace())
                || !row.getMime().equals(request.mime())
                || row.getSizeBytes() != request.sizeBytes()
                || !row.getSha256().equals(request.sha256())) throw new BusinessException("ARTIFACT_IDENTITY_CONFLICT");
    }

    private static void verifyContent(
            JobArtifactStorage.UploadRequest expected,
            JobArtifactStorage.Upload upload,
            JobArtifactStorage.Verified actual) {
        JobArtifactStorage.Locator planned = upload.locator(), verified = actual.locator();
        JobArtifactStorage.Locator identity = new JobArtifactStorage.Locator(
                verified.provider(),
                verified.configId(),
                verified.configVersion(),
                verified.bucket(),
                verified.objectKey(),
                planned.objectVersion(),
                verified.storagePublicId(),
                verified.configFingerprint());
        if (!planned.equals(identity)
                || planned.objectVersion() != null && !planned.objectVersion().equals(verified.objectVersion())
                || expected.sizeBytes() != actual.sizeBytes()
                || !expected.sha256().equals(actual.sha256()))
            throw new IllegalStateException("Artifact integrity verification failed");
    }

    private boolean matches(JobArtifact row, DeleteLease lease, LocalDateTime now) {
        return row.getId() == lease.artifactId()
                && row.getExecutionId() == lease.executionId()
                && row.getAttemptId() == lease.attemptId()
                && row.getOwnerNamespace().equals(lease.ownerNamespace())
                && row.getArtifactKey().equals(lease.artifactKey())
                && upload(row).equals(lease.upload())
                && "DELETING".equals(row.getState())
                && lease.ownerId().equals(row.getDeleteOwner())
                && Objects.equals(row.getDeleteEpoch(), lease.epoch())
                && row.getDeleteLeaseUntil() != null
                && row.getDeleteLeaseUntil().toInstant(ZoneOffset.UTC).equals(lease.leaseUntil())
                && row.getDeleteLeaseUntil().isAfter(now);
    }

    private int artifactDays(JobExecution execution) {
        Map<String, Object> retention = json.readValue(execution.getRetentionSnapshotJson(), OBJECT);
        return JobPolicyRules.integer(retention, "artifactDays", 0, 3650);
    }

    private String namespace(JobContext context) {
        List<String> values = jdbc.queryForList(
                "SELECT d.owner_namespace FROM job_execution e JOIN job_definition d ON d.id=e.definition_id WHERE e.id=?",
                String.class,
                context.executionId());
        if (values.size() != 1) throw new BusinessException("JOB_OWNER_UNAVAILABLE");
        return values.getFirst();
    }

    private View view(JobArtifact row) {
        return new View(
                row.getId().toString(),
                row.getExecutionId().toString(),
                row.getAttemptId().toString(),
                row.getMime(),
                row.getSizeBytes(),
                row.getSha256(),
                row.getState(),
                row.getExpiresAt() == null
                        ? null
                        : row.getExpiresAt().toInstant(ZoneOffset.UTC).toString());
    }

    private JobContext identity(JobExecution execution) {
        return new JobContext(
                execution.getId(),
                1,
                Math.max(1, execution.getOwnerEpoch()),
                execution.getDeadlineAt().toInstant(ZoneOffset.UTC),
                Map.of(),
                json.readValue(execution.getSnapshotJson(), OBJECT),
                false,
                new IdentityControl());
    }

    private static final class IdentityControl implements JobContext.Control {
        private static IllegalStateException denied() {
            return new IllegalStateException("An artifact identity view cannot execute a handler action");
        }

        @Override
        public void checkActive(JobContext context) {
            throw denied();
        }

        @Override
        public void beforeRead(JobContext context) {
            throw denied();
        }

        @Override
        public void reportStopped(JobContext context) {
            throw denied();
        }

        @Override
        public JobContext.Scope manage(JobContext context, AutoCloseable resource) {
            throw denied();
        }

        @Override
        public JobContext.EffectHandle prepareEffect(
                JobContext context,
                String stepId,
                JobContext.EffectKind kind,
                Map<String, Object> reference,
                java.util.function.Consumer<JobContext.EffectHandle> callback) {
            throw denied();
        }

        @Override
        public void markEffectSent(JobContext context, JobContext.EffectHandle handle, Runnable callback) {
            throw denied();
        }

        @Override
        public void confirmEffect(
                JobContext context,
                JobContext.EffectHandle handle,
                JobContext.EffectOutcome outcome,
                Map<String, Object> evidence,
                Runnable callback) {
            throw denied();
        }

        @Override
        public List<JobContext.PendingEffect> pendingEffects(JobContext context) {
            throw denied();
        }

        @Override
        public void log(JobContext context, String event, String level, Map<String, Object> details) {
            throw denied();
        }
    }

    private <T> T one(Class<T> type, String sql, Object... args) {
        List<T> rows = jdbc.query(sql, BeanPropertyRowMapper.newInstance(type), args);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private LocalDateTime now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT CURRENT_TIMESTAMP AT TIME ZONE 'UTC'", LocalDateTime.class));
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private <T> T localTx(java.util.function.Function<org.springframework.transaction.TransactionStatus, T> action) {
        return transactions.execute(status -> {
            jdbc.execute("SET LOCAL statement_timeout='500ms'");
            jdbc.execute("SET LOCAL lock_timeout='50ms'");
            return action.apply(status);
        });
    }

    private void localTxVoid(java.util.function.Consumer<org.springframework.transaction.TransactionStatus> action) {
        localTx(status -> {
            action.accept(status);
            return null;
        });
    }

    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Artifact external I/O requires no ambient transaction");
    }
}
