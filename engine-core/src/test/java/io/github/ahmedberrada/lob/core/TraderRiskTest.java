package io.github.ahmedberrada.lob.core;

import static io.github.ahmedberrada.lob.core.CancelReason.CLIENT_REQUEST;
import static io.github.ahmedberrada.lob.core.CancelReason.MASS_CANCEL;
import static io.github.ahmedberrada.lob.core.CancelReason.KILL_SWITCH;
import static io.github.ahmedberrada.lob.core.RejectReason.INVALID_TRADER;
import static io.github.ahmedberrada.lob.core.RejectReason.INVALID_TRADER_LIMITS;
import static io.github.ahmedberrada.lob.core.RejectReason.MEMBER_SUSPENDED;
import static io.github.ahmedberrada.lob.core.RejectReason.RISK_OPEN_ORDERS;
import static io.github.ahmedberrada.lob.core.RejectReason.RISK_ORDER_NOTIONAL;
import static io.github.ahmedberrada.lob.core.RejectReason.RISK_ORDER_QUANTITY;
import static io.github.ahmedberrada.lob.core.RejectReason.RISK_POSITION;
import static io.github.ahmedberrada.lob.core.RejectReason.RISK_PRICE_COLLAR;
import static io.github.ahmedberrada.lob.core.RejectReason.TRADER_SUSPENDED;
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

    private static RejectReason rejection(List<Event> events) {
        return switch (events.getFirst()) {
            case OrderRejected e -> e.reason();
            case ReplaceRejected e -> e.reason();
            default -> throw new AssertionError("not a rejection: " + events);
        };
    }

    private void traderLimits(long member, long trader, MemberLimits limits) {
        engine.process(new SetTraderLimits(member, trader, limits));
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

    @Test
    @Rulebook("RK-009")
    void traderLimitsAreSetByACommandAndInvalidOnesAreRefused() {
        MemberLimits some = new MemberLimits(10, 0, 0, 3, 0);
        assertThat(engine.process(new SetTraderLimits(1, 7, some))).containsExactly(
                new TraderLimitsChanged(1, 1, 7, some));
        assertThat(engine.process(new SetTraderLimits(0, 7, some))).containsExactly(
                new TraderCommandRejected(2, 0, 7, INVALID_TRADER_LIMITS));
        assertThat(engine.process(new SetTraderLimits(1, 0, some))).containsExactly(
                new TraderCommandRejected(3, 1, 0, INVALID_TRADER_LIMITS));
        assertThat(engine.process(new SetTraderLimits(-1, 7, some))).containsExactly(
                new TraderCommandRejected(4, -1, 7, INVALID_TRADER_LIMITS));
        assertThat(engine.process(new SetTraderLimits(1, -7, some))).containsExactly(
                new TraderCommandRejected(5, 1, -7, INVALID_TRADER_LIMITS));
        assertThat(engine.process(new SetTraderLimits(1, 8, new MemberLimits(0, 0, 0, 0, -1)))).containsExactly(
                new TraderCommandRejected(6, 1, 8, INVALID_TRADER_LIMITS));
        assertThat(engine.snapshot().traders()).containsExactly(new TraderState(1, 7, some, false, 0));
        assertThat(engine.snapshot().members()).as("the member's own limits are untouched").isEmpty();
        assertThat(engine.traderState(1, 7).limits()).isEqualTo(some);
        assertThatNullPointerException().isThrownBy(() -> new SetTraderLimits(1, 7, null));

        engine.process(new SetTraderLimits(1, 7, NONE));
        assertThat(engine.snapshot().traders()).as("no limits again: back to the default").isEmpty();
    }

    @Test
    @Rulebook("RK-010")
    void eachTraderLimitHoldsAtItsBoundary() {
        traderLimits(1, 7, new MemberLimits(10, 1_000, 500, 0, 0));
        assertThat(rejection(limit(1, 7, BUY, 50, 11))).isEqualTo(RISK_ORDER_QUANTITY);
        assertThat(accepted(limit(1, 7, BUY, 50, 10))).isTrue();
        assertThat(rejection(limit(1, 7, BUY, 101, 10))).isEqualTo(RISK_ORDER_NOTIONAL);
        assertThat(accepted(limit(1, 7, BUY, 100, 10))).isTrue();               // 1000: on the limit
        assertThat(accepted(limit(1, 8, BUY, 101, 500))).as("another trader").isTrue();
        assertThat(accepted(limit(1, 0, BUY, 101, 500))).as("the member itself").isTrue();

        engine.process(MassCancel.all());
        limit(2, 0, SELL, 100, 1);
        limit(2, 0, BUY, 100, 1);                                               // a trade at 100: the collar starts
        limit(2, 0, BUY, 90, 100);                                              // liquidity for market orders
        assertThat(rejection(limit(1, 7, SELL, 106, 1))).isEqualTo(RISK_PRICE_COLLAR);
        assertThat(rejection(limit(1, 7, BUY, 94, 1))).isEqualTo(RISK_PRICE_COLLAR);
        assertThat(accepted(limit(1, 7, SELL, 105, 1))).isTrue();
        assertThat(accepted(limit(1, 7, BUY, 95, 1))).isTrue();
        assertThat(rejection(engine.process(new StopOrder(BUY, 101, 107, 1), 1, 7))).isEqualTo(RISK_PRICE_COLLAR);
        assertThat(rejection(engine.process(new MarketOrder(SELL, 11), 1, 7))).isEqualTo(RISK_ORDER_QUANTITY);
        traderLimits(1, 7, new MemberLimits(0, 999, 0, 0, 0));
        assertThat(rejection(engine.process(new MarketOrder(SELL, 10), 1, 7))).as("10 at the last trade, 100")
                .isEqualTo(RISK_ORDER_NOTIONAL);
        assertThat(accepted(engine.process(new MarketOrder(SELL, 9), 1, 7))).isTrue();
    }

    @Test
    @Rulebook("RK-010")
    void aTradersOpenOrdersCountItsOwnRestingOrdersAndStopsOnly() {
        traderLimits(1, 7, new MemberLimits(0, 0, 0, 2, 0));
        limit(1, 8, BUY, 90, 1);                                                // another trader's
        limit(1, 0, BUY, 90, 1);                                                // the member's own
        long resting = ((OrderAccepted) limit(1, 7, BUY, 90, 1).getFirst()).orderId();
        engine.process(new StopOrder(BUY, 120, 1), 1, 7);
        assertThat(rejection(limit(1, 7, BUY, 89, 1))).isEqualTo(RISK_OPEN_ORDERS);
        assertThat(engine.process(new ReplaceOrder(resting, 91, 2), 1, 7)).as("a replace is not a new open order")
                .first().isInstanceOf(OrderReplaced.class);
        assertThat(accepted(limit(1, 8, BUY, 89, 1))).isTrue();

        limit(2, 0, SELL, 91, 1);                                               // fills half of it
        assertThat(rejection(limit(1, 7, BUY, 89, 1))).as("still open").isEqualTo(RISK_OPEN_ORDERS);
        limit(2, 0, SELL, 91, 1);                                               // fills the rest
        assertThat(accepted(limit(1, 7, BUY, 88, 1))).isTrue();
        assertThat(rejection(limit(1, 7, BUY, 87, 1))).isEqualTo(RISK_OPEN_ORDERS);
        engine.process(MassCancel.all(), 1, 7);
        assertThat(accepted(limit(1, 7, BUY, 87, 1))).as("cancelled orders and stops are not open").isTrue();
    }

    @Test
    @Rulebook({"RK-010", "RK-011"})
    void aTradersPositionLimitCountsItsOwnPositionAndOpenOrders() {
        traderLimits(1, 7, new MemberLimits(0, 0, 0, 0, 10));
        assertThat(accepted(limit(1, 7, BUY, 90, 6))).isTrue();
        assertThat(rejection(limit(1, 7, BUY, 89, 5))).isEqualTo(RISK_POSITION);
        assertThat(accepted(limit(1, 7, BUY, 89, 4))).as("6 + 4: on the limit").isTrue();
        assertThat(accepted(limit(1, 8, BUY, 89, 50))).as("another trader").isTrue();
        assertThat(accepted(limit(1, 7, SELL, 120, 10))).isTrue();
        assertThat(rejection(engine.process(new StopOrder(SELL, 80, 1), 1, 7))).isEqualTo(RISK_POSITION);
        engine.process(MassCancel.all(), 1, 7);

        limit(2, 0, BUY, 100, 6);
        limit(1, 7, SELL, 100, 6);                                              // trader 7 is now short 6
        assertThat(engine.traderNetPosition(1, 7)).isEqualTo(-6);
        assertThat(rejection(limit(1, 7, SELL, 110, 5))).isEqualTo(RISK_POSITION);
        long sell = ((OrderAccepted) limit(1, 7, SELL, 110, 4).getFirst()).orderId();
        List<Event> refused = engine.process(new ReplaceOrder(sell, 110, 5), 1, 7);
        assertThat(refused).as("its new quantity instead of its old")
                .containsExactly(new ReplaceRejected(refused.getFirst().sequence(), sell, RISK_POSITION));
        assertThat(engine.process(new ReplaceOrder(sell, 110, 3), 1, 7)).first().isInstanceOf(OrderReplaced.class);
        assertThat(rejection(limit(1, 7, BUY, 50, 17))).as("a buy covers the short first: -6 + 17").isEqualTo(RISK_POSITION);
        assertThat(accepted(limit(1, 7, BUY, 50, 16))).isTrue();
    }

    @Test
    @Rulebook({"RK-010", "RK-002"})
    void theMembersChecksComeFirstThenTheTradersInOrder() {
        engine.process(new SetMemberLimits(1, new MemberLimits(20, 0, 0, 0, 0)));
        traderLimits(1, 7, new MemberLimits(10, 0, 0, 0, 0));
        assertThat(rejection(limit(1, 7, BUY, 90, 21))).as("the member's limit first").isEqualTo(RISK_ORDER_QUANTITY);
        assertThat(rejection(limit(1, 7, BUY, 90, 11))).as("then the trader's").isEqualTo(RISK_ORDER_QUANTITY);
        assertThat(accepted(limit(1, 0, BUY, 90, 11))).as("the member itself has the member's limits only").isTrue();

        engine.process(new SuspendTrader(1, 7));
        assertThat(rejection(limit(1, 7, BUY, 90, 21))).as("the member's limits before the trader's suspension")
                .isEqualTo(RISK_ORDER_QUANTITY);
        assertThat(rejection(limit(1, 7, BUY, 90, 11))).as("the suspension before the trader's limits")
                .isEqualTo(TRADER_SUSPENDED);
        engine.process(new SuspendMember(1));
        assertThat(rejection(limit(1, 7, BUY, 90, 1))).isEqualTo(MEMBER_SUSPENDED);

        traderLimits(2, 7, new MemberLimits(0, 1_000, 0, 0, 0));
        assertThat(rejection(limit(2, 7, BUY, 101, 10))).as("a member without limits of its own")
                .isEqualTo(RISK_ORDER_NOTIONAL);
        assertThat(rejection(engine.process(new StopOrder(BUY, 101, 0, 10), 2, 7))).as("the stop price counts")
                .isEqualTo(RISK_ORDER_NOTIONAL);
        assertThat(accepted(limit(2, 8, BUY, 101, 10))).as("a trader without limits").isTrue();
    }

    @Test
    @Rulebook("RK-012")
    void theTraderKillSwitchCancelsItsOrdersInOrderIdAndBlocksItUntilResumed() {
        limit(1, 7, BUY, 90, 4);                                                // 1
        limit(1, 8, BUY, 91, 5);                                                // 2
        engine.process(new LimitOrder(BUY, 80, 9, TimeInForce.GTC, false, 3), 1, 7);   // 3, an iceberg
        engine.process(new StopOrder(SELL, 70, 2), 1, 7);                       // 4
        limit(1, 0, BUY, 85, 1);                                                // 5
        limit(2, 7, BUY, 84, 1);                                                // 6
        limit(1, 7, SELL, 120, 2);                                              // 7

        assertThat(engine.process(new SuspendTrader(1, 7))).containsExactly(
                new TraderSuspended(15, 1, 7, 4),
                new OrderCancelled(16, 1, 4, KILL_SWITCH),
                new OrderCancelled(17, 3, 9, KILL_SWITCH),
                new OrderCancelled(18, 4, 2, KILL_SWITCH),
                new OrderCancelled(19, 7, 2, KILL_SWITCH));
        assertThat(engine.book().restingQuantity(2)).isEqualTo(5);
        assertThat(engine.book().restingQuantity(5)).isEqualTo(1);
        assertThat(engine.book().restingQuantity(6)).isEqualTo(1);
        assertThat(engine.traderState(1, 7).suspended()).isTrue();

        assertThat(limit(1, 7, BUY, 90, 1)).containsExactly(new OrderRejected(20, 8, TRADER_SUSPENDED));
        assertThat(rejection(engine.process(new StopOrder(SELL, 70, 2), 1, 7))).isEqualTo(TRADER_SUSPENDED);
        assertThat(rejection(engine.process(new MarketOrder(SELL, 1), 1, 7))).isEqualTo(TRADER_SUSPENDED);
        assertThat(accepted(limit(1, 8, BUY, 90, 1))).as("another trader").isTrue();
        assertThat(accepted(limit(1, 0, BUY, 90, 1))).as("the member itself").isTrue();
        List<Event> massCancel = engine.process(MassCancel.all(), 1, 7);
        assertThat(massCancel).containsExactly(new MassCancelled(massCancel.getFirst().sequence(), 1, null, 0, 7));

        List<Event> resumed = engine.process(new ResumeTrader(1, 7));
        assertThat(resumed).containsExactly(new TraderResumed(resumed.getFirst().sequence(), 1, 7));
        assertThat(accepted(limit(1, 7, BUY, 90, 1))).isTrue();
        assertThat(engine.book().restingQuantity(1)).as("cancelled orders do not come back").isZero();
    }

    @Test
    @Rulebook({"RK-012", "RK-010"})
    void aSuspendedTradersReplaceIsRefusedButItsCancelIsAccepted() {
        // a suspended trader has no open orders, unless restored with some: its replace is refused, even by the
        // member itself, and its cancel accepted
        MatchingEngine restored = MatchingEngine.restore(new EngineSnapshot(INSTRUMENT, 4, 1,
                List.of(new RestingOrder(1, BUY, 90, 4, false, 0, 4, SelfTradeInstruction.NONE, false, 1, 7),
                        new RestingOrder(2, BUY, 89, 4, false, 0, 4, SelfTradeInstruction.NONE, false, 1, 7),
                        new RestingOrder(3, BUY, 88, 4, false, 0, 4, SelfTradeInstruction.NONE, false, 1, 7)),
                0, List.of(), TradingPhase.CONTINUOUS, 0, List.of(), List.of(new TraderState(1, 7, NONE, true, 0))));
        assertThat(restored.process(new ReplaceOrder(1, 90, 3), 1, 7)).containsExactly(
                new ReplaceRejected(1, 1, TRADER_SUSPENDED));
        assertThat(restored.process(new ReplaceOrder(1, 90, 3), 1, 0)).as("the member itself, for its trader")
                .containsExactly(new ReplaceRejected(2, 1, TRADER_SUSPENDED));
        assertThat(restored.process(new ReplaceOrder(1, 90, 3), 0)).as("the operator")
                .containsExactly(new OrderReplaced(3, 1, BUY, 90, 3, true));
        assertThat(restored.process(new CancelOrder(1), 1, 7)).containsExactly(new OrderCancelled(4, 1, 3, CLIENT_REQUEST));
        assertThat(restored.process(new CancelOrder(3), 1, 0)).as("the member itself")
                .containsExactly(new OrderCancelled(5, 3, 4, CLIENT_REQUEST));
        assertThat(restored.process(MassCancel.all(), 1, 7)).containsExactly(
                new MassCancelled(6, 1, null, 1, 7), new OrderCancelled(7, 2, 4, MASS_CANCEL));
    }

    @Test
    @Rulebook({"RK-010", "MB-007"})
    void aReplaceByTraderZeroIsCheckedAgainstTheOrdersTraderAtEachBoundary() {
        traderLimits(1, 7, new MemberLimits(10, 1_000, 0, 1, 0));
        long order = ((OrderAccepted) limit(1, 7, BUY, 90, 6).getFirst()).orderId();
        assertThat(rejection(engine.process(new ReplaceOrder(order, 90, 11), 1, 0))).as("the trader's quantity")
                .isEqualTo(RISK_ORDER_QUANTITY);
        assertThat(engine.process(new ReplaceOrder(order, 90, 10), 1, 0)).as("10: on the limit")
                .first().isInstanceOf(OrderReplaced.class);
        assertThat(rejection(engine.process(new ReplaceOrder(order, 101, 10), 1, 0))).as("the trader's notional")
                .isEqualTo(RISK_ORDER_NOTIONAL);
        assertThat(engine.process(new ReplaceOrder(order, 100, 10), 1, 0)).as("1000: on the limit")
                .first().isInstanceOf(OrderReplaced.class);
        assertThat(engine.process(new ReplaceOrder(order, 100, 9), 1, 0)).as("its one open order is not a new one")
                .first().isInstanceOf(OrderReplaced.class);
        assertThat(engine.process(new ReplaceOrder(order, 10, 100), 0)).as("the operator is not checked")
                .first().isInstanceOf(OrderReplaced.class);
        assertThat(engine.process(new ReplaceOrder(order, 10, 10), 1, 0)).first().isInstanceOf(OrderReplaced.class);

        traderLimits(1, 7, NONE);
        limit(2, 0, BUY, 100, 2);
        limit(1, 7, SELL, 100, 2);                                              // trader 7 is short 2, its buy of 10
        assertThat(engine.traderNetPosition(1, 7)).isEqualTo(-2);
        traderLimits(1, 7, new MemberLimits(0, 0, 0, 0, 7));
        assertThat(rejection(engine.process(new ReplaceOrder(order, 10, 10), 1, 0)))
                .as("-2 + 10 over 7: the trader's position, not the member's").isEqualTo(RISK_POSITION);
        assertThat(engine.process(new ReplaceOrder(order, 10, 9), 1, 0)).as("-2 + 9: on the limit")
                .first().isInstanceOf(OrderReplaced.class);
        assertThat(accepted(limit(1, 0, BUY, 10, 50))).as("the member's own new order: the member's limits only")
                .isTrue();

        engine.process(new SetMemberLimits(1, new MemberLimits(5, 0, 0, 0, 0)));
        assertThat(rejection(engine.process(new ReplaceOrder(order, 10, 10), 1, 0))).as("the member's limits first")
                .isEqualTo(RISK_ORDER_QUANTITY);
    }

    @Test
    @Rulebook("RK-012")
    void badTraderSuspensionsAreRefusedAndTheMembersResumeLeavesTheTraderSuspended() {
        assertThat(engine.process(new SuspendTrader(0, 7))).containsExactly(
                new TraderCommandRejected(1, 0, 7, INVALID_TRADER));
        assertThat(engine.process(new SuspendTrader(1, 0))).containsExactly(
                new TraderCommandRejected(2, 1, 0, INVALID_TRADER));
        assertThat(engine.process(new SuspendTrader(-1, 7))).containsExactly(
                new TraderCommandRejected(3, -1, 7, INVALID_TRADER));
        assertThat(engine.process(new ResumeTrader(1, 7))).containsExactly(
                new TraderCommandRejected(4, 1, 7, INVALID_TRADER));
        assertThat(engine.process(new SuspendTrader(1, 7))).containsExactly(new TraderSuspended(5, 1, 7, 0));
        assertThat(engine.process(new SuspendTrader(1, 7))).containsExactly(
                new TraderCommandRejected(6, 1, 7, INVALID_TRADER));
        engine.process(new SetTraderLimits(1, 8, new MemberLimits(1, 0, 0, 0, 0)));
        assertThat(engine.process(new ResumeTrader(1, 8))).as("limits, but not suspended").containsExactly(
                new TraderCommandRejected(8, 1, 8, INVALID_TRADER));

        engine.process(new SuspendMember(1));
        engine.process(new ResumeMember(1));
        assertThat(rejection(limit(1, 7, BUY, 90, 1))).isEqualTo(TRADER_SUSPENDED);
        assertThat(accepted(limit(1, 8, BUY, 90, 1))).isTrue();
        assertThat(engine.process(new ResumeTrader(1, 7))).containsExactly(new TraderResumed(14, 1, 7));
        assertThat(engine.process(new ResumeTrader(1, 7))).containsExactly(
                new TraderCommandRejected(15, 1, 7, INVALID_TRADER));
        assertThat(engine.snapshot().traders()).containsExactly(
                new TraderState(1, 8, new MemberLimits(1, 0, 0, 0, 0), false, 0));
    }

    @Test
    @Rulebook({"MB-008", "RK-010"})
    void aRestoredEngineEnforcesTraderLimitsOverItsOrdersAndStops() {
        traderLimits(1, 7, new MemberLimits(0, 0, 0, 3, 10));
        limit(1, 7, BUY, 90, 4);
        engine.process(new StopOrder(BUY, 120, 3), 1, 7);
        engine.process(new SuspendTrader(1, 9));
        limit(2, 0, SELL, 90, 1);                                               // trader 7 buys 1
        EngineSnapshot snapshot = engine.snapshot();
        assertThat(snapshot.traders()).containsExactly(
                new TraderState(1, 7, new MemberLimits(0, 0, 0, 3, 10), false, 1),
                new TraderState(1, 9, NONE, true, 0));

        MatchingEngine restored = MatchingEngine.restore(snapshot);
        assertThat(restored.snapshot()).isEqualTo(snapshot);
        assertThat(rejection(restored.process(new LimitOrder(BUY, 80, 4), 1, 7))).as("1 + 3 + 3 + 4")
                .isEqualTo(RISK_POSITION);
        assertThat(accepted(restored.process(new LimitOrder(BUY, 80, 3), 1, 7))).isTrue();
        assertThat(rejection(restored.process(new LimitOrder(SELL, 130, 1), 1, 7))).isEqualTo(RISK_OPEN_ORDERS);
        assertThat(rejection(restored.process(new LimitOrder(SELL, 130, 1), 1, 9))).isEqualTo(TRADER_SUSPENDED);
        restored.process(new CancelOrder(2), 1, 7);
        assertThat(accepted(restored.process(new LimitOrder(SELL, 130, 1), 1, 7))).as("the stop no longer counts")
                .isTrue();
    }

    @Test
    @Rulebook("RK-014")
    void aTradersExposureIsItsOwnOrdersStopsAndPosition() {
        assertThat(engine.exposureTicks(1, 7)).isZero();
        limit(1, 7, BUY, 100, 5);
        limit(1, 8, BUY, 90, 2);
        limit(1, 0, BUY, 80, 1);
        engine.process(new StopOrder(SELL, 70, 60, 2), 1, 7);
        assertThat(engine.exposureTicks(1, 7)).as("500 resting, a stop at 70 for 2").isEqualTo(640);
        assertThat(engine.exposureTicks(1, 8)).isEqualTo(180);
        assertThat(engine.exposureTicks(1, 0)).as("trader 0 is the member: all of it").isEqualTo(engine.exposureTicks(1))
                .isEqualTo(500 + 180 + 80 + 140);
        limit(2, 0, SELL, 100, 3);                                              // trader 7 buys 3 at 100
        assertThat(engine.exposureTicks(1, 7)).as("2 resting, 3 held at 100, the stop").isEqualTo(200 + 300 + 140);
        limit(2, 0, SELL, 100, 2);
        assertThat(engine.exposureTicks(1, 7)).as("5 held at 100, the stop").isEqualTo(500 + 140);
        limit(2, 0, SELL, 90, 2);                                               // trader 8 buys: the last trade is 90
        assertThat(engine.exposureTicks(1, 7)).as("the position at the last trade").isEqualTo(450 + 140);
        assertThat(engine.exposureTicks(1, 8)).as("2 held at 90").isEqualTo(180);
        MatchingEngine restored = MatchingEngine.restore(engine.snapshot());
        assertThat(restored.exposureTicks(1, 7)).as("rebuilt from a snapshot").isEqualTo(engine.exposureTicks(1, 7));
        assertThat(restored.exposureTicks(1, 9)).isZero();
    }

    @Test
    @Rulebook("RK-014")
    void aTradersExposureBeyondTheRangeReadsAsTheMostThereIs() {
        long price = 1L << 32;
        long quantity = 1L << 30;
        MatchingEngine big = new MatchingEngine(new Instrument("BIG", quantity, price));
        for (int i = 0; i < 3; i++) {
            big.process(new LimitOrder(SELL, price, quantity), 2);
            big.process(new LimitOrder(BUY, price, quantity), 1, 5);
        }
        assertThat(big.exposureTicks(1, 5)).as("position times price past the range").isEqualTo(Long.MAX_VALUE);
        MatchingEngine fresh = new MatchingEngine(new Instrument("BIG", quantity, price));
        fresh.process(new LimitOrder(BUY, price, quantity), 3, 1);
        fresh.process(new StopOrder(BUY, price, quantity), 3, 1);
        assertThat(fresh.exposureTicks(3, 1)).as("an order and a stop together past the range")
                .isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @Rulebook("RK-014")
    void theBookTellsTheTraderOfAMembersRestingOrder() {
        long traders = ((OrderAccepted) limit(1, 7, BUY, 100, 5).getFirst()).orderId();
        long own = ((OrderAccepted) limit(1, 0, BUY, 90, 1).getFirst()).orderId();
        long stop = ((OrderAccepted) engine.process(new StopOrder(SELL, 70, 60, 2), 1, 7).getFirst()).orderId();
        assertThat(engine.book().traderOf(1, traders)).isEqualTo(7);
        assertThat(engine.book().traderOf(1, own)).as("the member's own").isZero();
        assertThat(engine.book().traderOf(2, traders)).as("another member's order").isEqualTo(-1);
        assertThat(engine.book().traderOf(1, stop)).as("a parked stop does not rest").isEqualTo(-1);
        assertThat(engine.book().traderOf(1, 999)).isEqualTo(-1);
    }
}
