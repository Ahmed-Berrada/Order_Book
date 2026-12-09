package io.github.ahmedberrada.lob.core;

import static io.github.ahmedberrada.lob.core.RejectReason.INVALID_DISPLAY_QUANTITY;
import static io.github.ahmedberrada.lob.core.Side.BUY;
import static io.github.ahmedberrada.lob.core.Side.SELL;
import static io.github.ahmedberrada.lob.core.TimeInForce.DAY;
import static io.github.ahmedberrada.lob.core.TimeInForce.FOK;
import static io.github.ahmedberrada.lob.core.TimeInForce.GTC;
import static io.github.ahmedberrada.lob.core.TimeInForce.IOC;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Scenario tests for the engine's part of {@code docs/rulebook/pre-trade-transparency-waivers.md}: hidden orders of
 * the large-in-scale waiver. Whether an order is large enough is checked before the engine (PW-002), in the service.
 */
class HiddenOrderTest {

    private static final Instrument INSTRUMENT = new Instrument("TEST", 1_000, 10_000);

    private MatchingEngine engine;

    @BeforeEach
    void newEngine() {
        engine = new MatchingEngine(INSTRUMENT);
    }

    private List<Event> hidden(Side side, long price, long quantity) {
        return engine.process(LimitOrder.hidden(side, price, quantity, GTC));
    }

    private List<Event> limit(Side side, long price, long quantity) {
        return engine.process(new LimitOrder(side, price, quantity));
    }

    @Test
    @Rulebook({"PW-001", "PW-006"})
    void aHiddenOrderRestsShowingNothing() {
        assertThat(hidden(SELL, 100, 500)).containsExactly(
                new OrderAccepted(1, 1),
                new OrderRested(2, 1, SELL, 100, 500, 0));
        OrderBook book = engine.book();
        assertThat(book.depth(SELL)).containsExactly(new OrderBook.Level(100, 500, 1));
        assertThat(book.displayedDepth(SELL)).isEmpty();                 // not even the price
        assertThat(book.bestAsk()).hasValue(100);
        assertThat(book.displayedBestAsk()).isEmpty();                   // nor the best offer (RK-008 prices)
        assertThat(book.isHidden(1)).isTrue();
        assertThat(book.isHidden(2)).isFalse();
        assertThat(book.restingQuantity(1)).isEqualTo(500);              // the member's order status still sees it

        limit(SELL, 100, 5);
        assertThat(book.displayedDepth(SELL)).containsExactly(new OrderBook.Level(100, 5, 1));
        assertThat(book.isHidden(3)).isFalse();
        assertThat(engine.snapshot().restingOrders()).extracting(RestingOrder::hidden).containsExactly(false, true);
        assertThat(book.displayedBestAsk()).hasValue(100);

        hidden(BUY, 90, 500);
        assertThat(book.displayedBestBid()).isEmpty();
        limit(BUY, 80, 5);
        assertThat(book.bestBid()).hasValue(90);
        assertThat(book.displayedBestBid()).as("the best price holding a shown order").hasValue(80);
    }

    @Test
    @Rulebook("PW-001")
    void onlyARestingLimitOrderWithoutAPeakCanBeHidden() {
        assertThat(engine.process(LimitOrder.hidden(BUY, 100, 10, IOC)))
                .containsExactly(new OrderRejected(1, 1, INVALID_DISPLAY_QUANTITY));
        assertThat(engine.process(LimitOrder.hidden(BUY, 100, 10, FOK)))
                .containsExactly(new OrderRejected(2, 2, INVALID_DISPLAY_QUANTITY));
        assertThat(engine.process(new LimitOrder(BUY, 100, 10, GTC, false, 5, SelfTradeInstruction.NONE, true)))
                .containsExactly(new OrderRejected(3, 3, INVALID_DISPLAY_QUANTITY));
        assertThat(engine.process(LimitOrder.hidden(BUY, 100, 10, DAY)))
                .containsExactly(new OrderAccepted(4, 4), new OrderRested(5, 4, BUY, 100, 10, 0));
        assertThat(new LimitOrder(BUY, 1, 1).hidden()).isFalse();
    }

    @Test
    @Rulebook({"PW-004", "PW-005"})
    void shownQuantityTradesBeforeHiddenQuantityAtThePrice() {
        hidden(SELL, 100, 50);                                            // order 1, first in time
        limit(SELL, 100, 10);                                             // order 2
        engine.process(new LimitOrder(SELL, 100, 30, GTC, false, 10));    // order 3, an iceberg
        hidden(SELL, 99, 5);                                              // order 4, a better price

        List<Event> events = engine.process(new MarketOrder(BUY, 80));    // order 5
        List<TradeExecuted> trades = events.stream().filter(TradeExecuted.class::isInstance)
                .map(TradeExecuted.class::cast).toList();
        // price first, then what shows (the iceberg's refilled peaks too), then the hidden order by time
        assertThat(trades).extracting(TradeExecuted::makerOrderId, TradeExecuted::quantity).containsExactly(
                org.assertj.core.groups.Tuple.tuple(4L, 5L),
                org.assertj.core.groups.Tuple.tuple(2L, 10L),
                org.assertj.core.groups.Tuple.tuple(3L, 10L),
                org.assertj.core.groups.Tuple.tuple(3L, 10L),
                org.assertj.core.groups.Tuple.tuple(3L, 10L),
                org.assertj.core.groups.Tuple.tuple(1L, 35L));
        assertThat(engine.book().restingQuantity(1)).isEqualTo(15);
        assertThat(engine.book().isHidden(1)).isTrue();                   // still hidden below any size (PW-004)
        assertThat(engine.book().displayedDepth(SELL)).isEmpty();
    }

    @Test
    @Rulebook("PW-005")
    void aHiddenOrderTradesWholeAndCountsForFillOrKill() {
        hidden(BUY, 100, 40);
        assertThat(engine.process(new LimitOrder(SELL, 100, 40, FOK, false))).containsExactly(
                new OrderAccepted(3, 2),
                new TradeExecuted(4, 2, 1, SELL, 100, 40, 0, 0));
        assertThat(engine.book().orderCount()).isZero();
    }

    @Test
    @Rulebook({"PW-003", "PW-005"})
    void aReplaceKeepsTheOrderHiddenUnderTheUsualPriorityRules() {
        hidden(BUY, 100, 50);                                             // order 1
        hidden(BUY, 100, 60);                                             // order 2
        assertThat(engine.process(new ReplaceOrder(1, 100, 40)))
                .containsExactly(new OrderReplaced(5, 1, BUY, 100, 40, true));
        assertThat(engine.process(new ReplaceOrder(2, 101, 60))).containsExactly(
                new OrderReplaced(6, 2, BUY, 101, 60, false),
                new OrderRested(7, 2, BUY, 101, 60, 0));
        assertThat(engine.book().isHidden(1)).isTrue();
        assertThat(engine.book().isHidden(2)).isTrue();
        assertThat(engine.book().displayedDepth(BUY)).isEmpty();
        // a crossing replace trades first, then rests hidden
        limit(SELL, 102, 10);                                             // order 3
        assertThat(engine.process(new ReplaceOrder(1, 102, 40))).containsExactly(
                new OrderReplaced(10, 1, BUY, 102, 40, false),
                new TradeExecuted(11, 1, 3, BUY, 102, 10, 30, 0),
                new OrderRested(12, 1, BUY, 102, 30, 0));
    }

    @Test
    @Rulebook("PW-007")
    void aHiddenOrderStaysHiddenInACallAndTakesPartInTheUncross() {
        engine.process(new SetPhase(TradingPhase.CALL));                  // event 1
        hidden(BUY, 101, 30);                                             // order 1
        limit(BUY, 101, 10);                                              // order 2
        engine.process(new LimitOrder(SELL, 100, 30, GTC, false, 5));     // order 3, an iceberg, shown in full
        assertThat(engine.book().displayedDepth(BUY)).containsExactly(new OrderBook.Level(101, 10, 1));
        assertThat(engine.book().displayedDepth(SELL)).containsExactly(new OrderBook.Level(100, 30, 1));

        List<Event> events = engine.process(new SetPhase(TradingPhase.CONTINUOUS));
        // the volume counts the hidden order; the shown order at its price trades first
        assertThat(events).startsWith(
                new AuctionPriceDetermined(8, 101, 30),
                new TradeExecuted(9, 3, 2, SELL, 101, 10, 20, 0),
                new TradeExecuted(10, 3, 1, SELL, 101, 20, 0, 10));
        assertThat(engine.book().isHidden(1)).isTrue();
        assertThat(engine.book().displayedDepth(BUY)).isEmpty();
        // leaving the call restores icebergs' peaks only; nothing of the hidden order shows
        assertThat(events).noneMatch(e -> e instanceof OrderReplenished r && r.orderId() == 1);
    }

    @Test
    @Rulebook({"PW-001", "PW-007"})
    void aSnapshotKeepsHiddenOrdersHiddenAndInTheirPlace() {
        engine.process(new SetPhase(TradingPhase.CALL));
        hidden(SELL, 100, 20);
        limit(SELL, 100, 5);
        MatchingEngine restored = MatchingEngine.restore(engine.snapshot());
        assertThat(restored.snapshot()).isEqualTo(engine.snapshot());
        assertThat(restored.book().displayedDepth(SELL)).containsExactly(new OrderBook.Level(100, 5, 1));
        assertThat(restored.book().isHidden(1)).isTrue();

        // a resting order showing nothing with a peak size is not a hidden order: refused
        EngineSnapshot invalid = new EngineSnapshot(INSTRUMENT, 2, 1,
                List.of(new RestingOrder(1, SELL, 100, 20, false, 5, 0)));
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> MatchingEngine.restore(invalid));
    }
}
