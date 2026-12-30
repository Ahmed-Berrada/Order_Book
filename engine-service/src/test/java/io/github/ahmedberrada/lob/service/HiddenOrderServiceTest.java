package io.github.ahmedberrada.lob.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.OrderAccepted;
import io.github.ahmedberrada.lob.core.OrderBook;
import io.github.ahmedberrada.lob.core.OrderRejected;
import io.github.ahmedberrada.lob.core.OrderReplaced;
import io.github.ahmedberrada.lob.core.RejectReason;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.ReplaceRejected;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SelfTradeInstruction;
import io.github.ahmedberrada.lob.core.SetPhase;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.SuspendMember;
import io.github.ahmedberrada.lob.core.TimeInForce;
import io.github.ahmedberrada.lob.core.TradingPhase;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The large-in-scale threshold of hidden orders, checked before the instrument (PW-002, PW-003). */
class HiddenOrderServiceTest {

    /** Hidden from 50,000.00: 100.00 times 500 lots. */
    private static final InstrumentConfig AAPL = new InstrumentConfig("AAPL", new BigDecimal("0.01"), 10_000,
            new BigDecimal("1000.00")).withLargeInScaleOrder(new BigDecimal("50000"));
    private static final InstrumentConfig MSFT =
            new InstrumentConfig("MSFT", new BigDecimal("0.01"), 10_000, new BigDecimal("1000.00"));
    private static final JournalOptions OPTIONS = new JournalOptions(FsyncPolicy.OS, 500);

    @TempDir
    Path directory;

    private MatchingService start(IngressLimits limits) throws IOException {
        return MatchingService.start(directory, List.of(AAPL, MSFT), OPTIONS, () -> 1_000_000L, 100,
                CommandObserver.NONE, limits, Map.of(), Map.of());
    }

    private static LimitOrder hidden(long priceTicks, long quantity) {
        return LimitOrder.hidden(Side.SELL, priceTicks, quantity, TimeInForce.GTC);
    }

    private static void assertRefused(CompletableFuture<?> future, Reason reason) {
        assertThatThrownBy(future::join).isInstanceOf(CompletionException.class).cause()
                .isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    private static long orderId(EventBatch batch) {
        return batch.events().stream().filter(OrderAccepted.class::isInstance)
                .map(e -> ((OrderAccepted) e).orderId()).findFirst().orElseThrow();
    }

    @Test
    @Rulebook({"PW-002", "PW-006"})
    void aHiddenOrderMustBeLargeInScaleAtEntry() throws IOException {
        try (MatchingService service = start(IngressLimits.NONE)) {
            assertRefused(service.submit("AAPL", hidden(10_000, 499), 7, null), Reason.NOT_LARGE_IN_SCALE);
            assertRefused(service.submit("MSFT", hidden(10_000, 5_000), 7, null), Reason.NOT_LARGE_IN_SCALE);
            assertThat(service.state("AAPL").join().lastCommandSequence()).as("nothing journaled").isZero();

            long id = orderId(service.submit("AAPL", hidden(10_000, 500), 7, null).join());   // 50,000.00 exactly
            assertThat(id).as("the refused orders took no order ID").isEqualTo(1);
            assertThat(service.restingQuantity("AAPL", id).join()).isEqualTo(500);
            assertThat(service.submit("AAPL", new LimitOrder(Side.SELL, 10_000, 1), 7, null).join().events())
                    .as("a shown order of any size").hasSize(2);
            BookSnapshot book = service.book("AAPL", 10).join();
            assertThat(book.asks()).containsExactly(new OrderBook.Level(10_000, 1, 1));
            assertThat(book.bids()).isEmpty();
        }
        assertThatIllegalArgumentException().isThrownBy(() -> AAPL.withLargeInScaleOrder(BigDecimal.ZERO))
                .withMessageContaining("must be positive");
        assertThat(AAPL.withLargeInScaleOrder(null).isLargeInScale(1, Long.MAX_VALUE)).isFalse();
    }

    @Test
    @Rulebook("PW-003")
    void aReplaceOfAHiddenOrderIsAssessedAgainAndAnotherMemberLearnsNothing() throws IOException {
        try (MatchingService service = start(IngressLimits.NONE)) {
            long id = orderId(service.submit("AAPL", hidden(10_000, 600), 7, 2, null).join());
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 400), 7, null),
                    Reason.NOT_LARGE_IN_SCALE);
            assertThat(service.restingQuantity("AAPL", id).join()).as("unchanged").isEqualTo(600);
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 12_500, 400), 7, 2, null).join().events())
                    .containsExactly(new OrderReplaced(3, id, Side.SELL, 12_500, 400, false),
                            new io.github.ahmedberrada.lob.core.OrderRested(4, id, Side.SELL, 12_500, 400, 0));
            // an order the sender may not replace is unknown to it, as any other order (MB-003, MB-007)
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 100, 1), 8, null).join().events())
                    .containsExactly(new ReplaceRejected(5, id, RejectReason.UNKNOWN_ORDER));
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 100, 1), 7, 3, null).join().events())
                    .containsExactly(new ReplaceRejected(6, id, RejectReason.UNKNOWN_ORDER));
            // the operator is assessed like the owner
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 100, 1), 0, null), Reason.NOT_LARGE_IN_SCALE);
            // a replace of a shown order is not assessed
            long shown = orderId(service.submit("AAPL", new LimitOrder(Side.SELL, 13_000, 1), 7, null).join());
            assertThat(service.submit("AAPL", new ReplaceOrder(shown, 13_000, 2), 7, null).join().events())
                    .hasSize(2);
        }
    }

    @Test
    @Rulebook("PW-003")
    void aRefusedReplaceIsNotAMessage() throws IOException {
        try (MatchingService service = start(new IngressLimits(2, 0, 0))) {
            long id = orderId(service.submit("AAPL", hidden(10_000, 600), 7, null).join());
            for (int i = 0; i < 3; i++) {
                assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 1), 7, null),
                        Reason.NOT_LARGE_IN_SCALE);
            }
            assertThat(service.submit("AAPL", new ReplaceOrder(id, 10_000, 550), 7, null).join().events())
                    .as("the second message of the second").hasSize(1);
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 520), 7, null), Reason.THROTTLED);
        }
    }

    /** The instrument may refuse before the submitting thread looks at the answer: still one message given back. */
    @Test
    @Rulebook("PW-003")
    void aReplaceRefusedAtOnceGivesItsMessageBackOnlyOnce() throws IOException {
        try (MatchingService service = start(new IngressLimits(3, 0, 0))) {
            long id = orderId(service.submit("AAPL", hidden(10_000, 600), 7, null).join());
            for (int i = 0; i < 20_000; i++) {
                assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 1), 7, null),
                        Reason.NOT_LARGE_IN_SCALE);
            }
            service.submit("AAPL", new ReplaceOrder(id, 10_000, 550), 7, null).join();
            service.submit("AAPL", new ReplaceOrder(id, 10_000, 540), 7, null).join();
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 520), 7, null), Reason.THROTTLED);
        }
    }

    @Test
    @Rulebook({"PW-006", "MB-003", "MB-007"})
    void aRestingQuantityIsToldToTheOrdersMemberAndTraderOnly() throws IOException {
        try (MatchingService service = start(IngressLimits.NONE)) {
            long id = orderId(service.submit("AAPL", hidden(10_000, 600), 7, 2, null).join());
            assertThat(service.restingQuantity("AAPL", id, 7, 2).join()).as("its trader").isEqualTo(600);
            assertThat(service.restingQuantity("AAPL", id, 7, 0).join()).as("its member").isEqualTo(600);
            assertThat(service.restingQuantity("AAPL", id, 0, 0).join()).as("the operator").isEqualTo(600);
            assertThat(service.restingQuantity("AAPL", id, 7, 3).join()).as("another trader").isZero();
            assertThat(service.restingQuantity("AAPL", id, 8, 0).join()).as("another member").isZero();
            assertThat(service.restingQuantity("AAPL", id, -1, 0).join()).as("nobody's").isZero();
            assertThat(service.restingQuantity("AAPL", 99, 0, 0).join()).as("unknown").isZero();
            assertRefused(service.restingQuantity("TSLA", id, 7, 0), Reason.UNKNOWN_INSTRUMENT);
        }
    }

    @Test
    @Rulebook({"RK-008", "PW-006"})
    void aCreditLimitRefusalDoesNotRevealAHiddenBid() throws IOException {
        // Member 8 may have 1,000.00 at stake: 100,000 ticks.
        try (MatchingService service = MatchingService.start(directory, List.of(AAPL), OPTIONS, () -> 1_000_000L, 100,
                CommandObserver.NONE, IngressLimits.NONE, Map.of(), Map.of(), Map.of(8L, new BigDecimal("1000.00")))) {
            service.submit("AAPL", new LimitOrder(Side.BUY, 1, 1), 9, null).join();        // a shown bid at 0.01
            long probe = orderId(service.submit("AAPL", new LimitOrder(Side.BUY, 1, 1), 8, null).join());
            // a hidden bid at 100.00: a replace, reckoned as a sell at the best bid, would count 15 lots at 100.00
            orderId(service.submit("AAPL", LimitOrder.hidden(Side.BUY, 10_000, 500, TimeInForce.GTC), 7, null).join());
            assertThat(service.submit("AAPL", new ReplaceOrder(probe, 1, 15), 8, null).join().events())
                    .as("reckoned at the displayed bid, 0.01: no refusal tells of the hidden one")
                    .containsExactly(new OrderReplaced(7, probe, Side.BUY, 1, 15, false),
                            new io.github.ahmedberrada.lob.core.OrderRested(8, probe, Side.BUY, 1, 15, 15));
            assertRefused(service.submit("AAPL", new ReplaceOrder(probe, 10_000, 15), 8, null), Reason.CREDIT_LIMIT);
        }
    }

    @Test
    @Rulebook({"PW-001", "PW-002"})
    void aMalformedHiddenOrderIsRejectedByTheEngineBeforeItsValueIsAssessed() throws IOException {
        try (MatchingService service = start(IngressLimits.NONE)) {
            assertRejected(service.submit("AAPL", LimitOrder.hidden(Side.SELL, 100, 1, TimeInForce.IOC), 7, null),
                    RejectReason.INVALID_DISPLAY_QUANTITY);
            assertRejected(service.submit("AAPL", LimitOrder.hidden(Side.SELL, 100, 1, TimeInForce.FOK), 7, null),
                    RejectReason.INVALID_DISPLAY_QUANTITY);
            assertRejected(service.submit("AAPL", new LimitOrder(Side.SELL, 100, 10, TimeInForce.GTC, false, 1,
                    SelfTradeInstruction.NONE, true), 7, null), RejectReason.INVALID_DISPLAY_QUANTITY);
            assertRejected(service.submit("AAPL", LimitOrder.hidden(Side.SELL, 0, 1, TimeInForce.GTC), 7, null),
                    RejectReason.INVALID_PRICE);
            assertRejected(service.submit("AAPL", LimitOrder.hidden(Side.SELL, 100, 0, TimeInForce.DAY), 7, null),
                    RejectReason.INVALID_QUANTITY);
            assertRefused(service.submit("AAPL", hidden(100, 1), 7, null), Reason.NOT_LARGE_IN_SCALE);
        }
    }

    @Test
    @Rulebook({"PW-003", "TP-004", "RK-004"})
    void aReplaceOfAHiddenOrderGetsTheEnginesReasonFirst() throws IOException {
        try (MatchingService service = start(IngressLimits.NONE)) {
            long id = orderId(service.submit("AAPL", hidden(10_000, 600), 7, null).join());
            assertReplaceRejected(service.submit("AAPL", new ReplaceOrder(id, 10_000, 0), 7, null),
                    RejectReason.INVALID_QUANTITY);
            assertReplaceRejected(service.submit("AAPL", new ReplaceOrder(id, 0, 600), 7, null),
                    RejectReason.INVALID_PRICE);
            service.submit("AAPL", new SetPhase(TradingPhase.CLOSED)).join();
            assertReplaceRejected(service.submit("AAPL", new ReplaceOrder(id, 10_000, 1), 7, null),
                    RejectReason.NOT_ALLOWED_IN_PHASE);                       // whatever its value
            service.submit("AAPL", new SetPhase(TradingPhase.CONTINUOUS)).join();
            assertRefused(service.submit("AAPL", new ReplaceOrder(id, 10_000, 1), 7, null), Reason.NOT_LARGE_IN_SCALE);
            service.submit("AAPL", new SuspendMember(7)).join();
            assertReplaceRejected(service.submit("AAPL", new ReplaceOrder(id, 10_000, 1), 7, null),
                    RejectReason.UNKNOWN_ORDER);                              // the kill switch cancelled it
        }
    }

    private static void assertReplaceRejected(CompletableFuture<EventBatch> future, RejectReason reason) {
        assertThat(future.join().events()).singleElement().isInstanceOfSatisfying(ReplaceRejected.class,
                rejected -> assertThat(rejected.reason()).isEqualTo(reason));
    }

    private static void assertRejected(CompletableFuture<EventBatch> future, RejectReason reason) {
        assertThat(future.join().events()).singleElement().isInstanceOfSatisfying(OrderRejected.class,
                rejected -> assertThat(rejected.reason()).isEqualTo(reason));
    }
}
