package io.github.ahmedberrada.lob.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.marketdata.transparency.TradePublications;
import io.github.ahmedberrada.lob.marketdata.transparency.TransparencyPolicy;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The venue's transparency settings: checked at start-up (TT-010), and kept across a restart (TT-007). */
class TransparencyConfigurationTest {

    @TempDir
    Path directory;

    /** The publications and the endpoint, without a web server. */
    @Configuration(proxyBeanMethods = false)
    static class Publications {
        @Bean
        TradePublications tradePublications(MatchingService service, TransparencyPolicy policy,
                LobProperties properties) {
            return MarketDataConfiguration.tradePublications(service, policy, properties);
        }

        @Bean
        TradeController tradeController(MatchingService service, TradePublications publications,
                io.github.ahmedberrada.lob.journal.TimeSource time) {
            return new TradeController(service, publications, time);
        }
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
                .withUserConfiguration(VenueConfiguration.class, ManualVenueClock.class, Publications.class)
                .withPropertyValues("lob.data-directory=" + directory, "lob.fsync=OS",
                        "lob.instruments[0].symbol=AAPL", "lob.instruments[0].tick-size=0.01",
                        "lob.instruments[0].max-order-quantity=100000", "lob.instruments[0].max-price=1000.00",
                        "lob.transparency.time-zone=Europe/Paris", "lob.transparency.trading-day-end=17:30",
                        "lob.transparency.instruments[0].symbol=AAPL",
                        "lob.transparency.instruments[0].large-in-scale[0].minimum-value=1000000",
                        "lob.transparency.instruments[0].large-in-scale[0].deferral=END_OF_DAY");
    }

    @Test
    @Rulebook({"TT-007", "TT-005"})
    void aTradeDeferredBeforeARestartIsPublishedAtItsTimeAfterIt() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            MatchingService service = context.getBean(MatchingService.class);
            service.submit("AAPL", new LimitOrder(Side.SELL, 10_000, 20_000)).join();
            service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 10_000)).join();      // 1,000,000.00
            assertThat(context.getBean(TradeController.class).trades("AAPL", null, 10).join().trades()).isEmpty();
        });
        runner().run(context -> {
            AtomicLong clock = context.getBean(AtomicLong.class);
            TradeController trades = context.getBean(TradeController.class);
            clock.set(Instant.parse("2026-12-02T16:30:00Z").toEpochMilli() * 1_000);         // 17:30 in Paris
            assertThat(trades.trades("AAPL", null, 10).join().trades()).isEmpty();
            clock.addAndGet(1);
            TradesResponse response = trades.trades("AAPL", null, 10).join();
            assertThat(response.trades()).singleElement().satisfies(trade -> {
                assertThat(trade.publicationTime()).isEqualTo(Instant.parse("2026-12-02T16:30:00Z"));
                assertThat(trade.flags()).containsExactly("LRGS");
                assertThat(trade.instrumentIdType()).isEqualTo("SYMBOL");
                assertThat(trade.venue()).isEqualTo("XLOB");
            });
        });
    }

    @Test
    @Rulebook({"TT-007", "TT-004"})
    void aDatedChangeAppliesFromItsDateAndLeavesTheTradesBeforeItAsPublished() {
        runner().run(context -> {
            MatchingService service = context.getBean(MatchingService.class);
            service.submit("AAPL", new LimitOrder(Side.SELL, 10_000, 20_000)).join();
            service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 10_000)).join();      // 1,000,000.00
        });
        // restarted with the thresholds recalibrated from the next day
        runner().withPropertyValues("lob.transparency.changes[0].effective-from=2026-12-03",
                "lob.transparency.changes[0].trading-day-end=17:00",
                "lob.transparency.changes[0].instruments[0].symbol=AAPL",
                "lob.transparency.changes[0].instruments[0].large-in-scale[0].minimum-value=2000000",
                "lob.transparency.changes[0].instruments[0].large-in-scale[0].deferral=MINUTES_60").run(context -> {
            assertThat(context).hasNotFailed();
            AtomicLong clock = context.getBean(AtomicLong.class);
            clock.set(Instant.parse("2026-12-03T10:00:00Z").toEpochMilli() * 1_000);
            context.getBean(MatchingService.class).submit("AAPL", new LimitOrder(Side.BUY, 10_000, 10_000)).join();
            clock.addAndGet(1);

            assertThat(context.getBean(TradeController.class).trades("AAPL", null, 10).join().trades())
                    .satisfiesExactly(before -> {
                        assertThat(before.publicationTime()).isEqualTo(Instant.parse("2026-12-02T16:30:00Z"));
                        assertThat(before.flags()).containsExactly("LRGS");
                    }, after -> {
                        assertThat(after.publicationTime()).isEqualTo(Instant.parse("2026-12-03T10:00:00Z"));
                        assertThat(after.flags()).isEmpty();
                    });
        });
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "lob.transparency.mic=XL|MIC",
        "lob.transparency.instruments[1].symbol=TSLA|not a listed instrument",
        "lob.transparency.instruments[1].symbol=AAPL|configured twice",
        "lob.transparency.instruments[0].isin=US0378331006|ISIN",
        "lob.transparency.instruments[0].currency=euro|ISO 4217",
        "lob.transparency.instruments[0].large-in-scale[1].minimum-value=500000;lob.transparency.instruments[0].large-in-scale[1].deferral=END_OF_DAY|must increase",
        "lob.transparency.trading-day-end=01:00|2:00 or later",
        "lob.transparency.changes[0].effective-from=2027-04-01;lob.transparency.changes[1].effective-from=2027-03-01|date order",
        "lob.transparency.changes[0].effective-from=2027-04-01;lob.transparency.changes[1].effective-from=2027-04-01|date order",
        "lob.transparency.changes[0].effective-from=2027-04-01;lob.transparency.changes[0].instruments[0].symbol=TSLA|not a listed instrument",
        "lob.transparency.changes[0].effective-from=2027-04-01;lob.transparency.changes[0].instruments[0].symbol=AAPL;lob.transparency.changes[0].instruments[1].symbol=AAPL|names AAPL twice",
        "lob.transparency.changes[0].effective-from=2027-04-01;lob.transparency.changes[0].trading-day-end=01:00|2:00 or later"})
    @Rulebook("TT-010")
    void aRefusedSettingStopsTheVenue(String setting, String reason) {
        runner().withPropertyValues(setting.split(";")).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining(reason);
        });
    }

    @Test
    @Rulebook("TT-010")
    void aMissingDeferralOrThresholdStopsTheVenue() {
        runner().withPropertyValues("lob.transparency.instruments[0].large-in-scale[1].minimum-value=2000000")
                .run(context -> assertThat(context).hasFailed());
        runner().withPropertyValues("lob.transparency.instruments[0].large-in-scale[0].deferral=MINUTES_90")
                .run(context -> assertThat(context).hasFailed());
        runner().withPropertyValues("lob.transparency.changes[0].trading-day-end=17:00")    // no effective date
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @Rulebook({"PW-001", "PW-002", "PW-003"})
    void aHiddenOrderStaysHiddenAcrossARestartEvenWithoutItsThreshold() {
        runner().withPropertyValues("lob.transparency.instruments[0].large-in-scale-order=50000").run(context -> {
            assertThat(context).hasNotFailed();
            MatchingService service = context.getBean(MatchingService.class);
            assertThat(service.instrument("AAPL").orElseThrow().largeInScaleOrder()).isEqualByComparingTo("50000");
            service.submit("AAPL", LimitOrder.hidden(Side.SELL, 10_000, 500,
                    io.github.ahmedberrada.lob.core.TimeInForce.GTC)).join();                   // 50,000.00
            assertThat(service.book("AAPL", 5).join().asks()).isEmpty();
        });
        runner().run(context -> {
            MatchingService service = context.getBean(MatchingService.class);
            assertThat(service.instrument("AAPL").orElseThrow().largeInScaleOrder()).isNull();
            assertThat(service.book("AAPL", 5).join().asks()).as("still hidden").isEmpty();
            assertThat(service.restingQuantity("AAPL", 1).join()).isEqualTo(500);
            assertThat(service.submit("AAPL", new io.github.ahmedberrada.lob.core.ReplaceOrder(1, 10_000, 600)))
                    .as("assessed as an entry: no hidden order without a threshold").failsWithin(
                            java.time.Duration.ofSeconds(5)).withThrowableThat().withMessageContaining(
                            "NOT_LARGE_IN_SCALE");
        });
        runner().withPropertyValues("lob.transparency.instruments[0].large-in-scale-order=0")
                .run(context -> assertThat(context).hasFailed());
    }
}
