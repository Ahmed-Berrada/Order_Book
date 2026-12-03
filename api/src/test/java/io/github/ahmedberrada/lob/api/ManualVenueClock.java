package io.github.ahmedberrada.lob.api;

import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * The wall clock in a test's hands, under the venue's monotonic clock: it stamps commands and decides which
 * publications are due (TT-006).
 */
@TestConfiguration(proxyBeanMethods = false)
class ManualVenueClock {

    /** 2026-12-02T10:00:00Z, a Wednesday, in microseconds. */
    static final long TEN_AM = 1_796_205_600_000_000L;
    static final long HOUR = 3_600_000_000L;

    @Bean
    AtomicLong venueClock() {
        return new AtomicLong(TEN_AM);
    }

    @Bean
    @Primary
    VenueConfiguration.WallClock manualWallClock(AtomicLong venueClock) {
        return venueClock::get;
    }
}
