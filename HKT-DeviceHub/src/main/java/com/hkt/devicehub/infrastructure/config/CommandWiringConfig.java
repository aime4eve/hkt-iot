package com.hkt.devicehub.infrastructure.config;

import com.hkt.devicehub.application.command.DownlinkEncoder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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

    /**
     * MR-4 review C4: the alarm MQ send runs here, not on REST request
     * threads or the shared {@code scheduling-1}. Single worker + bounded
     * queue; a saturated queue rejects (caller leaves the row PENDING for
     * the retry sweep) instead of piling up unbounded work.
     */
    @Bean
    public Executor alarmPublishExecutor() {
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(200),
                r -> {
                    Thread t = new Thread(r, "devicehub-alarm-pub");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }
}
