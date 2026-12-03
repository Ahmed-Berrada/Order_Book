package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.CommandObserver;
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

    @Bean(destroyMethod = "close")
    MatchingService matchingService(LobProperties properties, ObjectProvider<MeterRegistry> registry)
            throws IOException {
        properties.traderIds();                 // AC-016: a trader configured twice under its member stops the venue
        properties.fixMemberIds();              // and so does a CompID configured twice
        MeterRegistry meters = registry.getIfAvailable();
        return MatchingService.start(properties.dataDirectory(), properties.instrumentConfigs(),
                new JournalOptions(properties.fsync(), properties.snapshotInterval(),
                        properties.journalSeal() == null ? null : properties.journalSeal().sealing(),
                        properties.replication() == null ? null : properties.replication().target()),
                TimeSource.system(), properties.queueCapacity(),
                meters == null ? CommandObserver.NONE : new MicrometerCommandObserver(meters),
                properties.throttle().limits(), properties.memberThrottles(), properties.restrictedInstruments(),
                properties.creditLimits(), properties.traderCreditLimits(), properties.traderThrottles());
    }
}
