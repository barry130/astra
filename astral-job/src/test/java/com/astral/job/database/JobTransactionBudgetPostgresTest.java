package com.astral.job.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;

@EnabledIfSystemProperty(named = "audit.postgres.port", matches = "[0-9]+")
class JobTransactionBudgetPostgresTest {
    @Test
    void independentServiceTransactionsShareEightSlotsAndReleaseThemAfterRollback() throws Exception {
        var source = new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres",
                "astral_audit",
                "");
        var jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var entered = new CountDownLatch(8);
        var release = new CountDownLatch(1);
        List<Future<?>> holders = new ArrayList<>();
        try (var workers = Executors.newFixedThreadPool(8)) {
            try {
                for (int i = 0; i < 8; i++) {
                    holders.add(workers.submit(() -> new JobTransactionTemplate(manager).execute(status -> {
                        assertEquals(1, jdbc.queryForObject("SELECT 1", Integer.class));
                        entered.countDown();
                        try {
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                        status.setRollbackOnly();
                        return null;
                    })));
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var ninthEntered = new AtomicBoolean();
                assertThrows(
                        TransientDataAccessResourceException.class,
                        () -> new JobTransactionTemplate(manager).execute(status -> {
                            ninthEntered.set(true);
                            return jdbc.queryForObject("SELECT 1", Integer.class);
                        }));
                assertFalse(ninthEntered.get(), "A rejected slot must not run transaction work");
            } finally {
                release.countDown();
                for (Future<?> holder : holders) holder.get(10, TimeUnit.SECONDS);
            }
            Integer observed = new JobTransactionTemplate(manager)
                    .execute(status -> jdbc.queryForObject("SELECT 1", Integer.class));
            assertEquals(1, observed);
        }
    }

    @Test
    void nestedRequiredWorkUsesTheSameSlotAndRequiresNewReturnsItsIndependentSlot() {
        var source = new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + System.getProperty("audit.postgres.port") + "/postgres",
                "astral_audit",
                "");
        var jdbc = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        new JobTransactionTemplate(manager).executeWithoutResult(outer -> {
            int outerConnection = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
            new JobTransactionTemplate(manager).executeWithoutResult(inner -> {
                assertEquals(outerConnection, jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            });
            var independent = new JobTransactionTemplate(manager);
            independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            independent.executeWithoutResult(inner -> {
                assertTrue(outerConnection != jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                inner.setRollbackOnly();
            });
            assertEquals(outerConnection, jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
        });
    }
}
