package io.github.ahmedberrada.lob.core;

import static io.github.ahmedberrada.lob.core.CancelReason.CLIENT_REQUEST;
import static io.github.ahmedberrada.lob.core.CancelReason.MASS_CANCEL;
import static io.github.ahmedberrada.lob.core.RejectReason.MEMBER_SUSPENDED;
import static io.github.ahmedberrada.lob.core.RejectReason.RISK_OPEN_ORDERS;
import static io.github.ahmedberrada.lob.core.RejectReason.UNKNOWN_ORDER;
import static io.github.ahmedberrada.lob.core.Side.BUY;
import static io.github.ahmedberrada.lob.core.Side.SELL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.tuple;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Scenario tests for the traders of {@code docs/rulebook/members-and-risk.md}. */
class TraderRiskTest {

    private static final Instrument INSTRUMENT = new Instrument("TRD", 1_000, 100_000);
    private static final MemberLimits NONE = MemberLimits.NONE;

    private MatchingEngine engine;

    @BeforeEach
    void newEngine() {
        engine = new MatchingEngine(INSTRUMENT);
    }

    private List<Event> limit(long member, long trader, Side side, long price, long quantity) {
        return engine.process(new LimitOrder(side, price, quantity), member, trader);
    }

    private static boolean accepted(List<Event> events) {
        return events.getFirst() instanceof OrderAccepted;
    }

    @Test
    @Rulebook("MB-005")
    void aTraderIsNamedBesideItsMemberAndTraderZeroIsTheMemberItself() {
        assertThatIllegalArgumentException().isThrownBy(() -> engine.process(MassCancel.all(), 1, -1));
        assertThatIllegalArgumentException().isThrownBy(() -> engine.process(MassCancel.all(), 0, 1));
        assertThatIllegalArgumentException().isThrownBy(() -> engine.process(MassCancel.all(), -1, 0));
        assertThatNullPointerException().isThrownBy(() -> engine.process(null, 1, 1));

        MatchingEngine other = new MatchingEngine(INSTRUMENT);
        assertThat(engine.process(new LimitOrder(BUY, 90, 4), 1, 0))
                .isEqualTo(other.process(new LimitOrder(BUY, 90, 4), 1));
        assertThat(engine.snapshot()).isEqualTo(other.snapshot());
        assertThat(engine.snapshot().restingOrders().getFirst().traderId()).isZero();
        assertThat(engine.process(MassCancel.all(), 0, 0)).hasSize(2);
    }

    @Test
    @Rulebook({"MB-005", "RK-002", "RK-004"})
    void theMembersLimitsAndSuspensionCoverAllItsTraders() {
        engine.process(new SetMemberLimits(1, new MemberLimits(0, 0, 0, 2, 0)));
        assertThat(accepted(limit(1, 7, BUY, 90, 1))).isTrue();
        assertThat(accepted(limit(1, 8, BUY, 90, 1))).isTrue();
        assertThat(((OrderRejected) limit(1, 0, BUY, 90, 1).getFirst()).reason()).isEqualTo(RISK_OPEN_ORDERS);
        assertThat(((OrderRejected) limit(1, 9, BUY, 90, 1).getFirst()).reason()).isEqualTo(RISK_OPEN_ORDERS);

        List<Event> suspended = engine.process(new SuspendMember(1));
        assertThat(suspended.getFirst()).isEqualTo(new MemberSuspended(suspended.getFirst().sequence(), 1, 2));
        assertThat(((OrderRejected) limit(1, 7, BUY, 90, 1).getFirst()).reason()).isEqualTo(MEMBER_SUSPENDED);
    }

    @Test
    @Rulebook({"MB-006", "RK-011"})
    void ordersAndStopsKeepTheirTraderThroughReplacesReleasesAndTrades() {
        limit(1, 7, SELL, 100, 5);                                                      // 1
        engine.process(new StopOrder(BUY, 100, 105, 5), 2, 4);                          // 2
        engine.process(new LimitOrder(SELL, 104, 1), 3, 0);                             // 3
        assertThat(engine.snapshot().restingOrders()).contains(
                new RestingOrder(1, SELL, 100, 5, false, 0, 5, SelfTradeInstruction.NONE, false, 1, 7));
        assertThat(engine.snapshot().parkedStops()).containsExactly(
                new ParkedStop(2, BUY, 100, 105, 5, SelfTradeInstruction.NONE, 2, 4));
        assertThat(engine.process(new ReplaceOrder(1, 101, 5), 1, 7)).first().isInstanceOf(OrderReplaced.class);
        assertThat(engine.snapshot().restingOrders()).as("a new price, a new instance, the same trader")
                .contains(new RestingOrder(1, SELL, 101, 5, false, 0, 5, SelfTradeInstruction.NONE, false, 1, 7));

        List<Event> events = engine.process(new LimitOrder(BUY, 101, 2), 2, 5);         // 4: trades with 1
        assertThat(events).contains(new TradeExecuted(events.get(1).sequence(), 4, 1, BUY, 101, 2, 0, 3, 2, 1, 5, 7));
        // the trade at 101 releases stop 2 of trader 4, which buys 3 at 101 then 1 at 104 and rests 1 at 105
        assertThat(events).filteredOn(TradeExecuted.class::isInstance).map(TradeExecuted.class::cast)
                .extracting(TradeExecuted::takerTraderId, TradeExecuted::makerTraderId)
                .containsExactly(tuple(5L, 7L), tuple(4L, 7L),
                        tuple(4L, 0L));
        assertThat(engine.snapshot().restingOrders()).contains(
                new RestingOrder(2, BUY, 105, 1, false, 0, 1, SelfTradeInstruction.NONE, false, 2, 4));

        assertThat(engine.traderNetPosition(1, 7)).isEqualTo(-5);
        assertThat(engine.traderNetPosition(2, 5)).isEqualTo(2);
        assertThat(engine.traderNetPosition(2, 4)).isEqualTo(3 + 1);
        assertThat(engine.traderNetPosition(3, 0)).as("trader 0 is the member: no trader position").isZero();
        assertThat(engine.netPosition(3)).isEqualTo(-1);
        assertThat(engine.netPosition(2)).isEqualTo(2 + 4);
    }

    @Test
    @Rulebook({"MB-006", "RK-011"})
    void anAuctionNamesTheTradersAndMovesTheirPositions() {
        engine.process(new SetPhase(TradingPhase.CALL));
        limit(1, 3, BUY, 100, 4);
        limit(2, 6, SELL, 100, 4);
        List<Event> events = engine.process(new SetPhase(TradingPhase.CONTINUOUS));
        assertThat(events).filteredOn(TradeExecuted.class::isInstance).singleElement()
                .isEqualTo(new TradeExecuted(7, 2, 1, SELL, 100, 4, 0, 0, 2, 1, 6, 3));
        assertThat(engine.traderNetPosition(1, 3)).isEqualTo(4);
        assertThat(engine.traderNetPosition(2, 6)).isEqualTo(-4);
    }

    @Test
    @Rulebook("RK-011")
    void aTradeBetweenTwoTradersOfOneMemberMovesTheTradersNotTheMember() {
        limit(1, 7, SELL, 100, 5);
        assertThat(limit(1, 8, BUY, 100, 3)).contains(new TradeExecuted(4, 2, 1, BUY, 100, 3, 0, 2, 1, 1, 8, 7));
        assertThat(engine.netPosition(1)).isZero();
        assertThat(engine.traderNetPosition(1, 7)).isEqualTo(-3);
        assertThat(engine.traderNetPosition(1, 8)).isEqualTo(3);
        assertThat(engine.traderState(1, 8)).isEqualTo(new TraderState(1, 8, NONE, false, 3));
        assertThat(engine.traderState(1, 9)).isEqualTo(new TraderState(1, 9, NONE, false, 0));

        limit(1, 0, BUY, 100, 2);                                       // the member itself buys the rest from 7
        assertThat(engine.netPosition(1)).isZero();
        assertThat(engine.traderNetPosition(1, 7)).isEqualTo(-5);
    }

    @Test
    @Rulebook("MB-007")
    void aTraderCannotCancelOrReplaceAnotherTradersOrdersButItsMemberCan() {
        limit(1, 7, BUY, 90, 4);                                                        // 1
        engine.process(new StopOrder(SELL, 70, 2), 1, 7);                               // 2
        limit(2, 7, BUY, 80, 1);                                                        // 3: same trader ID, other member

        assertThat(engine.process(new CancelOrder(1), 1, 8)).containsExactly(new CancelRejected(7, 1, UNKNOWN_ORDER));
        assertThat(engine.process(new CancelOrder(2), 1, 8)).containsExactly(new CancelRejected(8, 2, UNKNOWN_ORDER));
        assertThat(engine.process(new ReplaceOrder(1, 91, 4), 1, 8)).containsExactly(
                new ReplaceRejected(9, 1, UNKNOWN_ORDER));
        assertThat(engine.process(new CancelOrder(3), 1, 7)).as("another member's, though the same trader ID")
                .containsExactly(new CancelRejected(10, 3, UNKNOWN_ORDER));
        assertThat(engine.process(new ReplaceOrder(3, 81, 1), 1, 7)).containsExactly(
                new ReplaceRejected(11, 3, UNKNOWN_ORDER));
        assertThat(engine.process(new CancelOrder(99), 1, 7)).containsExactly(new CancelRejected(12, 99, UNKNOWN_ORDER));

        assertThat(engine.process(new ReplaceOrder(1, 91, 4), 1, 7)).first().isInstanceOf(OrderReplaced.class);
        assertThat(engine.process(new ReplaceOrder(1, 92, 4), 1, 0)).first().isInstanceOf(OrderReplaced.class);
        assertThat(engine.process(new CancelOrder(2), 1, 0)).containsExactly(new OrderCancelled(17, 2, 2, CLIENT_REQUEST));
        assertThat(engine.process(new CancelOrder(1), 0)).containsExactly(new OrderCancelled(18, 1, 4, CLIENT_REQUEST));
        assertThat(engine.process(new CancelOrder(3), 2, 7)).containsExactly(new OrderCancelled(19, 3, 1, CLIENT_REQUEST));
    }

    @Test
    @Rulebook("RK-013")
    void aTradersMassCancelCancelsOnlyItsOwnOrders() {
        limit(1, 7, BUY, 90, 4);                                                        // 1
        limit(1, 8, BUY, 91, 5);                                                        // 2
        limit(1, 0, BUY, 89, 6);                                                        // 3
        engine.process(new StopOrder(SELL, 70, 2), 1, 7);                               // 4
        engine.process(new StopOrder(SELL, 60, 2), 1, 8);                               // 5
        limit(2, 7, BUY, 88, 1);                                                        // 6

        assertThat(engine.process(MassCancel.all(), 1, 7)).containsExactly(
                new MassCancelled(13, 1, null, 2, 7),
                new OrderCancelled(14, 1, 4, MASS_CANCEL),
                new OrderCancelled(15, 4, 2, MASS_CANCEL));
        assertThat(engine.process(new MassCancel(SELL), 1, 8)).containsExactly(
                new MassCancelled(16, 1, SELL, 1, 8),
                new OrderCancelled(17, 5, 2, MASS_CANCEL));
        assertThat(engine.process(MassCancel.all(), 1)).as("trader 0: all the member's").containsExactly(
                new MassCancelled(18, 1, null, 2),
                new OrderCancelled(19, 2, 5, MASS_CANCEL),
                new OrderCancelled(20, 3, 6, MASS_CANCEL));
        assertThat(engine.book().restingQuantity(6)).isEqualTo(1);
    }

    @Test
    @Rulebook("MB-008")
    void aSnapshotKeepsTradersInOrderAndARestoredEngineCarriesOn() {
        limit(2, 9, SELL, 100, 3);
        limit(1, 8, BUY, 100, 1);
        limit(1, 3, BUY, 100, 2);
        limit(1, 3, BUY, 90, 1);
        engine.process(new StopOrder(SELL, 80, 1), 1, 8);
        EngineSnapshot snapshot = engine.snapshot();
        assertThat(snapshot.traders()).containsExactly(
                new TraderState(1, 3, NONE, false, 2), new TraderState(1, 8, NONE, false, 1),
                new TraderState(2, 9, NONE, false, -3));

        MatchingEngine restored = MatchingEngine.restore(snapshot);
        assertThat(restored.snapshot()).isEqualTo(snapshot);
        assertThat(restored.traderNetPosition(2, 9)).isEqualTo(-3);
        assertThat(restored.process(MassCancel.all(), 1, 8)).isEqualTo(engine.process(MassCancel.all(), 1, 8));
        assertThat(restored.process(new LimitOrder(SELL, 90, 1), 2, 9))
                .isEqualTo(engine.process(new LimitOrder(SELL, 90, 1), 2, 9));
        assertThat(restored.snapshot()).isEqualTo(engine.snapshot());

        limit(3, 1, SELL, 100, 1);
        limit(3, 2, BUY, 100, 1);
        limit(3, 2, SELL, 100, 1);
        limit(3, 1, BUY, 100, 1);
        assertThat(engine.snapshot().traders()).as("back to the defaults: not listed")
                .extracting(TraderState::memberId).doesNotContain(3L);
    }

    @Test
    @Rulebook("MB-008")
    void aSnapshotWithInvalidTradersIsRefused() {
        for (List<TraderState> invalid : List.of(
                List.of(new TraderState(0, 1, NONE, false, 0)),
                List.of(new TraderState(-1, 1, NONE, false, 0)),
                List.of(new TraderState(1, 0, NONE, false, 0)),
                List.of(new TraderState(1, -1, NONE, false, 0)),
                List.of(new TraderState(1, 1, new MemberLimits(0, 0, -1, 0, 0), false, 0)),
                List.of(new TraderState(1, 2, NONE, false, 1), new TraderState(1, 2, NONE, false, 2)),
                List.of(new TraderState(1, 2, NONE, false, 1), new TraderState(1, 1, NONE, false, 2)),
                List.of(new TraderState(2, 1, NONE, false, 1), new TraderState(1, 5, NONE, false, 2)))) {
            assertThatIllegalArgumentException().as("%s", invalid).isThrownBy(() -> MatchingEngine.restore(
                    new EngineSnapshot(INSTRUMENT, 1, 1, List.of(), 0, List.of(), TradingPhase.CONTINUOUS, 0,
                            List.of(), invalid)));
        }
        List<TraderState> valid = List.of(new TraderState(1, 2, NONE, true, 0), new TraderState(1, 3, NONE, false, 1),
                new TraderState(2, 1, NONE, false, -1));
        assertThat(MatchingEngine.restore(new EngineSnapshot(INSTRUMENT, 1, 1, List.of(), 0, List.of(),
                TradingPhase.CONTINUOUS, 0, List.of(), valid)).snapshot().traders()).isEqualTo(valid);

        for (long[] party : new long[][] {{0, 1}, {1, -1}, {-1, 0}}) {
            assertThatIllegalArgumentException().isThrownBy(() -> MatchingEngine.restore(new EngineSnapshot(
                    INSTRUMENT, 2, 1, List.of(new RestingOrder(1, BUY, 5, 1, false, 0, 1, SelfTradeInstruction.NONE,
                            false, party[0], party[1])), 0, List.of(), TradingPhase.CONTINUOUS, 0, List.of())));
            assertThatIllegalArgumentException().isThrownBy(() -> MatchingEngine.restore(new EngineSnapshot(
                    INSTRUMENT, 2, 1, List.of(), 0, List.of(new ParkedStop(1, BUY, 5, 0, 1, SelfTradeInstruction.NONE,
                            party[0], party[1])), TradingPhase.CONTINUOUS, 0, List.of())));
        }
        assertThatNullPointerException().isThrownBy(() -> new TraderState(1, 1, null, false, 0));
    }
}
