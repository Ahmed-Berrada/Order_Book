package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.marketdata.transparency.TransparencyPolicy;
import io.github.ahmedberrada.lob.service.CommandObserver;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import io.github.ahmedberrada.lob.service.MatchingService;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Starts the venue: recovers every instrument from its journal before the web server accepts
 * requests, and closes it on shutdown after the queued commands are processed (OE-007).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LobProperties.class)
class VenueConfiguration {

    /** The clock the venue's time is read from, which may step back (NTP). A test replaces it with a {@code @Primary} one. */
    @FunctionalInterface
    interface WallClock {
        long nowMicros();
    }

    @Bean
    WallClock wallClock() {
        return TimeSource.system()::nowMicros;
    }

    /**
     * The venue's clock: it stamps every command (RS-006) and decides which trade publications are due (TT-006). One
     * clock for the whole venue, never going back (the running maximum of the wall clock), so no command is stamped
     * below a horizon the trades endpoint has already served, whichever instrument it is for.
     */
    @Bean
    TimeSource venueTimeSource(WallClock wallClock) {
        return TimeSource.monotonic(wallClock::nowMicros);
    }

    /** {@code transparency} only orders the beans: a transparency setting refused stops the venue first (TT-010). */
    @Bean(destroyMethod = "close")
    MatchingService matchingService(LobProperties properties, ObjectProvider<MeterRegistry> registry,
            TimeSource timeSource, TransparencyPolicy transparency) throws IOException {
        properties.traderIds();                 // AC-016: a trader configured twice under its member stops the venue
        properties.fixMemberIds();              // and so does a CompID configured twice
        MeterRegistry meters = registry.getIfAvailable();
        return MatchingService.start(properties.dataDirectory(), properties.instrumentConfigs(),
                new JournalOptions(properties.fsync(), properties.snapshotInterval(),
                        properties.journalSeal() == null ? null : properties.journalSeal().sealing(),
                        properties.replication() == null ? null : properties.replication().target()),
                timeSource, properties.queueCapacity(),
                meters == null ? CommandObserver.NONE : new MicrometerCommandObserver(meters),
                properties.throttle().limits(), properties.memberThrottles(), properties.restrictedInstruments(),
                properties.creditLimits(), properties.traderCreditLimits(), properties.traderThrottles());
    }

    /** The venue's post-trade transparency (ADR-0029); a setting refused stops the venue (TT-010). */
    @Bean
    static TransparencyPolicy transparencyPolicy(LobProperties properties) {
        try {
            return properties.transparency().policy(properties.instrumentConfigs().stream()
                    .map(InstrumentConfig::symbol).collect(java.util.stream.Collectors.toSet()));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("lob.transparency: " + e.getMessage(), e);
        }
    }
}
