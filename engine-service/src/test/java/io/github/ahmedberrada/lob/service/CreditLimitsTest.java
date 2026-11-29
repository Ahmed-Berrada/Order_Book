package io.github.ahmedberrada.lob.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.CancelOrder;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MarketOrder;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.StopOrder;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CreditLimitsTest {

    private static final InstrumentConfig AAPL =
            new InstrumentConfig("AAPL", new BigDecimal("0.01"), 1_000, new BigDecimal("1000.00"));

    private final CreditLimits credit = new CreditLimits(Map.of(7L, new BigDecimal("10.00")), Map.of("AAPL", AAPL));

    private BigDecimal reserved(io.github.ahmedberrada.lob.core.Command command) {
        CreditLimits.Reservation reservation = credit.reserve("AAPL", command, 7);
        credit.release(reservation);
        return reservation.amount();
    }

    @Test
    @Rulebook("RK-008")
    void eachOrderIsReckonedAtWhatItCouldPutAtStake() {
        assertThat(reserved(new LimitOrder(Side.BUY, 100, 3))).isEqualByComparingTo("3.00");
        assertThat(reserved(new ReplaceOrder(1, 200, 2))).isEqualByComparingTo("4.00");
        assertThat(reserved(new StopOrder(Side.BUY, 300, 350, 2))).as("at its limit").isEqualByComparingTo("7.00");
        assertThat(reserved(new StopOrder(Side.SELL, 300, 250, 2))).as("at its stop").isEqualByComparingTo("6.00");
        assertThat(reserved(new StopOrder(Side.SELL, 300, 2))).as("a stop-market").isEqualByComparingTo("6.00");
        assertThat(reserved(new CancelOrder(1))).as("a cancel adds nothing").isZero();
        assertThat(reserved(new LimitOrder(Side.BUY, 0, 3))).as("for the engine to reject").isZero();
        assertThat(reserved(new LimitOrder(Side.BUY, 100, -3))).as("for the engine to reject").isZero();
        assertThat(credit.reserve("AAPL", new LimitOrder(Side.BUY, 100, 3), 8))
                .as("a member with no limit").isSameAs(CreditLimits.Reservation.NONE);
        assertThat(credit.exposure(8)).isNull();
        assertThat(credit.exposure(7)).isZero();
    }

    @Test
    @Rulebook("RK-008")
    void aMarketOrderIsReckonedAtTheMaximumPriceBeforeAnyTrade() {
        assertThatThrownBy(() -> credit.reserve("AAPL", new MarketOrder(Side.BUY, 1), 7))
                .isInstanceOfSatisfying(RequestRefusedException.class,
                        e -> assertThat(e.reason()).isEqualTo(Reason.CREDIT_LIMIT));
    }

    @Test
    @Rulebook("RK-008")
    void reservationsAndReportsAddUpToTheLimitAndNoFurther() {
        CreditLimits.Reservation first = credit.reserve("AAPL", new LimitOrder(Side.BUY, 100, 6), 7);
        assertThatThrownBy(() -> credit.reserve("AAPL", new LimitOrder(Side.BUY, 100, 5), 7))
                .isInstanceOf(RequestRefusedException.class);
        CreditLimits.Reservation second = credit.reserve("AAPL", new LimitOrder(Side.BUY, 100, 4), 7);
        assertThat(credit.exposure(7)).as("exactly the limit is allowed").isEqualByComparingTo("10.00");
        credit.release(first);
        credit.release(first);
        assertThat(credit.exposure(7)).as("given back once").isEqualByComparingTo("4.00");
        credit.release(second);
        assertThat(credit.exposure(7)).isZero();
        assertThatThrownBy(() -> credit.reserve("AAPL", new LimitOrder(Side.BUY, Long.MAX_VALUE / 2, 3), 7))
                .as("past the range").isInstanceOf(RequestRefusedException.class);
        assertThatThrownBy(() -> credit.reserve("AAPL", new LimitOrder(Side.BUY, 1L << 32, 1L << 31), 7))
                .as("onto the sign bit").isInstanceOf(RequestRefusedException.class);
    }

    @Test
    @Rulebook("RK-008")
    void onlyAKnownOutcomeGivesTheReservationBack() {
        RequestRefusedException refused = new RequestRefusedException(Reason.HALTED, "AAPL");
        java.io.UncheckedIOException unknown = new java.io.UncheckedIOException(new java.io.IOException("disk"));
        assertThat(CreditLimits.knownOutcome(null)).isTrue();
        assertThat(CreditLimits.knownOutcome(refused)).isTrue();
        assertThat(CreditLimits.knownOutcome(new java.util.concurrent.CompletionException(refused))).isTrue();
        assertThat(CreditLimits.knownOutcome(unknown)).isFalse();
        assertThat(CreditLimits.knownOutcome(new java.util.concurrent.CompletionException(unknown))).isFalse();
        assertThat(CreditLimits.knownOutcome(new java.util.concurrent.CompletionException("no cause", null)) )
                .isFalse();
    }

    @Test
    void aLimitMustBePositive() {
        Map<Long, BigDecimal> none = new HashMap<>();
        none.put(7L, null);
        assertThatIllegalArgumentException().isThrownBy(() -> new CreditLimits(none, Map.of("AAPL", AAPL)));
        assertThatIllegalArgumentException().isThrownBy(
                () -> new CreditLimits(Map.of(7L, BigDecimal.ZERO), Map.of("AAPL", AAPL)))
                .withMessageContaining("member 7");
        assertThat(new CreditLimits(Map.of(), Map.of()).isEmpty()).isTrue();
    }
}
