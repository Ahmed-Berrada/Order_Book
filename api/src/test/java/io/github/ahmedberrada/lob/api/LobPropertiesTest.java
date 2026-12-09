package io.github.ahmedberrada.lob.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.service.MatchingService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;

/** The application refuses to start on an incomplete or invalid venue configuration. */
class LobPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(VenueConfiguration.class);

    private static final String[] VALID = {
        "lob.data-directory=target/test-venue",
        "lob.instruments[0].symbol=AAPL",
        "lob.instruments[0].tick-size=0.01",
        "lob.instruments[0].max-order-quantity=100",
        "lob.instruments[0].max-price=1000.00",
    };

    private static String[] with(String... more) {
        return java.util.stream.Stream.concat(java.util.Arrays.stream(VALID), java.util.Arrays.stream(more))
                .toArray(String[]::new);
    }

    @Test
    void appliesDefaults() {
        runner.withPropertyValues(VALID).run(context -> {
            assertThat(context).hasNotFailed();
            LobProperties properties = context.getBean(LobProperties.class);
            assertThat(properties.queueCapacity()).isEqualTo(10_000);
            assertThat(properties.fsync()).isEqualTo(FsyncPolicy.GROUP);     // ADR-0020 §5
            assertThat(properties.snapshotInterval()).isEqualTo(10_000);
            assertThat(properties.throttle().limits())                          // OE-008, OE-009
                    .isEqualTo(new io.github.ahmedberrada.lob.service.IngressLimits(1_000, 1_000, 1_000));
            assertThat(properties.security().maxFailures()).isEqualTo(5);                    // AC-009
            assertThat(properties.security().lockout()).isEqualTo(java.time.Duration.ofMinutes(1));
            assertThat(properties.security().credentialCache()).isEqualTo(java.time.Duration.ofMinutes(10));   // AC-012
            assertThat(properties.fix().enabled()).isFalse();
            assertThat(properties.fix().port()).isEqualTo(9878);
            assertThat(properties.fix().bindAddress()).isEqualTo("127.0.0.1");
            assertThat(properties.fix().senderCompId()).isEqualTo("LOB");
            assertThat(properties.fix().selfTradeMode()).isEqualTo(SelfTradeMode.CANCEL_NEWEST);
            assertThat(context.getBean(MatchingService.class).instruments()).hasSize(1);
        });
    }

    @Test
    @io.github.ahmedberrada.lob.core.Rulebook("OE-010")
    void aMembersThrottlesReplaceTheVenuesValueByValue() {
        runner.withPropertyValues(VALID).withPropertyValues("lob.throttle.messages-per-second=10",
                "lob.members[0].id=1", "lob.members[0].name=Maker", "lob.members[0].throttle.messages-per-second=500",
                "lob.members[0].throttle.max-order-to-trade-ratio=0", "lob.members[1].id=2", "lob.members[1].name=Plain",
                "lob.members[2].id=3", "lob.members[2].name=Patient", "lob.members[2].throttle.order-to-trade-minimum=50",
                "lob.members[2].restricted-instruments[0]=AAPL")
                .run(context -> {
                    var limits = context.getBean(LobProperties.class).memberThrottles();
                    assertThat(limits).containsOnlyKeys(1L, 3L);
                    assertThat(context.getBean(LobProperties.class).restrictedInstruments())
                            .as("RK-007").containsExactly(java.util.Map.entry(3L, java.util.Set.of("AAPL")));
                    assertThat(limits.get(3L)).isEqualTo(new io.github.ahmedberrada.lob.service.IngressLimits(
                            10, 1000, 50));
                    assertThat(limits.get(1L)).isEqualTo(new io.github.ahmedberrada.lob.service.IngressLimits(
                            500, 0, 1000));                       // the minimum left out: the venue's
                });
    }

    @Test
    @io.github.ahmedberrada.lob.core.Rulebook("RK-008")
    void readsEachMembersCreditLimitZeroMeaningNone() {
        runner.withPropertyValues(VALID).withPropertyValues("lob.members[0].id=1", "lob.members[0].name=Limited",
                "lob.members[0].credit-limit=2500000.50", "lob.members[1].id=2", "lob.members[1].name=Zero",
                "lob.members[1].credit-limit=0", "lob.members[2].id=3", "lob.members[2].name=Plain")
                .run(context -> assertThat(context.getBean(LobProperties.class).creditLimits())
                        .containsExactly(java.util.Map.entry(1L, new java.math.BigDecimal("2500000.50"))));
        runner.withPropertyValues(VALID).withPropertyValues("lob.members[0].id=1", "lob.members[0].name=Negative",
                "lob.members[0].credit-limit=-1").run(context -> assertThat(context).hasFailed());
    }

    @Test
    @io.github.ahmedberrada.lob.core.Rulebook("RK-014")
    void readsEachTradersCreditLimitUnderItsMemberZeroMeaningNone() {
        runner.withPropertyValues(VALID).withPropertyValues("lob.members[0].id=1", "lob.members[0].name=Firm",
                "lob.members[0].traders[0].id=3", "lob.members[0].traders[0].name=Desk",
                "lob.members[0].traders[0].credit-limit=1000.25", "lob.members[0].traders[1].id=4",
                "lob.members[0].traders[1].name=Zero", "lob.members[0].traders[1].credit-limit=0",
                "lob.members[1].id=2", "lob.members[1].name=Plain", "lob.members[1].traders[0].id=1",
                "lob.members[1].traders[0].name=Plain")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    LobProperties properties = context.getBean(LobProperties.class);
                    assertThat(properties.traderCreditLimits()).containsExactly(java.util.Map.entry(1L,
                            java.util.Map.of(3L, new java.math.BigDecimal("1000.25"))));
                    assertThat(properties.creditLimits()).as("the member has none of its own").isEmpty();
                });
        runner.withPropertyValues(VALID).withPropertyValues("lob.members[0].id=1", "lob.members[0].name=Firm",
                "lob.members[0].traders[0].id=3", "lob.members[0].traders[0].name=Negative",
                "lob.members[0].traders[0].credit-limit=-1").run(context -> assertThat(context).hasFailed());
    }

    @Test
    @io.github.ahmedberrada.lob.core.Rulebook("OE-011")
    void aTradersThrottlesReplaceItsMembersValueByValue() {
        runner.withPropertyValues(VALID).withPropertyValues("lob.throttle.messages-per-second=1000",
                "lob.throttle.max-order-to-trade-ratio=100", "lob.throttle.order-to-trade-minimum=50",
                "lob.members[0].id=1", "lob.members[0].name=Firm", "lob.members[0].throttle.messages-per-second=500",
                "lob.members[0].traders[0].id=3", "lob.members[0].traders[0].name=Desk",
                "lob.members[0].traders[0].throttle.max-order-to-trade-ratio=10",
                "lob.members[0].traders[1].id=4", "lob.members[0].traders[1].name=Plain",
                "lob.members[1].id=2", "lob.members[1].name=Venue", "lob.members[1].traders[0].id=1",
                "lob.members[1].traders[0].name=Algo", "lob.members[1].traders[0].throttle.messages-per-second=0")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(LobProperties.class).traderThrottles()).isEqualTo(java.util.Map.of(
                            1L, java.util.Map.of(3L, new io.github.ahmedberrada.lob.service.IngressLimits(500, 10, 50)),
                            2L, java.util.Map.of(1L, new io.github.ahmedberrada.lob.service.IngressLimits(0, 100, 50))));
                });
        runner.withPropertyValues(VALID).withPropertyValues("lob.members[0].id=1", "lob.members[0].name=Firm",
                "lob.members[0].traders[0].id=3", "lob.members[0].traders[0].name=Negative",
                "lob.members[0].traders[0].throttle.messages-per-second=-1")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void readsTheSelfTradeMode() {
        runner.withPropertyValues(VALID).withPropertyValues("lob.fix.self-trade-mode=CANCEL_BOTH").run(context ->
                assertThat(context.getBean(LobProperties.class).fix().selfTradeMode()).isEqualTo(SelfTradeMode.CANCEL_BOTH));
        runner.withPropertyValues(VALID).withPropertyValues("lob.fix.self-trade-mode=CANCEL_EVERYONE")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @io.github.ahmedberrada.lob.core.Rulebook("RK-016")
    void readsCancelOnDisconnectPerSessionWithAGraceOfFiveSecondsByDefault() {
        runner.withPropertyValues(VALID).withPropertyValues("lob.fix.cancel-on-disconnect.ALPHA_T7.scope=trader",
                "lob.fix.cancel-on-disconnect.ALPHA.scope=MEMBER", "lob.fix.cancel-on-disconnect.ALPHA.grace=0s")
                .run(context -> {
                    var sessions = context.getBean(LobProperties.class).fix().cancelOnDisconnects();
                    var scope = io.github.ahmedberrada.lob.fix.FixGatewayConfig.CancelOnDisconnect.Scope.class;
                    assertThat(sessions).containsOnlyKeys("ALPHA_T7", "ALPHA");
                    assertThat(sessions.get("ALPHA_T7").scope()).isEqualTo(Enum.valueOf(scope, "TRADER"));
                    assertThat(sessions.get("ALPHA_T7").grace()).isEqualTo(java.time.Duration.ofSeconds(5));
                    assertThat(sessions.get("ALPHA").grace()).isZero();
                });
        runner.withPropertyValues(VALID).run(context ->
                assertThat(context.getBean(LobProperties.class).fix().cancelOnDisconnect()).as("off by default").isEmpty());
        runner.withPropertyValues(VALID).withPropertyValues("lob.fix.cancel-on-disconnect.ALPHA.grace=1s")
                .run(context -> assertThat(context).as("a scope is required").hasFailed());
    }

    @Test
    void readsTheTickRegimeAndTheVolatilityBand() {
        runner.withPropertyValues(with(
                "lob.data-directory=target/test-venue-regime", "lob.instruments[0].tick-regime[0].from-price=0.01",
                "lob.instruments[0].tick-regime[0].step=0.01",
                "lob.instruments[0].tick-regime[1].from-price=500.00", "lob.instruments[0].tick-regime[1].step=0.05",
                "lob.instruments[0].volatility-band-bps=300")).run(context -> {
                    var instrument = context.getBean(MatchingService.class).instruments().getFirst();
                    assertThat(instrument.tickRegime()).hasSize(2);
                    assertThat(instrument.instrument().tickBands()).extracting(b -> b.stepTicks()).containsExactly(1L, 5L);
                    assertThat(instrument.volatilityBandBps()).isEqualTo(300);
                });
        runner.withPropertyValues(with("lob.data-directory=target/test-venue-regime", "lob.instruments[0].volatility-band-bps=-1"))
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void refusesANegativeThrottle() {
        runner.withPropertyValues(with("lob.throttle.messages-per-second=-1"))
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void refusesAVenueWithoutInstruments() {
        runner.withPropertyValues("lob.data-directory=target/test-venue")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void refusesInvalidValues() {
        runner.withPropertyValues(VALID).withPropertyValues("lob.queue-capacity=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues(VALID).withPropertyValues("lob.instruments[0].tick-size=-0.01")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues(VALID).withPropertyValues("lob.instruments[0].symbol=../escape")
                .run(context -> assertThat(context).hasFailed());
    }
}
