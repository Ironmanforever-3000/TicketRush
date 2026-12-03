package com.ticketrush.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Enables @Scheduled background tasks on API and worker profiles, never on the one-shot migrate job. */
@Configuration
@Profile("!migrate")
@EnableScheduling
public class SchedulingConfig {
}
