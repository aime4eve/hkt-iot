package com.hkt.devicehub.infrastructure.config;

import com.hkt.devicehub.application.command.DownlinkEncoder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Wiring for the command module (plan Task 4): the system {@link Clock} and
 * the {@link DownlinkEncoder} built on it. Both are plain beans instead of
 * component-scanned classes so tests can construct them with a fixed clock
 * and the production context has exactly one shared instance.
 */
@Configuration
public class CommandWiringConfig {

    @Bean
    public Clock systemClock() {
        return Clock.systemUTC();
    }

    @Bean
    public DownlinkEncoder downlinkEncoder(Clock systemClock) {
        return new DownlinkEncoder(systemClock);
    }
}
