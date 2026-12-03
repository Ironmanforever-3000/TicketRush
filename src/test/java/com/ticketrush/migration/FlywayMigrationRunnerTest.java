package com.ticketrush.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FlywayMigrationRunnerTest {

    @Test
    void exitsZeroWhenMigrationsSucceed() {
        Flyway flyway = Mockito.mock(Flyway.class);
        MigrateResult result = new MigrateResult("12.4.0", "ticketrush", "public", "PostgreSQL");
        result.migrationsExecuted = 2;
        result.targetSchemaVersion = "6";
        when(flyway.migrate()).thenReturn(result);

        AtomicInteger capturedCode = new AtomicInteger(-1);
        FlywayMigrationRunner runner = new FlywayMigrationRunner(flyway, null, capturedCode::set);

        runner.run();

        verify(flyway).migrate();
        assertThat(capturedCode.get()).isZero();
    }

    @Test
    void exitsNonZeroWhenMigrationsFail() {
        Flyway flyway = Mockito.mock(Flyway.class);
        when(flyway.migrate()).thenThrow(new FlywayException("checksum mismatch"));

        AtomicInteger capturedCode = new AtomicInteger(0);
        FlywayMigrationRunner runner = new FlywayMigrationRunner(flyway, null, capturedCode::set);

        runner.run();

        verify(flyway).migrate();
        assertThat(capturedCode.get()).isEqualTo(1);
    }
}
