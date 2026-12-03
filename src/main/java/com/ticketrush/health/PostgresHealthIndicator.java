package com.ticketrush.health;

import jakarta.annotation.PreDestroy;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Bounded PostgreSQL readiness HealthIndicator.
 *
 * <p>HikariCP's request-path connectionTimeout (30s) is intentionally longer than Kubernetes
 * readiness probe timeouts. Executing {@code SELECT 1} with a strict 2-second ceiling ensures
 * readiness transitions promptly to DOWN (HTTP 503) when PostgreSQL is unreachable without
 * cutting short normal pool queueing under load.</p>
 */
@Component("postgres")
public class PostgresHealthIndicator implements HealthIndicator {

    private static final int PROBE_TIMEOUT_SECONDS = 2;

    private final DataSource dataSource;
    private final ExecutorService probeExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public PostgresHealthIndicator(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Health health() {
        try {
            return CompletableFuture.supplyAsync(this::probeDatabase, probeExecutor)
                    .get(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            return Health.down()
                    .withDetail("database", "PostgreSQL")
                    .withDetail("error", "Readiness check timed out after " + PROBE_TIMEOUT_SECONDS + "s")
                    .build();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Health.down(ex).withDetail("database", "PostgreSQL").build();
        } catch (Exception ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            return Health.down(cause).withDetail("database", "PostgreSQL").build();
        }
    }

    private Health probeDatabase() {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 1")) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SECONDS);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getInt(1) == 1) {
                    return Health.up()
                            .withDetail("database", "PostgreSQL")
                            .withDetail("validationQuery", "SELECT 1")
                            .build();
                }
                return Health.down()
                        .withDetail("database", "PostgreSQL")
                        .withDetail("error", "Unexpected SELECT 1 result")
                        .build();
            }
        } catch (Exception ex) {
            return Health.down(ex).withDetail("database", "PostgreSQL").build();
        }
    }

    @PreDestroy
    public void shutdown() {
        probeExecutor.shutdownNow();
    }
}
