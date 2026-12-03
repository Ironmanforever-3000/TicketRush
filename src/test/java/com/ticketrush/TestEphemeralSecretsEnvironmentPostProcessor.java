package com.ticketrush;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * Generates ephemeral per-JVM test secrets and H2 test datasource defaults when
 * environment variables are absent, ensuring zero hardcoded credentials or signing
 * keys exist in test YAML resources.
 */
public class TestEphemeralSecretsEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final String GENERATED_JWT_SECRET_BASE64;
    private static final String GENERATED_TICKET_SECRET;

    static {
        SecureRandom random = new SecureRandom();
        byte[] jwtBytes = new byte[32];
        random.nextBytes(jwtBytes);
        GENERATED_JWT_SECRET_BASE64 = Base64.getEncoder().encodeToString(jwtBytes);

        byte[] ticketBytes = new byte[32];
        random.nextBytes(ticketBytes);
        GENERATED_TICKET_SECRET = Base64.getUrlEncoder().withoutPadding().encodeToString(ticketBytes);
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> defaults = new HashMap<>();
        defaults.put("TEST_DB_URL", "jdbc:h2:mem:ticketrush-test;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        defaults.put("TEST_DB_USERNAME", "sa");
        defaults.put("TEST_DB_PASSWORD", "");
        defaults.put("JWT_SECRET_BASE64", GENERATED_JWT_SECRET_BASE64);
        defaults.put("TICKET_SECRET", GENERATED_TICKET_SECRET);
        environment.getPropertySources().addLast(new MapPropertySource("testEphemeralDefaults", defaults));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
