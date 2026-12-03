package com.ticketrush.migration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.function.IntConsumer;

/**
 * Dedicated one-shot Flyway migration entrypoint used by the Kubernetes migration Job.
 * Prevents concurrent schema migrations across API/worker pods and exits cleanly with
 * status 0 on success or 1 on failure for Job completion semantics.
 */
@Component
@Profile("migrate")
public class FlywayMigrationRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(FlywayMigrationRunner.class);

    private final Flyway flyway;
    private final ConfigurableApplicationContext applicationContext;
    private final IntConsumer exitHandler;

    @Autowired
    public FlywayMigrationRunner(Flyway flyway, ConfigurableApplicationContext applicationContext) {
        this(flyway, applicationContext, System::exit);
    }

    FlywayMigrationRunner(Flyway flyway, ConfigurableApplicationContext applicationContext, IntConsumer exitHandler) {
        this.flyway = flyway;
        this.applicationContext = applicationContext;
        this.exitHandler = exitHandler;
    }

    @Override
    public void run(String... args) {
        int code = 1;
        try {
            log.info("Starting dedicated Flyway migration runner...");
            MigrateResult result = flyway.migrate();
            log.info("Flyway migration completed successfully: targetSchemaVersion={}, migrationsExecuted={}",
                    result.targetSchemaVersion, result.migrationsExecuted);
            code = 0;
        } catch (Exception ex) {
            log.error("Flyway migration failed; aborting release", ex);
            code = 1;
        } finally {
            int exitCode = code;
            int closedCode = applicationContext != null
                    ? SpringApplication.exit(applicationContext, () -> exitCode)
                    : exitCode;
            exitHandler.accept(closedCode);
        }
    }

    /** Defer automatic startup migration to {@link FlywayMigrationRunner} so exit codes are controlled. */
    @Configuration
    @Profile("migrate")
    static class DeferInitialFlywayConfig {
        @Bean
        FlywayMigrationStrategy flywayMigrationStrategy() {
            return flyway -> {
                // Intentionally executed inside FlywayMigrationRunner.run(...)
            };
        }
    }
}
