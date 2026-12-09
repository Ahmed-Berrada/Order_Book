package io.github.ahmedberrada.lob.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.constraints.IntRange;

/**
 * Property-based tests: random command streams, checked against the rulebook invariants and against
 * {@link ReferenceEngine}. Prices are drawn from a narrow band so that orders cross often, and a few
 * invalid values and unknown cancels are mixed in.
 */
class MatchingEnginePropertyTest {

    private static final Instrument INSTRUMENT = new Instrument("PROP", 50, 110,
            List.of(new TickBand(1, 1), new TickBand(104, 2)), 300);

    /** Who sends the command at a position: the operator and three members, in a fixed rotation. */
    private static long member(int step) {
        return (step * 7 + step / 3) % 4;
    }

    /** The trader of that member: the member itself or one of two traders (MB-005); always 0 for the operator. */
    private static long trader(int step) {
        return member(step) == 0 ? 0 : (step * 5 + step / 4) % 3;
    }

    private static List<Event> process(MatchingEngine engine, Command command, int step) {
        return engine.process(command, member(step), trader(step));
    }

    @Provide
    Arbitrary<List<Command>> commands() {
        Arbitrary<Side> side = Arbitraries.of(Side.class);
        Arbitrary<Long> price = Arbitraries.frequencyOf(
                Tuple.of(30, Arbitraries.longs().between(95, 105)),
                Tuple.of(1, Arbitraries.of(-1L, 0L, 1L, 110L, 111L)));
        Arbitrary<Long> quantity = Arbitraries.frequencyOf(
                Tuple.of(30, Arbitraries.longs().between(1, 20)),
                Tuple.of(1, Arbitraries.of(-3L, 0L, 50L, 51L)));

        Arbitrary<TimeInForce> limitTif = Arbitraries.frequency(
                Tuple.of(6, TimeInForce.GTC), Tuple.of(1, TimeInForce.IOC), Tuple.of(1, TimeInForce.FOK),
                Tuple.of(3, TimeInForce.DAY));
        Arbitrary<TimeInForce> marketTif = Arbitraries.frequency(
                Tuple.of(6, TimeInForce.IOC), Tuple.of(2, TimeInForce.FOK), Tuple.of(1, TimeInForce.GTC),
                Tuple.of(1, TimeInForce.DAY));
        Arbitrary<Boolean> postOnly = Arbitraries.frequency(Tuple.of(4, false), Tuple.of(1, true));
        Arbitrary<Long> orderId = Arbitraries.longs().between(0, 80);

        Arbitrary<Long> display = Arbitraries.frequency(
                Tuple.of(5, 0L), Tuple.of(3, 1L), Tuple.of(3, 3L), Tuple.of(1, 25L), Tuple.of(1, -1L));
        // two groups, so that orders collide often; no group at all, and a few invalid groups
        Arbitrary<Long> group = Arbitraries.frequency(
                Tuple.of(6, 0L), Tuple.of(3, 1L), Tuple.of(3, 2L), Tuple.of(1, -1L));
        Arbitrary<SelfTradeInstruction> stp = Combinators.combine(group, Arbitraries.of(SelfTradeMode.class))
                .as(SelfTradeInstruction::new);
        // a few hidden orders, some of them with a display quantity, which is refused (PW-001)
        Arbitrary<Boolean> hidden = Arbitraries.frequency(Tuple.of(5, false), Tuple.of(1, true));
        Arbitrary<Command> limit = Combinators.combine(side, price, quantity, limitTif, postOnly, display, stp, hidden)
                .as((s, p, q, t, po, d, st, h) -> new LimitOrder(s, p, q, t, po, d, st, h));
        Arbitrary<Command> market = Combinators.combine(side, quantity, marketTif, stp)
                .as((s, q, t, st) -> new MarketOrder(s, q, t, st));
        Arbitrary<Command> cancel = orderId.map(id -> new CancelOrder(id));
        Arbitrary<Command> replace = Combinators.combine(orderId, price, quantity)
                .as((id, p, q) -> new ReplaceOrder(id, p, q));

        Arbitrary<Long> stopLimit = Arbitraries.frequency(Tuple.of(1, 0L), Tuple.of(2, 95L), Tuple.of(2, 105L),
                Tuple.of(1, -1L));
        Arbitrary<Command> stop = Combinators.combine(side, price, stopLimit, quantity, stp)
                .as((s, p, l, q, st) -> new StopOrder(s, p, l, q, st));
        Arbitrary<Command> phase = Arbitraries.frequency(
                Tuple.of(3, TradingPhase.CALL), Tuple.of(3, TradingPhase.CONTINUOUS), Tuple.of(1, TradingPhase.CLOSED))
                .map(SetPhase::new);
        Arbitrary<Long> limitValue = Arbitraries.frequency(Tuple.of(3, 0L), Tuple.of(2, 5L), Tuple.of(2, 12L),
                Tuple.of(1, 400L), Tuple.of(1, -1L));
        Arbitrary<Command> setLimits = Combinators.combine(Arbitraries.longs().between(0, 3), limitValue, limitValue,
                Arbitraries.of(0L, 200L, 500L), Arbitraries.of(0L, 2L, 4L), limitValue)
                .as((m, q, n, c, o, p) -> new SetMemberLimits(m, new MemberLimits(q, n, c, o, p)));
        Arbitrary<Command> suspend = Arbitraries.longs().between(0, 3).map(SuspendMember::new);
        Arbitrary<Command> resume = Arbitraries.longs().between(0, 3).map(ResumeMember::new);
        Arbitrary<Command> massCancel = Arbitraries.of(Side.BUY, Side.SELL).injectNull(0.4).map(MassCancel::new);
        Arbitrary<Long> traderId = Arbitraries.longs().between(0, 2);
        Arbitrary<Command> setTraderLimits = Combinators.combine(Arbitraries.longs().between(0, 3), traderId,
                limitValue, limitValue, Arbitraries.of(0L, 200L, 500L), Arbitraries.of(0L, 1L, 3L), limitValue)
                .as((m, t, q, n, c, o, p) -> new SetTraderLimits(m, t, new MemberLimits(q, n, c, o, p)));
        Arbitrary<Command> suspendTrader = Combinators.combine(Arbitraries.longs().between(0, 3), traderId)
                .as(SuspendTrader::new);
        Arbitrary<Command> resumeTrader = Combinators.combine(Arbitraries.longs().between(0, 3), traderId)
                .as(ResumeTrader::new);
        return Arbitraries.frequencyOf(Tuple.of(2, setLimits), Tuple.of(1, suspend), Tuple.of(1, resume),
                        Tuple.of(1, massCancel), Tuple.of(2, setTraderLimits), Tuple.of(1, suspendTrader),
                        Tuple.of(1, resumeTrader),
                        Tuple.of(6, limit), Tuple.of(1, market), Tuple.of(2, cancel),
                        Tuple.of(2, replace), Tuple.of(2, stop), Tuple.of(1, phase))
                .list().ofMaxSize(150);
    }

    @Property
    @Rulebook({"CT-001", "CT-002", "CT-003", "CT-004", "CT-005", "CT-006", "CT-007", "CT-008", "CT-009",
            "CT-010", "CT-011", "CT-012", "OT-001", "OT-002", "OT-003", "OT-004", "OT-005", "OT-006", "OT-007",
            "OT-008", "IC-001", "IC-002", "IC-003", "IC-004", "IC-005", "IC-006", "PW-001", "PW-005", "PW-007", "ST-001",
            "ST-002", "ST-003", "ST-004",
            "ST-005", "ST-006", "ST-007", "SP-001", "SP-002", "SP-003", "SP-004", "SP-005", "SP-006", "SP-007",
            "SP-008", "TP-001", "TP-002", "TP-003", "TP-004", "TP-005", "TP-006", "TP-007", "TP-008",
            "AU-001", "AU-002", "AU-004", "AU-005", "TK-001", "TK-002", "TK-003", "DY-001", "DY-002",
            "VI-001", "VI-002", "VI-003", "VI-004", "VI-005", "MB-001", "MB-002", "MB-003", "RK-001", "RK-002",
            "RK-003", "RK-004", "RK-005", "RK-006", "MB-005", "MB-006", "MB-007", "RK-009", "RK-010", "RK-011", "RK-012",
            "RK-013"})
    void producesExactlyTheSameEventsAsTheReferenceModel(@ForAll("commands") List<Command> commands) {
        MatchingEngine engine = new MatchingEngine(INSTRUMENT);
        ReferenceEngine reference = new ReferenceEngine(INSTRUMENT);

        for (int step = 0; step < commands.size(); step++) {
            Command command = commands.get(step);
            assertThat(process(engine, command, step)).as("events for %s", command)
                    .isEqualTo(reference.process(command, member(step), trader(step)));
            for (long member = 0; member < 4; member++) {
                assertThat(engine.netPosition(member)).as("position of %d", member)
                        .isEqualTo(reference.netPosition(member));
                for (long trader = 1; trader < 3; trader++) {
                    assertThat(engine.traderNetPosition(member, trader)).as("position of %d/%d", member, trader)
                            .isEqualTo(reference.traderNetPosition(member, trader));
                }
            }
        }
    }

    @Property
    @Rulebook({"CT-013", "IC-002", "AU-003", "PW-006"})
    void bookIsNeverCrossedAndHoldsOnlyPositiveQuantities(@ForAll("commands") List<Command> commands) {
        MatchingEngine engine = new MatchingEngine(INSTRUMENT);

        for (int step = 0; step < commands.size(); step++) {
            Command command = commands.get(step);
            process(engine, command, step);
            OrderBook book = engine.book();
            if (engine.phase() != TradingPhase.CALL && book.bestBid().isPresent() && book.bestAsk().isPresent()) {
                assertThat(book.bestBid().getAsLong()).isLessThan(book.bestAsk().getAsLong());
            }
            for (Side side : Side.values()) {
                assertThat(book.depth(side)).allSatisfy(level -> {
                    assertThat(level.quantity()).isPositive();
                    assertThat(level.orderCount()).isPositive();
                });
                // every resting order that is not hidden shows something, and never more than it holds (IC-002);
                // a hidden order shows nothing, not even its price (PW-006)
                java.util.Comparator<Long> best = side == Side.BUY ? java.util.Comparator.reverseOrder()
                        : java.util.Comparator.naturalOrder();
                java.util.TreeMap<Long, long[]> shown = new java.util.TreeMap<>(best);
                for (RestingOrder order : engine.snapshot().restingOrders()) {
                    if (order.side() == side && !order.hidden()) {
                        long[] totals = shown.computeIfAbsent(order.priceTicks(), p -> new long[2]);
                        totals[0]++;
                        totals[1] += order.remainingQuantity();
                    }
                }
                List<OrderBook.Level> displayed = book.displayedDepth(side);
                assertThat(displayed).extracting(OrderBook.Level::priceTicks).containsExactlyElementsOf(shown.keySet());
                for (OrderBook.Level level : displayed) {
                    long[] totals = shown.get(level.priceTicks());
                    assertThat(level.orderCount()).isEqualTo(totals[0]);
                    assertThat(level.quantity()).isBetween(totals[0], totals[1]);
                }
            }
        }
    }

    @Property
    @Rulebook({"CT-014", "OT-009", "ST-008"})
    void quantityIsConserved(@ForAll("commands") List<Command> commands) {
        MatchingEngine engine = new MatchingEngine(INSTRUMENT);
        Map<Long, Long> accepted = new HashMap<>();
        Map<Long, Long> filled = new HashMap<>();
        Map<Long, Long> cancelled = new HashMap<>();

        for (int step = 0; step < commands.size(); step++) {
            Command command = commands.get(step);
            for (Event event : process(engine, command, step)) {
                switch (event) {
                    case OrderAccepted e -> accepted.put(e.orderId(), quantityOf(command));
                    case TradeExecuted e -> {
                        filled.merge(e.takerOrderId(), e.quantity(), Long::sum);
                        filled.merge(e.makerOrderId(), e.quantity(), Long::sum);
                    }
                    case OrderCancelled e -> cancelled.merge(e.orderId(), e.cancelledQuantity(), Long::sum);
                    case OrderRejected e -> { }
                    case OrderRested e -> { }
                    case CancelRejected e -> { }
                    case OrderReplaced e -> accepted.put(e.orderId(), filled.getOrDefault(e.orderId(), 0L)
                            + cancelled.getOrDefault(e.orderId(), 0L) + e.quantity());
                    case ReplaceRejected e -> { }
                    case OrderReplenished e -> { }
                    case OrderParked e -> { }
                    case StopTriggered e -> { }
                    case PhaseChanged e -> { }
                    case PhaseChangeRejected e -> { }
                    case AuctionPriceDetermined e -> { }
                    case VolatilityInterruption e -> { }
                    case MemberLimitsChanged e -> { }
                    case MemberSuspended e -> { }
                    case MemberResumed e -> { }
                    case MemberCommandRejected e -> { }
                    case MassCancelled e -> { }
                    case TraderLimitsChanged e -> { }
                    case TraderSuspended e -> { }
                    case TraderResumed e -> { }
                    case TraderCommandRejected e -> { }
                }
            }

            long restingTotal = 0;
            for (var order : accepted.entrySet()) {
                long id = order.getKey();
                long resting = engine.book().restingQuantity(id) + engine.snapshot().parkedStops().stream()
                        .filter(stop -> stop.orderId() == id).mapToLong(ParkedStop::quantity).sum();
                restingTotal += resting;
                assertThat(filled.getOrDefault(id, 0L) + cancelled.getOrDefault(id, 0L) + resting)
                        .as("order %d", id).isEqualTo(order.getValue());
            }
            long depthTotal = 0;
            for (Side side : Side.values()) {
                depthTotal += engine.book().depth(side).stream().mapToLong(OrderBook.Level::quantity).sum();
            }
            long parkedTotal = engine.snapshot().parkedStops().stream().mapToLong(ParkedStop::quantity).sum();
            assertThat(depthTotal + parkedTotal).isEqualTo(restingTotal);
        }
    }

    @Property
    @Rulebook({"CT-010", "CT-011"})
    void orderIdsAndSequenceNumbersHaveNoGaps(@ForAll("commands") List<Command> commands) {
        MatchingEngine engine = new MatchingEngine(INSTRUMENT);
        long expectedSequence = 1;
        long expectedOrderId = 1;

        for (int step = 0; step < commands.size(); step++) {
            Command command = commands.get(step);
            List<Event> events = process(engine, command, step);
            for (Event event : events) {
                assertThat(event.sequence()).isEqualTo(expectedSequence++);
            }
            if (command instanceof LimitOrder || command instanceof MarketOrder || command instanceof StopOrder) {
                long orderId = switch (events.getFirst()) {
                    case OrderAccepted e -> e.orderId();
                    case OrderRejected e -> e.orderId();
                    default -> throw new AssertionError("new order must start with accept or reject: " + events);
                };
                assertThat(orderId).isEqualTo(expectedOrderId++);
            }
        }
    }

    @Property
    @Rulebook("CT-015")
    void sameCommandsAlwaysProduceTheSameEvents(@ForAll("commands") List<Command> commands) {
        MatchingEngine first = new MatchingEngine(INSTRUMENT);
        MatchingEngine second = new MatchingEngine(INSTRUMENT);

        List<Event> firstRun = new java.util.ArrayList<>();
        List<Event> secondRun = new java.util.ArrayList<>();
        for (int step = 0; step < commands.size(); step++) {
            firstRun.addAll(process(first, commands.get(step), step));
            secondRun.addAll(process(second, commands.get(step), step));
        }

        assertThat(secondRun).isEqualTo(firstRun);
    }

    @Property
    @Rulebook({"RS-010", "RS-005", "SP-009", "AU-006", "DY-003", "VI-006", "MB-004", "MB-008"})
    void restoringASnapshotAtAnyPointChangesNothing(
            @ForAll("commands") List<Command> commands, @ForAll @IntRange(max = 150) int split) {
        int at = Math.min(split, commands.size());
        MatchingEngine uninterrupted = new MatchingEngine(INSTRUMENT);
        MatchingEngine beforeSnapshot = new MatchingEngine(INSTRUMENT);
        for (int step = 0; step < at; step++) {
            process(uninterrupted, commands.get(step), step);
            process(beforeSnapshot, commands.get(step), step);
        }

        MatchingEngine restored = MatchingEngine.restore(beforeSnapshot.snapshot());
        for (int step = at; step < commands.size(); step++) {
            assertThat(process(restored, commands.get(step), step))
                    .isEqualTo(process(uninterrupted, commands.get(step), step));
        }
        assertThat(restored.snapshot()).isEqualTo(uninterrupted.snapshot());
    }

    private static long quantityOf(Command command) {
        return switch (command) {
            case LimitOrder order -> order.quantity();
            case MarketOrder order -> order.quantity();
            case CancelOrder cancel -> throw new AssertionError("a cancel is never accepted");
            case ReplaceOrder replace -> throw new AssertionError("a replace is never accepted");
            case StopOrder stop -> stop.quantity();
            case SetPhase setPhase -> throw new AssertionError("a phase change is never accepted");
            case SetMemberLimits set -> throw new AssertionError("a member command is never accepted");
            case SuspendMember suspend -> throw new AssertionError("a member command is never accepted");
            case ResumeMember resume -> throw new AssertionError("a member command is never accepted");
            case MassCancel massCancel -> throw new AssertionError("a mass cancel is never accepted");
            case SetTraderLimits set -> throw new AssertionError("a trader command is never accepted");
            case SuspendTrader suspend -> throw new AssertionError("a trader command is never accepted");
            case ResumeTrader resume -> throw new AssertionError("a trader command is never accepted");
        };
    }
}
