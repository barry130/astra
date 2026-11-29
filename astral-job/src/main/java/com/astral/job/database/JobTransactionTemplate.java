package com.astral.job.database;

import com.astral.job.metrics.JobMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import java.sql.SQLException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One node-wide transaction budget shared by dispatch, workers, delivery, artifacts and retention. */
public final class JobTransactionTemplate extends TransactionTemplate {
    private static final long serialVersionUID = 1L;
    private static final int LIMIT = 8;
    private static final Semaphore SLOTS = new Semaphore(LIMIT, true);

    public JobTransactionTemplate(PlatformTransactionManager manager) {
        super(manager);
        Gauge.builder("astral.job.database.active", SLOTS, slots -> LIMIT - slots.availablePermits())
                .register(Metrics.globalRegistry);
    }

    @Override
    public <T> T execute(TransactionCallback<T> action) {
        boolean joins = TransactionSynchronizationManager.isActualTransactionActive()
                && getPropagationBehavior() != TransactionDefinition.PROPAGATION_REQUIRES_NEW
                && getPropagationBehavior() != TransactionDefinition.PROPAGATION_NOT_SUPPORTED;
        if (joins
                && TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.getSynchronizations().stream()
                        .anyMatch(BudgetSynchronization.class::isInstance)) {
            return super.execute(action);
        }
        long waitingSince = System.nanoTime();
        try {
            if (!SLOTS.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                JobMetrics.increment("database.budget.exhausted");
                throw new TransientDataAccessResourceException("Job database transaction budget busy");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TransientDataAccessResourceException("Job database budget wait interrupted", interrupted);
        } finally {
            JobMetrics.elapsed("database.budget.wait", System.nanoTime() - waitingSince);
        }
        var lifetime = new BudgetSynchronization(System.nanoTime());
        var registered = new AtomicBoolean();
        try {
            return super.execute(status -> {
                if (TransactionSynchronizationManager.isActualTransactionActive()
                        && TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(lifetime);
                    registered.set(true);
                }
                return action.doInTransaction(status);
            });
        } catch (DataAccessException failure) {
            if (failure.getMostSpecificCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
                JobMetrics.increment("database.lock.contention");
            }
            throw failure;
        } finally {
            // A joined external transaction keeps its permit until its real commit/rollback, not this method's return.
            if (!registered.get()) lifetime.release();
        }
    }

    private static final class BudgetSynchronization implements TransactionSynchronization {
        private final long startedAt;
        private final AtomicBoolean released = new AtomicBoolean();

        private BudgetSynchronization(long startedAt) {
            this.startedAt = startedAt;
        }

        @Override
        public void afterCompletion(int status) {
            release();
        }

        private void release() {
            if (released.compareAndSet(false, true)) {
                SLOTS.release();
                JobMetrics.elapsed("database.transaction", System.nanoTime() - startedAt);
            }
        }
    }
}
