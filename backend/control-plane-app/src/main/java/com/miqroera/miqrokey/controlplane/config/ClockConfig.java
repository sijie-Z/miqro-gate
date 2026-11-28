package com.miqroera.miqrokey.controlplane.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * The application clock, injectable so time-dependent reads can be pinned to a
 * fixed instant in tests (for example the inclusive/exclusive day boundaries of
 * the admin Virtual Key risk inventory). Production uses UTC.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
