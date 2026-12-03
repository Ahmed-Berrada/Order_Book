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

    private final CreditLimits traders = new CreditLimits(Map.of(7L, new BigDecimal("10.00")),
            Map.of(7L, Map.of(3L, new BigDecimal("6.00"), 4L, new BigDecimal("6.00")),
                    8L, Map.of(1L, new BigDecimal("2.00"))), Map.of("AAPL", AAPL));

    private static void assertRefused(Runnable reserve) {
        assertThatThrownBy(reserve::run).isInstanceOfSatisfying(RequestRefusedException.class,
                e -> assertThat(e.reason()).isEqualTo(Reason.CREDIT_LIMIT));
    }

    @Test
    @Rulebook("RK-014")
    void aTradersOrderIsReservedAgainstItsMembersLimitAndItsOwnBothOrNeither() {
        CreditLimits.Reservation first = traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 5), 7, 3);
        assertThat(traders.exposure(7, 3)).isEqualByComparingTo("5.00");
        assertThat(traders.exposure(7)).isEqualByComparingTo("5.00");
        assertRefused(() -> traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 2), 7, 3));
        assertThat(traders.exposure(7)).as("refused by the trader's limit: nothing on the member's")
                .isEqualByComparingTo("5.00");
        CreditLimits.Reservation second = traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 5), 7, 4);
        assertRefused(() -> traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, 4));
        assertThat(traders.exposure(7, 4)).as("refused by the member's limit: nothing on the trader's")
                .isEqualByComparingTo("5.00");
        assertRefused(() -> traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, 0));
        assertRefused(() -> traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 1), 7, 9));
        traders.release(first);
        traders.release(first);
        assertThat(traders.exposure(7, 3)).isZero();
        assertThat(traders.exposure(7)).as("given back to both, once").isEqualByComparingTo("5.00");
        traders.release(second);
        assertThat(traders.exposure(7)).isZero();
        assertThat(traders.exposure(7, 4)).isZero();
        assertThat(traders.exposure(7, 9)).as("a trader with no limit of its own").isNull();
        assertThat(traders.exposure(7, 0)).isZero();
    }

    @Test
    @Rulebook("RK-014")
    void aTraderMayBeLimitedUnderAMemberWithNoLimit() {
        assertThat(traders.exposure(8)).isNull();
        assertThat(traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 3), 8))
                .as("the member itself has no limit").isSameAs(CreditLimits.Reservation.NONE);
        assertThat(traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 3), 8, 2))
                .as("nor its other traders").isSameAs(CreditLimits.Reservation.NONE);
        CreditLimits.Reservation fits = traders.reserve("AAPL", new LimitOrder(Side.BUY, 100, 2), 8, 1);
        assertRefused(() -> traders.reserve("AAPL", new LimitOrder(Side.BUY, 1, 1), 8, 1));
        traders.release(fits);
        assertThat(traders.exposure(8, 1)).isZero();
        assertThat(traders.reserve("AAPL", new CancelOrder(1), 8, 1)).isSameAs(CreditLimits.Reservation.NONE);
        assertThat(traders.isEmpty()).isFalse();
    }

    @Test
    @Rulebook("RK-014")
    void reservationsOnTwoInstrumentsForTwoTradersNeverOvershootEitherLimit() throws InterruptedException {
        CreditLimits shared = new CreditLimits(Map.of(7L, new BigDecimal("10.00")),
                Map.of(7L, Map.of(3L, new BigDecimal("4.00"), 4L, new BigDecimal("8.00"))),
                Map.of("AAPL", AAPL, "MSFT", new InstrumentConfig("MSFT", new BigDecimal("0.01"), 1_000,
                        new BigDecimal("1000.00"))));
        java.util.concurrent.atomic.AtomicLong three = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong four = new java.util.concurrent.atomic.AtomicLong();
        java.util.List<Thread> threads = new java.util.ArrayList<>();
        for (int t = 0; t < 8; t++) {
            long trader = t % 2 == 0 ? 3 : 4;
            String symbol = t % 4 < 2 ? "AAPL" : "MSFT";
            threads.add(Thread.ofPlatform().start(() -> {
                for (int i = 0; i < 200; i++) {
                    try {
                        shared.reserve(symbol, new LimitOrder(Side.BUY, 50, 1), 7, trader);
                        (trader == 3 ? three : four).incrementAndGet();
                    } catch (RequestRefusedException e) {
                        assertThat(e.reason()).isEqualTo(Reason.CREDIT_LIMIT);
                    }
                }
            }));
        }
        for (Thread thread : threads) {
            thread.join();
        }
        assertThat(three.get()).as("0.50 each against 4.00").isLessThanOrEqualTo(8);
        assertThat(three.get() + four.get()).as("and against the member's 10.00 together").isEqualTo(20);
        assertThat(shared.exposure(7)).isEqualByComparingTo("10.00");
        assertThat(shared.exposure(7, 3)).isEqualByComparingTo(new BigDecimal("0.50").multiply(
                BigDecimal.valueOf(three.get())));
    }

    @Test
    @Rulebook("RK-014")
    void aTradersLimitMustBePositiveAndNotTraderZeros() {
        assertThatIllegalArgumentException().isThrownBy(() -> new CreditLimits(Map.of(),
                Map.of(7L, Map.of(3L, BigDecimal.ZERO)), Map.of("AAPL", AAPL)))
                .withMessageContaining("trader 3 of member 7");
        assertThatIllegalArgumentException().isThrownBy(() -> new CreditLimits(Map.of(),
                Map.of(7L, Map.of(0L, BigDecimal.ONE)), Map.of("AAPL", AAPL)))
                .withMessageContaining("RK-014");
        assertThat(new CreditLimits(Map.of(), Map.of(7L, Map.of()), Map.of()).isEmpty()).isTrue();
    }

    @Test
    @Rulebook("RK-014")
    void aReplaceByTraderZeroIsReservedOnTheInstrumentAgainstTheOrdersTraderOnly() {
        assertThat(traders.hasLimitedTraders(7)).isTrue();
        assertThat(traders.hasLimitedTraders(8)).isTrue();
        assertThat(traders.hasLimitedTraders(9)).isFalse();
        assertThat(new CreditLimits(Map.of(7L, BigDecimal.TEN), Map.of("AAPL", AAPL)).hasLimitedTraders(7)).isFalse();
        CreditLimits.Reservation replace = traders.reserveForTrader("AAPL", new ReplaceOrder(1, 100, 5), 7, 3);
        assertThat(traders.exposure(7, 3)).isEqualByComparingTo("5.00");
        assertThat(traders.exposure(7)).as("reserved at ingress already").isZero();
        assertRefused(() -> traders.reserveForTrader("AAPL", new ReplaceOrder(1, 100, 2), 7, 3));
        traders.release(replace);
        assertThat(traders.exposure(7, 3)).isZero();
        assertThat(traders.reserveForTrader("AAPL", new ReplaceOrder(1, 100, 500), 7, 9))
                .as("a trader with no limit").isSameAs(CreditLimits.Reservation.NONE);
        assertThat(traders.reserveForTrader("AAPL", new ReplaceOrder(1, 100, 500), 9, 3))
                .as("a member with no limits").isSameAs(CreditLimits.Reservation.NONE);
        assertThat(traders.reserveForTrader("AAPL", new ReplaceOrder(1, 100, 500), 7, 0))
                .isSameAs(CreditLimits.Reservation.NONE);
    }
}
