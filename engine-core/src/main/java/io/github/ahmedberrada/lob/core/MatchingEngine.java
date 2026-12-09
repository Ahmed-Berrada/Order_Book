package io.github.ahmedberrada.lob.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Price-time priority matching engine for one instrument, as specified in
 * {@code docs/rulebook/continuous-trading.md} and {@code docs/rulebook/order-types.md}.
 *
 * <p>Not thread-safe by contract: an instance is owned by exactly one thread (ADR-0001 §2).
 * Deterministic: the same commands always produce the same events (CT-015).
 */
public final class MatchingEngine {

    private final Instrument instrument;
    private final OrderBook book = new OrderBook();
    private long nextOrderId = 1;
    private long nextSequence = 1;
    /** Whether the last {@link #match} stopped because of self-trade prevention (SP-002, SP-004). */
    private boolean selfTradeStopped;
    /** Price of the most recent trade, 0 before the first one. */
    private long lastTradePrice;
    /** Stop orders waiting for their trigger, by order ID, hence in arrival order (ST-005). */
    private final TreeMap<Long, ParkedStop> parkedStops = new TreeMap<>();
    private TradingPhase phase = TradingPhase.CONTINUOUS;
    /** What the engine keeps per member (MB-004), created on first use. */
    private final TreeMap<Long, MemberRecord> members = new TreeMap<>();
    /** What members have parked as stop orders, for their open-order and position limits (RK-002). */
    private final java.util.Map<Long, Exposure> parkedExposures = new java.util.HashMap<>();
    /** What the engine keeps per trader of a member, other than trader 0 (MB-008), created on first use. */
    private final TreeMap<TraderKey, TraderRecord> traders = new TreeMap<>();
    /** What traders other than 0 have parked as stop orders, for their own limits (RK-010). */
    private final java.util.Map<TraderKey, Exposure> parkedTraderExposures = new java.util.HashMap<>();
    /** The member the command being processed is for (MB-001). */
    private long currentMember;
    /** The trader of that member the command is for, 0 for the member itself (MB-005). */
    private long currentTrader;
    /** The price continuous trades are compared with for volatility, 0 before the first trade (VI-001). */
    private long referencePrice;
    /** Whether the last {@link #match} stopped at the volatility band (VI-002), and where. */
    private boolean breached;
    private long breachPrice;
    /** A breach of the command being processed, to be followed by the move to CALL (VI-003). */
    private boolean interruptionPending;
    /** Lowest and highest trade prices of the command being processed, cascades included (ST-004). */
    private long commandLowTrade;
    private long commandHighTrade;

    /** A member's limits, suspension and net position. */
    private static final class MemberRecord {
        MemberLimits limits = MemberLimits.NONE;
        boolean suspended;
        long netPosition;

        boolean isDefault() {
            return limits.equals(MemberLimits.NONE) && !suspended && netPosition == 0;
        }
    }

    /** A trader's limits, suspension and net position (MB-008). */
    private static final class TraderRecord {
        MemberLimits limits = MemberLimits.NONE;
        boolean suspended;
        long netPosition;

        boolean isDefault() {
            return limits.equals(MemberLimits.NONE) && !suspended && netPosition == 0;
        }
    }

    public MatchingEngine(Instrument instrument) {
        this.instrument = Objects.requireNonNull(instrument, "instrument");
    }

    /**
     * Rebuilds an engine from a snapshot. The result is indistinguishable from the engine the snapshot
     * was taken from: same queues, same next order ID, same next sequence number.
     *
     * @throws IllegalArgumentException if the snapshot is inconsistent
     */
    public static MatchingEngine restore(EngineSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        if (snapshot.nextOrderId() < 1 || snapshot.nextSequence() < 1) {
            throw new IllegalArgumentException("next order ID and next sequence must be positive");
        }
        MatchingEngine engine = new MatchingEngine(snapshot.instrument());
        engine.phase = snapshot.phase();
        boolean call = snapshot.phase() == TradingPhase.CALL;
        engine.nextOrderId = snapshot.nextOrderId();
        engine.nextSequence = snapshot.nextSequence();
        for (RestingOrder order : snapshot.restingOrders()) {
            if (order.orderId() < 1 || order.orderId() >= snapshot.nextOrderId()) {
                throw new IllegalArgumentException("order ID out of range: " + order);
            }
            if (engine.book.restingQuantity(order.orderId()) != 0) {
                throw new IllegalArgumentException("duplicate order ID: " + order);
            }
            if (order.remainingQuantity() <= 0 || order.remainingQuantity() > snapshot.instrument().maxOrderQuantity()
                    || order.priceTicks() <= 0 || order.priceTicks() > snapshot.instrument().maxPriceTicks()
                    || !hasValidPeak(order, call) || order.selfTrade().group() < 0
                    || !isValidParty(order.memberId(), order.traderId())) {
                throw new IllegalArgumentException("invalid resting order: " + order);
            }
            Order restored = new Order(order.orderId(), order.side(), order.priceTicks(), order.remainingQuantity(),
                    order.postOnly(), order.displayQuantity(), order.selfTrade(), order.day(), order.memberId(),
                    order.traderId(), order.hidden());
            restored.displayed = order.displayedQuantity();
            engine.book.rest(restored);
        }
        OrderBook book = engine.book;
        if (!call && book.bestBid().isPresent() && book.bestAsk().isPresent()
                && book.bestBid().getAsLong() >= book.bestAsk().getAsLong()) {
            throw new IllegalArgumentException("snapshot book is crossed");
        }
        Instrument instrument = snapshot.instrument();
        if (snapshot.lastTradePriceTicks() < 0 || snapshot.lastTradePriceTicks() > instrument.maxPriceTicks()) {
            throw new IllegalArgumentException("invalid last trade price: " + snapshot.lastTradePriceTicks());
        }
        engine.lastTradePrice = snapshot.lastTradePriceTicks();
        if (snapshot.referencePriceTicks() < 0 || snapshot.referencePriceTicks() > instrument.maxPriceTicks()) {
            throw new IllegalArgumentException("invalid reference price: " + snapshot.referencePriceTicks());
        }
        engine.referencePrice = snapshot.referencePriceTicks();
        long previous = -1;
        for (MemberState state : snapshot.members()) {
            if (state.memberId() < 0 || state.memberId() <= previous || !state.limits().isValid()
                    || (state.memberId() == 0 && state.suspended())) {
                throw new IllegalArgumentException("invalid member state: " + state);
            }
            previous = state.memberId();
            MemberRecord record = engine.members.computeIfAbsent(state.memberId(), id -> new MemberRecord());
            record.limits = state.limits();
            record.suspended = state.suspended();
            record.netPosition = state.netPosition();
        }
        TraderKey previousTrader = null;
        for (TraderState state : snapshot.traders()) {
            TraderKey key = new TraderKey(state.memberId(), state.traderId());
            if (state.memberId() <= 0 || state.traderId() <= 0 || !state.limits().isValid()
                    || (previousTrader != null && key.compareTo(previousTrader) <= 0)) {
                throw new IllegalArgumentException("invalid trader state: " + state);
            }
            previousTrader = key;
            TraderRecord record = new TraderRecord();
            record.limits = state.limits();
            record.suspended = state.suspended();
            record.netPosition = state.netPosition();
            engine.traders.put(key, record);
        }
        for (ParkedStop stop : snapshot.parkedStops()) {
            boolean valid = stop.orderId() >= 1 && stop.orderId() < snapshot.nextOrderId()
                    && book.restingQuantity(stop.orderId()) == 0 && !engine.parkedStops.containsKey(stop.orderId())
                    && stop.quantity() > 0 && stop.quantity() <= instrument.maxOrderQuantity()
                    && stop.stopPriceTicks() > 0 && stop.stopPriceTicks() <= instrument.maxPriceTicks()
                    && stop.limitPriceTicks() >= 0 && stop.limitPriceTicks() <= instrument.maxPriceTicks()
                    && stop.selfTrade().group() >= 0 && isValidParty(stop.memberId(), stop.traderId());
            if (!valid) {
                throw new IllegalArgumentException("invalid parked stop: " + stop);
            }
            engine.parkedStops.put(stop.orderId(), stop);
            engine.park(stop);
        }
        return engine;
    }

    /** A member, and a trader of it: neither negative, and only trader 0 for member 0 (MB-005). */
    private static boolean isValidParty(long memberId, long traderId) {
        return memberId >= 0 && traderId >= 0 && (memberId != 0 || traderId == 0);
    }

    /**
     * A fully visible order shows everything; an iceberg a peak between 1 and its display size; a hidden order, which
     * has no display size, nothing, in every phase (PW-001, PW-007).
     */
    private static boolean hasValidPeak(RestingOrder order, boolean call) {
        if (order.hidden()) {
            return order.displayQuantity() == 0;
        }
        if (call) {
            return order.displayedQuantity() == order.remainingQuantity();   // shown in full (TP-008)
        }
        if (order.displayQuantity() == 0) {
            return order.displayedQuantity() == order.remainingQuantity();
        }
        // a negative display size fails here too: no positive peak is below it
        return order.displayedQuantity() > 0
                && order.displayedQuantity() <= Math.min(order.displayQuantity(), order.remainingQuantity());
    }

    /** Captures the complete engine state (ADR-0003). */
    public EngineSnapshot snapshot() {
        return new EngineSnapshot(instrument, nextOrderId, nextSequence, book.restingOrders(), lastTradePrice,
                List.copyOf(parkedStops.values()), phase, referencePrice, memberStates(), traderStates());
    }

    private List<TraderState> traderStates() {
        List<TraderState> states = new ArrayList<>();
        traders.forEach((key, record) -> {
            if (!record.isDefault()) {
                states.add(new TraderState(key.memberId(), key.traderId(), record.limits, record.suspended,
                        record.netPosition));
            }
        });
        return states;
    }

    private List<MemberState> memberStates() {
        List<MemberState> states = new ArrayList<>();
        members.forEach((id, record) -> {
            if (!record.isDefault()) {
                states.add(new MemberState(id, record.limits, record.suspended, record.netPosition));
            }
        });
        return states;
    }

    /**
     * What a member has at stake in this instrument, in ticks times lots (RK-008): its open orders at their prices and
     * its parked stops at their limit (or stop) prices, both sides, plus its net position at the last trade price.
     */
    public long exposureTicks(long memberId) {
        MemberRecord record = members.get(memberId);
        return exposureTicks(book.exposureOf(memberId), parkedExposures.get(memberId),
                record == null ? 0 : record.netPosition);
    }

    /**
     * What a trader other than 0 has at stake in this instrument, in ticks times lots (RK-014): its own open orders and
     * parked stops, reckoned as its member's (RK-008), plus its own net position (RK-011) at the last trade price. For
     * trader 0, the member itself, what the member has at stake.
     */
    public long exposureTicks(long memberId, long traderId) {
        if (traderId == 0) {
            return exposureTicks(memberId);
        }
        TraderKey key = new TraderKey(memberId, traderId);
        TraderRecord record = traders.get(key);
        return exposureTicks(book.exposureOf(memberId, traderId), parkedTraderExposures.get(key),
                record == null ? 0 : record.netPosition);
    }

    /** Open orders, parked stops and a net position at the last trade price, saturating at the range's end. */
    private long exposureTicks(Exposure resting, Exposure parked, long netPosition) {
        long position = Math.abs(netPosition);
        long open = saturatedAdd(notional(resting), notional(parked));
        long held = position * lastTradePrice;
        return saturatedAdd(open, Math.multiplyHigh(position, lastTradePrice) != 0 || held < 0 ? Long.MAX_VALUE : held);
    }

    /** A sum that wrapped past the range reads as the most there is: never as less than is at stake. */
    private static long notional(Exposure exposure) {
        return exposure == null ? 0 : exposure.notional < 0 ? Long.MAX_VALUE : exposure.notional;
    }

    private static long saturatedAdd(long a, long b) {
        long sum = a + b;
        return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
    }

    /** The price of the last trade, in ticks, or 0 before the first. */
    public long lastTradePriceTicks() {
        return lastTradePrice;
    }

    /** A member's net position in lots: bought minus sold (RK-003). */
    public long netPosition(long memberId) {
        MemberRecord record = members.get(memberId);
        return record == null ? 0 : record.netPosition;
    }

    /** A trader's net position in lots: bought minus sold (RK-011); 0 for trader 0, which is the member. */
    public long traderNetPosition(long memberId, long traderId) {
        TraderRecord record = traders.get(new TraderKey(memberId, traderId));
        return record == null ? 0 : record.netPosition;
    }

    /** What the engine keeps about a trader (MB-008): its limits, suspension and net position. */
    public TraderState traderState(long memberId, long traderId) {
        TraderRecord record = traders.get(new TraderKey(memberId, traderId));
        return record == null ? new TraderState(memberId, traderId, MemberLimits.NONE, false, 0)
                : new TraderState(memberId, traderId, record.limits, record.suspended, record.netPosition);
    }

    private TraderRecord trader(long memberId, long traderId) {
        return traders.computeIfAbsent(new TraderKey(memberId, traderId), key -> new TraderRecord());
    }

    private MemberRecord member(long memberId) {
        return members.computeIfAbsent(memberId, id -> new MemberRecord());
    }

    private Exposure parkedExposure(long memberId) {
        return parkedExposures.computeIfAbsent(memberId, id -> new Exposure());
    }

    /** Counts a parked stop in its member's exposure and, for a trader other than 0, in its trader's. */
    private void park(ParkedStop stop) {
        parkedExposure(stop.memberId()).add(stop.side(), stop.quantity(), stop.exposurePriceTicks());
        if (stop.traderId() != 0) {
            parkedTraderExposures.computeIfAbsent(new TraderKey(stop.memberId(), stop.traderId()), k -> new Exposure())
                    .add(stop.side(), stop.quantity(), stop.exposurePriceTicks());
        }
    }

    /** The current trading phase (TP-001). */
    public TradingPhase phase() {
        return phase;
    }

    public Instrument instrument() {
        return instrument;
    }

    /** Read-only access to the resting orders. */
    public OrderBook book() {
        return book;
    }

    /** Applies one command for member 0 and returns its events, in the order of rulebook CT-012 and OT-008. */
    public List<Event> process(Command command) {
        return process(command, 0);
    }

    /**
     * Applies one command on behalf of a member itself, its trader 0 (MB-001).
     *
     * @throws IllegalArgumentException if the member ID is negative
     */
    public List<Event> process(Command command, long memberId) {
        return process(command, memberId, 0);
    }

    /**
     * Applies one command on behalf of a trader of a member (MB-005). Trader 0 is the member itself.
     *
     * @throws IllegalArgumentException if the member or trader ID is negative, or a trader other than 0 is named
     *                                  for member 0
     */
    public List<Event> process(Command command, long memberId, long traderId) {
        Objects.requireNonNull(command, "command");
        if (memberId < 0) {
            throw new IllegalArgumentException("member ID must not be negative: " + memberId);
        }
        if (traderId < 0 || (memberId == 0 && traderId != 0)) {
            throw new IllegalArgumentException("invalid trader " + traderId + " of member " + memberId);
        }
        currentMember = memberId;
        currentTrader = traderId;
        List<Event> events = new ArrayList<>();
        commandLowTrade = Long.MAX_VALUE;
        commandHighTrade = Long.MIN_VALUE;
        switch (command) {
            case LimitOrder order -> onLimitOrder(order, events);
            case MarketOrder order -> onMarketOrder(order, events);
            case CancelOrder cancel -> onCancel(cancel, events);
            case ReplaceOrder replace -> onReplace(replace, events);
            case StopOrder stop -> onStop(stop, events);
            case SetPhase setPhase -> onSetPhase(setPhase, events);
            case SetMemberLimits set -> onSetMemberLimits(set, events);
            case SuspendMember suspend -> onSuspend(suspend, events);
            case ResumeMember resume -> onResume(resume, events);
            case MassCancel massCancel -> onMassCancel(massCancel, events);
            case SetTraderLimits set -> onSetTraderLimits(set, events);
            case SuspendTrader suspend -> onSuspendTrader(suspend, events);
            case ResumeTrader resume -> onResumeTrader(resume, events);
        }
        if (phase == TradingPhase.CONTINUOUS && !interruptionPending) {
            releaseTriggeredStops(events);                       // TP-007
        }
        if (interruptionPending) {                               // VI-003
            interruptionPending = false;
            events.add(new VolatilityInterruption(nextSequence++, referencePrice, breachPrice));
            changePhase(TradingPhase.CALL, events);
        }
        return Collections.unmodifiableList(events);
    }

    private void onLimitOrder(LimitOrder order, List<Event> events) {
        long orderId = nextOrderId++;
        RejectReason reason = phase == TradingPhase.CLOSED
                || (phase == TradingPhase.CALL && (!order.timeInForce().rests() || order.postOnly()))
                ? RejectReason.NOT_ALLOWED_IN_PHASE : null;                                  // TP-004, TP-005
        if (reason == null) {
            reason = validateQuantity(order.quantity());
        }
        if (reason == null) {
            reason = validatePrice(order.priceTicks());
        }
        if (reason == null && order.postOnly() && !order.timeInForce().rests()) {
            reason = RejectReason.INVALID_TIME_IN_FORCE;
        }
        if (reason == null && order.postOnly() && wouldTrade(order.side(), order.priceTicks())) {
            reason = RejectReason.POST_ONLY_WOULD_TRADE;
        }
        if (reason == null && (order.displayQuantity() < 0 || order.displayQuantity() > order.quantity()
                || (order.displayQuantity() != 0 && !order.timeInForce().rests())
                || (order.hidden() && (order.displayQuantity() != 0 || !order.timeInForce().rests())))) {
            reason = RejectReason.INVALID_DISPLAY_QUANTITY;                                 // IC-001, PW-001
        }
        if (reason == null && order.selfTrade().group() < 0) {
            reason = RejectReason.INVALID_SELF_TRADE_GROUP;
        }
        if (reason == null) {
            reason = riskCheck(currentTrader, order.side(), order.priceTicks(), order.priceTicks(),
                    order.quantity(), 0, false);
        }
        if (reason != null) {
            events.add(new OrderRejected(nextSequence++, orderId, reason));
            return;
        }
        events.add(new OrderAccepted(nextSequence++, orderId));
        if (phase == TradingPhase.CALL) {
            long display = order.displayQuantity() == order.quantity() ? 0 : order.displayQuantity();
            enterCall(new Order(orderId, order.side(), order.priceTicks(), order.quantity(), false, display,
                    order.selfTrade(), order.timeInForce() == TimeInForce.DAY, currentMember, currentTrader,
                    order.hidden()), events);
            return;
        }

        if (order.timeInForce() == TimeInForce.FOK
                && book.availableQuantity(order.side(), withinBand(order.side(), order.priceTicks()),
                        order.quantity(), order.selfTrade().group()) < order.quantity()) {
            events.add(new OrderCancelled(nextSequence++, orderId, order.quantity(), CancelReason.FILL_OR_KILL));
            return;
        }
        long remaining = match(orderId, currentMember, currentTrader, order.side(), order.priceTicks(),
                order.quantity(), order.selfTrade(), events);
        if (selfTradeStopped) {
            cancelForSelfTrade(orderId, remaining, events);
            return;
        }
        if (remaining == 0) {
            return;
        }
        if (order.timeInForce().rests()) {
            // a display quantity equal to the quantity means fully visible (IC-001)
            long display = order.displayQuantity() == order.quantity() ? 0 : order.displayQuantity();
            Order rested = new Order(orderId, order.side(), order.priceTicks(), remaining, order.postOnly(), display,
                    order.selfTrade(), order.timeInForce() == TimeInForce.DAY, currentMember, currentTrader,
                    order.hidden());
            if (breached) {
                enterCall(rested, events);                                       // VI-003
            } else {
                rest(rested, events);
            }
        } else if (breached) {
            events.add(new OrderCancelled(nextSequence++, orderId, remaining, CancelReason.VOLATILITY_INTERRUPTION));
        } else {
            // A FOK order passed its check, so only an IOC order can have a remainder here.
            events.add(new OrderCancelled(nextSequence++, orderId, remaining, CancelReason.IMMEDIATE_OR_CANCEL));
        }
    }

    private void onMarketOrder(MarketOrder order, List<Event> events) {
        long orderId = nextOrderId++;
        RejectReason reason = phase == TradingPhase.CONTINUOUS ? validateQuantity(order.quantity())
                : RejectReason.NOT_ALLOWED_IN_PHASE;                                         // TP-004, TP-005
        if (reason == null && order.timeInForce().rests()) {
            reason = RejectReason.INVALID_TIME_IN_FORCE;
        }
        if (reason == null && order.selfTrade().group() < 0) {
            reason = RejectReason.INVALID_SELF_TRADE_GROUP;
        }
        if (reason == null && book.bestLevel(order.side().opposite()) == null) {
            reason = RejectReason.NO_LIQUIDITY;
        }
        if (reason == null) {
            reason = riskCheck(currentTrader, order.side(), 0, 0, order.quantity(), 0, false);
        }
        if (reason != null) {
            events.add(new OrderRejected(nextSequence++, orderId, reason));
            return;
        }
        events.add(new OrderAccepted(nextSequence++, orderId));

        long limit = marketLimit(order.side());
        if (order.timeInForce() == TimeInForce.FOK
                && book.availableQuantity(order.side(), withinBand(order.side(), limit), order.quantity(),
                        order.selfTrade().group())
                        < order.quantity()) {
            events.add(new OrderCancelled(nextSequence++, orderId, order.quantity(), CancelReason.FILL_OR_KILL));
            return;
        }
        long remaining = match(orderId, currentMember, currentTrader, order.side(), limit, order.quantity(),
                order.selfTrade(), events);
        if (selfTradeStopped) {
            cancelForSelfTrade(orderId, remaining, events);
        } else if (breached) {
            events.add(new OrderCancelled(nextSequence++, orderId, remaining, CancelReason.VOLATILITY_INTERRUPTION));
        } else if (remaining > 0) {
            events.add(new OrderCancelled(
                    nextSequence++, orderId, remaining, CancelReason.UNFILLED_MARKET_REMAINDER));
        }
    }

    private void onCancel(CancelOrder cancel, List<Event> events) {
        Order resting = book.find(cancel.orderId());
        ParkedStop parked = resting == null ? parkedStops.get(cancel.orderId()) : null;
        long owner = resting != null ? resting.memberId : parked != null ? parked.memberId() : -1;
        long ownerTrader = resting != null ? resting.traderId : parked != null ? parked.traderId() : -1;
        if (currentMember != 0 && (owner != currentMember                     // MB-003: absent or someone else's
                || (currentTrader != 0 && ownerTrader != currentTrader))) {  // MB-007: another trader's
            events.add(new CancelRejected(nextSequence++, cancel.orderId(), RejectReason.UNKNOWN_ORDER));
            return;
        }
        Order order = book.remove(cancel.orderId());
        ParkedStop stop = order == null ? removeParked(cancel.orderId()) : null;
        if (stop != null) {
            events.add(new OrderCancelled(nextSequence++, stop.orderId(), stop.quantity(), CancelReason.CLIENT_REQUEST));
        } else if (order == null) {
            events.add(new CancelRejected(nextSequence++, cancel.orderId(), RejectReason.UNKNOWN_ORDER));
        } else {
            events.add(new OrderCancelled(
                    nextSequence++, order.orderId, order.remainingQuantity, CancelReason.CLIENT_REQUEST));
        }
    }

    private void onReplace(ReplaceOrder replace, List<Event> events) {
        Order order = book.find(replace.orderId());
        RejectReason reason = phase == TradingPhase.CLOSED ? RejectReason.NOT_ALLOWED_IN_PHASE
                : order == null || (currentMember != 0 && (order.memberId != currentMember
                        || (currentTrader != 0 && order.traderId != currentTrader)))
                ? RejectReason.UNKNOWN_ORDER : validateQuantity(replace.quantity());       // MB-003, MB-007
        if (reason == null) {
            reason = validatePrice(replace.priceTicks());
        }
        if (reason == null && order.postOnly && wouldTrade(order.side, replace.priceTicks())) {
            reason = RejectReason.POST_ONLY_WOULD_TRADE;
        }
        if (reason == null) {
            reason = riskCheck(order.traderId, order.side, replace.priceTicks(), replace.priceTicks(),   // RK-010
                    replace.quantity(), order.remainingQuantity, true);
        }
        if (reason != null) {
            events.add(new ReplaceRejected(nextSequence++, replace.orderId(), reason));
            return;
        }

        boolean keepsPriority = replace.priceTicks() == order.priceTicks
                && replace.quantity() <= order.remainingQuantity;
        events.add(new OrderReplaced(nextSequence++, order.orderId, order.side,
                replace.priceTicks(), replace.quantity(), keepsPriority));
        if (keepsPriority) {
            book.reduce(order, replace.quantity());
            return;
        }
        book.remove(order.orderId);
        if (phase == TradingPhase.CALL) {                       // TP-006
            enterCall(new Order(order.orderId, order.side, replace.priceTicks(), replace.quantity(), order.postOnly,
                    order.displayQuantity, order.selfTrade, order.day, order.memberId, order.traderId, order.hidden),
                    events);
            return;
        }
        long remaining = match(order.orderId, order.memberId, order.traderId, order.side, replace.priceTicks(),
                replace.quantity(), order.selfTrade, events);
        if (selfTradeStopped) {
            cancelForSelfTrade(order.orderId, remaining, events);
        } else if (remaining > 0) {
            Order rested = new Order(order.orderId, order.side, replace.priceTicks(), remaining, order.postOnly,
                    order.displayQuantity, order.selfTrade, order.day, order.memberId, order.traderId, order.hidden);
            if (breached) {
                enterCall(rested, events);                                       // VI-003
            } else {
                rest(rested, events);
            }
        }
    }

    private void rest(Order order, List<Event> events) {
        book.rest(order);
        events.add(new OrderRested(nextSequence++, order.orderId, order.side, order.priceTicks,
                order.remainingQuantity, order.displayed));
    }

    private void onStop(StopOrder stop, List<Event> events) {
        long orderId = nextOrderId++;
        RejectReason reason = phase == TradingPhase.CLOSED ? RejectReason.NOT_ALLOWED_IN_PHASE
                : validateQuantity(stop.quantity());
        if (reason == null) {
            reason = validatePrice(stop.stopPriceTicks());
        }
        if (reason == null && stop.limitPriceTicks() != 0) {
            reason = validatePrice(stop.limitPriceTicks());
        }
        if (reason == null && stop.selfTrade().group() < 0) {
            reason = RejectReason.INVALID_SELF_TRADE_GROUP;
        }
        ParkedStop parked = new ParkedStop(
                orderId, stop.side(), stop.stopPriceTicks(), stop.limitPriceTicks(), stop.quantity(),
                stop.selfTrade(), currentMember, currentTrader);
        if (reason == null && lastTradePrice != 0 && parked.isTriggeredBy(lastTradePrice)) {
            reason = RejectReason.STOP_PRICE_ALREADY_REACHED;
        }
        if (reason == null) {
            boolean isLimit = stop.limitPriceTicks() != 0;
            reason = riskCheck(currentTrader, stop.side(), isLimit ? stop.limitPriceTicks() : stop.stopPriceTicks(),
                    isLimit ? stop.limitPriceTicks() : 0, stop.quantity(), 0, false);
        }
        if (reason != null) {
            events.add(new OrderRejected(nextSequence++, orderId, reason));
            return;
        }
        events.add(new OrderAccepted(nextSequence++, orderId));
        parkedStops.put(orderId, parked);
        park(parked);
        events.add(new OrderParked(nextSequence++, orderId, stop.side(), stop.stopPriceTicks(), stop.quantity()));
    }

    /**
     * An order entering a call phase: self-trade prevention against the orders it crosses (AU-004),
     * then it rests, shown in full, without matching (TP-005, TP-008); a hidden order stays hidden (PW-007).
     */
    private void enterCall(Order order, List<Event> events) {
        List<Order> conflicts = book.crossingGroup(order.side, order.priceTicks, order.selfTrade);
        if (!conflicts.isEmpty()) {
            if (order.selfTrade.mode() != SelfTradeMode.CANCEL_NEWEST) {
                for (Order resting : conflicts) {
                    book.remove(resting.orderId);
                    events.add(new OrderCancelled(nextSequence++, resting.orderId, resting.remainingQuantity,
                            CancelReason.SELF_TRADE_PREVENTION));
                }
            }
            if (order.selfTrade.mode() != SelfTradeMode.CANCEL_OLDEST) {
                cancelForSelfTrade(order.orderId, order.remainingQuantity, events);
                return;
            }
        }
        order.displayed = order.hidden ? 0 : order.remainingQuantity;
        rest(order, events);
    }

    private void onSetPhase(SetPhase setPhase, List<Event> events) {
        if (setPhase.phase() == phase) {
            events.add(new PhaseChangeRejected(nextSequence++, RejectReason.INVALID_PHASE_TRANSITION));
            return;
        }
        TradingPhase from = phase;
        if (from == TradingPhase.CALL) {
            uncross(events);
        }
        changePhase(setPhase.phase(), events);
    }

    /** The events that follow the end of an uncross, if any, up to the new phase's own (TP-003, DY-002). */
    private void changePhase(TradingPhase to, List<Event> events) {
        TradingPhase from = phase;
        phase = to;
        events.add(new PhaseChanged(nextSequence++, from, phase));
        if (phase == TradingPhase.CLOSED) {
            for (Order expired : book.dayOrders()) {                             // DY-002
                book.remove(expired.orderId);
                events.add(new OrderCancelled(
                        nextSequence++, expired.orderId, expired.remainingQuantity, CancelReason.DAY_EXPIRED));
            }
        }
        if (phase == TradingPhase.CALL || from == TradingPhase.CALL) {
            for (Order iceberg : book.icebergs()) {
                long shown = phase == TradingPhase.CALL ? iceberg.remainingQuantity
                        : iceberg.peak(iceberg.remainingQuantity);
                if (iceberg.displayed != shown) {
                    book.show(iceberg, shown);
                    events.add(new OrderReplenished(
                            nextSequence++, iceberg.orderId, iceberg.side, iceberg.priceTicks, shown));
                }
            }
        }
    }

    /** Determines the auction price and trades at it (AU-001 to AU-003, AU-005). */
    private void uncross(List<Event> events) {
        Optional<AuctionPricer.Result> result = AuctionPricer.determine(
                book.depth(Side.BUY), book.depth(Side.SELL), lastTradePrice);
        if (result.isEmpty()) {
            return;
        }
        long price = result.get().priceTicks();
        long left = result.get().volume();
        events.add(new AuctionPriceDetermined(nextSequence++, price, left));
        while (left > 0) {
            PriceLevel buyLevel = book.bestLevel(Side.BUY);
            PriceLevel sellLevel = book.bestLevel(Side.SELL);
            Order buy = buyLevel.first();
            Order sell = sellLevel.first();
            long fill = Math.min(left, Math.min(buy.remainingQuantity, sell.remainingQuantity));
            book.fillFirst(buyLevel, fill);
            book.fillFirst(sellLevel, fill);
            left -= fill;
            Order taker = buy.orderId > sell.orderId ? buy : sell;       // the later order, AU-002
            Order maker = taker == buy ? sell : buy;
            events.add(new TradeExecuted(nextSequence++, taker.orderId, maker.orderId, taker.side, price, fill,
                    taker.remainingQuantity, maker.remainingQuantity, taker.memberId, maker.memberId,
                    taker.traderId, maker.traderId));
            traded(taker.memberId, taker.traderId, taker.side, maker.memberId, maker.traderId, fill);
        }
        lastTradePrice = price;
        referencePrice = price;                                                  // VI-001
        commandLowTrade = Math.min(commandLowTrade, price);
        commandHighTrade = Math.max(commandHighTrade, price);
    }

    /**
     * Releases every stop the command's trades triggered, lowest order ID first, each processed in full
     * before the next; their own trades may trigger more (ST-005, ST-006).
     */
    private void releaseTriggeredStops(List<Event> events) {
        ParkedStop next;
        while (!interruptionPending && (next = nextTriggered()) != null) {
            removeParked(next.orderId());
            events.add(new StopTriggered(nextSequence++, next.orderId()));
            boolean isLimit = next.limitPriceTicks() != 0;
            long limit = isLimit ? next.limitPriceTicks() : marketLimit(next.side());
            long remaining = match(next.orderId(), next.memberId(), next.traderId(), next.side(), limit,
                    next.quantity(), next.selfTrade(), events);
            if (selfTradeStopped) {
                cancelForSelfTrade(next.orderId(), remaining, events);
            } else if (remaining > 0 && isLimit) {
                Order rested = new Order(next.orderId(), next.side(), limit, remaining, false, 0, next.selfTrade(),
                        false, next.memberId(), next.traderId());
                if (breached) {
                    enterCall(rested, events);                                   // VI-003
                } else {
                    rest(rested, events);
                }
            } else if (remaining > 0) {
                events.add(new OrderCancelled(nextSequence++, next.orderId(), remaining,
                        breached ? CancelReason.VOLATILITY_INTERRUPTION : CancelReason.UNFILLED_MARKET_REMAINDER));
            }
        }
    }

    private ParkedStop nextTriggered() {
        if (commandHighTrade == Long.MIN_VALUE) {
            return null;                                         // no trade in this command
        }
        for (ParkedStop stop : parkedStops.values()) {
            if (stop.isTriggeredBy(stop.side() == Side.BUY ? commandHighTrade : commandLowTrade)) {
                return stop;
            }
        }
        return null;
    }

    /** Each side's net position changes by the quantity (RK-003), and so does each trader's other than 0 (RK-011). */
    private void traded(long takerMember, long takerTrader, Side takerSide, long makerMember, long makerTrader,
            long quantity) {
        long signed = takerSide == Side.BUY ? quantity : -quantity;
        member(takerMember).netPosition += signed;
        member(makerMember).netPosition -= signed;
        if (takerTrader != 0) {
            trader(takerMember, takerTrader).netPosition += signed;
        }
        if (makerTrader != 0) {
            trader(makerMember, makerTrader).netPosition -= signed;
        }
    }

    private ParkedStop removeParked(long orderId) {
        ParkedStop stop = parkedStops.remove(orderId);
        if (stop != null) {
            parkedExposure(stop.memberId()).remove(stop.side(), stop.quantity(), stop.exposurePriceTicks());
            if (stop.traderId() != 0) {
                parkedTraderExposures.get(new TraderKey(stop.memberId(), stop.traderId()))
                        .remove(stop.side(), stop.quantity(), stop.exposurePriceTicks());
            }
        }
        return stop;
    }

    /**
     * The pre-trade checks of RK-002 for the member, then, for a trader other than 0, those of RK-010 for the
     * trader; {@code null} if the order passes. The trader is the one the order belongs to: the sender's for a new
     * order, the order's own for a replace, even one by trader 0 (RK-010).
     */
    private RejectReason riskCheck(long traderId, Side side, long notionalPrice, long collarPrice, long quantity,
            long replacedQuantity, boolean replacing) {
        if (currentMember == 0) {
            return null;
        }
        MemberRecord record = members.get(currentMember);
        if (record != null) {
            if (record.suspended) {
                return RejectReason.MEMBER_SUSPENDED;
            }
            RejectReason reason = checkLimits(record.limits, book.exposureOf(currentMember),
                    parkedExposures.get(currentMember), record.netPosition, side, notionalPrice, collarPrice, quantity,
                    replacedQuantity, replacing);
            if (reason != null) {
                return reason;
            }
        }
        TraderKey key = new TraderKey(currentMember, traderId);
        TraderRecord trader = traderId == 0 ? null : traders.get(key);
        if (trader == null) {
            return null;
        }
        if (trader.suspended) {
            return RejectReason.TRADER_SUSPENDED;                                  // RK-010, RK-012
        }
        return checkLimits(trader.limits, book.exposureOf(currentMember, traderId),
                parkedTraderExposures.get(key), trader.netPosition, side,
                notionalPrice, collarPrice, quantity, replacedQuantity, replacing);
    }

    /** The limit checks of RK-002, in its order, against one set of limits, open orders and position. */
    private RejectReason checkLimits(MemberLimits limits, Exposure resting, Exposure parked, long netPosition,
            Side side, long notionalPrice, long collarPrice, long quantity, long replacedQuantity, boolean replacing) {
        if (limits.maxOrderQuantity() > 0 && quantity > limits.maxOrderQuantity()) {
            return RejectReason.RISK_ORDER_QUANTITY;
        }
        long price = notionalPrice != 0 ? notionalPrice : lastTradePrice;
        if (limits.maxOrderNotional() > 0 && price != 0 && price * quantity > limits.maxOrderNotional()) {
            return RejectReason.RISK_ORDER_NOTIONAL;
        }
        if (limits.priceCollarBps() > 0 && collarPrice != 0 && lastTradePrice != 0
                && exceedsBps(Math.abs(collarPrice - lastTradePrice), lastTradePrice, limits.priceCollarBps())) {
            return RejectReason.RISK_PRICE_COLLAR;
        }
        long openOrders = (resting == null ? 0 : resting.orders) + (parked == null ? 0 : parked.orders);
        if (!replacing && limits.maxOpenOrders() > 0 && openOrders >= limits.maxOpenOrders()) {
            return RejectReason.RISK_OPEN_ORDERS;
        }
        if (limits.maxNetPosition() > 0) {
            boolean buy = side == Side.BUY;
            long open = (resting == null ? 0 : buy ? resting.buyQuantity : resting.sellQuantity)
                    + (parked == null ? 0 : buy ? parked.buyQuantity : parked.sellQuantity) - replacedQuantity;
            long worst = (buy ? netPosition : -netPosition) + open + quantity;
            if (worst > limits.maxNetPosition()) {
                return RejectReason.RISK_POSITION;
            }
        }
        return null;
    }

    /** Whether {@code distance} is more than {@code bps} basis points of {@code base}, without overflow. */
    private static boolean exceedsBps(long distance, long base, long bps) {
        return java.math.BigInteger.valueOf(distance).multiply(java.math.BigInteger.valueOf(10_000))
                .compareTo(java.math.BigInteger.valueOf(base).multiply(java.math.BigInteger.valueOf(bps))) > 0;
    }

    private void onSetMemberLimits(SetMemberLimits set, List<Event> events) {
        if (set.memberId() <= 0 || !set.limits().isValid()) {
            events.add(new MemberCommandRejected(nextSequence++, set.memberId(), RejectReason.INVALID_MEMBER_LIMITS));
            return;
        }
        member(set.memberId()).limits = set.limits();
        events.add(new MemberLimitsChanged(nextSequence++, set.memberId(), set.limits()));
    }

    private void onSuspend(SuspendMember suspend, List<Event> events) {
        MemberRecord record = members.get(suspend.memberId());
        if (suspend.memberId() <= 0 || (record != null && record.suspended)) {
            events.add(new MemberCommandRejected(nextSequence++, suspend.memberId(), RejectReason.INVALID_MEMBER));
            return;
        }
        member(suspend.memberId()).suspended = true;
        List<Order> resting = book.ordersOf(suspend.memberId());
        List<ParkedStop> stops = parkedStops.values().stream().filter(s -> s.memberId() == suspend.memberId()).toList();
        events.add(new MemberSuspended(nextSequence++, suspend.memberId(), resting.size() + stops.size()));
        cancelAll(resting, stops, CancelReason.KILL_SWITCH, events);
    }

    private void onSetTraderLimits(SetTraderLimits set, List<Event> events) {
        if (set.memberId() <= 0 || set.traderId() <= 0 || !set.limits().isValid()) {
            events.add(new TraderCommandRejected(nextSequence++, set.memberId(), set.traderId(),
                    RejectReason.INVALID_TRADER_LIMITS));
            return;
        }
        trader(set.memberId(), set.traderId()).limits = set.limits();
        events.add(new TraderLimitsChanged(nextSequence++, set.memberId(), set.traderId(), set.limits()));
    }

    private void onSuspendTrader(SuspendTrader suspend, List<Event> events) {
        long member = suspend.memberId();
        long trader = suspend.traderId();
        TraderRecord record = traders.get(new TraderKey(member, trader));
        if (member <= 0 || trader <= 0 || (record != null && record.suspended)) {
            events.add(new TraderCommandRejected(nextSequence++, member, trader, RejectReason.INVALID_TRADER));
            return;
        }
        trader(member, trader).suspended = true;
        List<Order> resting = book.ordersOf(member, trader);
        List<ParkedStop> stops = parkedStops.values().stream()
                .filter(s -> s.memberId() == member && s.traderId() == trader).toList();
        events.add(new TraderSuspended(nextSequence++, member, trader, resting.size() + stops.size()));
        cancelAll(resting, stops, CancelReason.KILL_SWITCH, events);
    }

    private void onResumeTrader(ResumeTrader resume, List<Event> events) {
        TraderRecord record = traders.get(new TraderKey(resume.memberId(), resume.traderId()));
        if (record == null || !record.suspended) {
            events.add(new TraderCommandRejected(nextSequence++, resume.memberId(), resume.traderId(),
                    RejectReason.INVALID_TRADER));
            return;
        }
        record.suspended = false;
        events.add(new TraderResumed(nextSequence++, resume.memberId(), resume.traderId()));
    }

    private void onMassCancel(MassCancel massCancel, List<Event> events) {
        long member = currentMember;
        long trader = currentTrader;
        Side side = massCancel.side();
        List<Order> resting = (member == 0 ? book.allOrders() : book.ordersOf(member)).stream()
                .filter(o -> (side == null || o.side == side) && (trader == 0 || o.traderId == trader)).toList();
        List<ParkedStop> stops = parkedStops.values().stream()
                .filter(s -> (member == 0 || s.memberId() == member) && (side == null || s.side() == side)
                        && (trader == 0 || s.traderId() == trader))   // RK-013
                .toList();                                         // by order ID: the map's order
        events.add(new MassCancelled(nextSequence++, member, side, resting.size() + stops.size(), trader));
        cancelAll(resting, stops, CancelReason.MASS_CANCEL, events);
    }

    /** Cancels resting orders and parked stops, both in order of order ID, merged in order of order ID. */
    private void cancelAll(List<Order> resting, List<ParkedStop> stops, CancelReason reason, List<Event> events) {
        int r = 0;
        int s = 0;
        while (r < resting.size() || s < stops.size()) {                           // in order of order ID
            boolean takeResting = s >= stops.size()
                    || (r < resting.size() && resting.get(r).orderId < stops.get(s).orderId());
            if (takeResting) {
                Order order = resting.get(r++);
                book.remove(order.orderId);
                events.add(new OrderCancelled(nextSequence++, order.orderId, order.remainingQuantity, reason));
            } else {
                ParkedStop stop = removeParked(stops.get(s++).orderId());
                events.add(new OrderCancelled(nextSequence++, stop.orderId(), stop.quantity(), reason));
            }
        }
    }

    private void onResume(ResumeMember resume, List<Event> events) {
        MemberRecord record = members.get(resume.memberId());
        if (record == null || !record.suspended) {
            events.add(new MemberCommandRejected(nextSequence++, resume.memberId(), RejectReason.INVALID_MEMBER));
            return;
        }
        record.suspended = false;
        events.add(new MemberResumed(nextSequence++, resume.memberId()));
    }

    /** Whether the volatility band applies right now (VI-002). */
    private boolean bandActive() {
        return phase == TradingPhase.CONTINUOUS && instrument.volatilityBandBps() > 0 && referencePrice != 0;
    }

    /** The widest distance from the reference price still inside the band, in ticks. */
    private long bandOffset() {
        return referencePrice * instrument.volatilityBandBps() / 10_000;
    }

    private boolean outsideBand(long priceTicks) {
        return bandActive() && Math.abs(priceTicks - referencePrice) > bandOffset();
    }

    /** A taker's limit, narrowed to the band: what a fill or kill order may count on (VI-004). */
    private long withinBand(Side takerSide, long limitPriceTicks) {
        if (!bandActive()) {
            return limitPriceTicks;
        }
        return takerSide == Side.BUY
                ? Math.min(limitPriceTicks, referencePrice + bandOffset())
                : Math.max(limitPriceTicks, referencePrice - bandOffset());
    }

    /** Whether an order at this price would trade with the opposite side right now (OT-004). */
    private boolean wouldTrade(Side side, long priceTicks) {
        PriceLevel best = book.bestLevel(side.opposite());
        return best != null && isWithinLimit(side, priceTicks, best.priceTicks());
    }

    /**
     * Matches a taker against the opposite side, best price then oldest order first (CT-001, CT-002),
     * at the makers' prices (CT-003), while prices satisfy the limit (CT-004). A resting order of the
     * taker's own self-trade group is never traded with (SP-001): it is cancelled, or matching stops,
     * according to the mode, and {@link #selfTradeStopped} tells which.
     *
     * @return the taker's unfilled quantity
     */
    private long match(long takerOrderId, long takerMember, long takerTrader, Side takerSide, long limitPriceTicks,
            long quantity, SelfTradeInstruction selfTrade, List<Event> events) {
        Side makerSide = takerSide.opposite();
        long remaining = quantity;
        selfTradeStopped = false;
        breached = false;
        while (remaining > 0) {
            PriceLevel level = book.bestLevel(makerSide);
            if (level == null || !isWithinLimit(takerSide, limitPriceTicks, level.priceTicks())) {
                break;
            }
            Order maker = level.first();
            if (selfTrade.conflictsWith(maker.selfTrade)) {
                if (selfTrade.mode() != SelfTradeMode.CANCEL_NEWEST) {                // SP-003, SP-004
                    book.remove(maker.orderId);
                    events.add(new OrderCancelled(nextSequence++, maker.orderId, maker.remainingQuantity,
                            CancelReason.SELF_TRADE_PREVENTION));
                }
                if (selfTrade.mode() != SelfTradeMode.CANCEL_OLDEST) {                // SP-002, SP-004
                    selfTradeStopped = true;
                    break;
                }
                continue;
            }
            if (outsideBand(level.priceTicks())) {                           // VI-002
                breached = true;
                breachPrice = level.priceTicks();
                interruptionPending = true;
                break;
            }
            // never into an iceberg's hidden quantity (IC-003); a hidden order trades whole (PW-005)
            long fill = Math.min(remaining, maker.executable());
            remaining -= fill;
            boolean replenished = book.fillFirst(level, fill);
            lastTradePrice = level.priceTicks();
            if (referencePrice == 0) {
                referencePrice = lastTradePrice;                              // VI-001
            }
            commandLowTrade = Math.min(commandLowTrade, lastTradePrice);
            commandHighTrade = Math.max(commandHighTrade, lastTradePrice);
            events.add(new TradeExecuted(
                    nextSequence++, takerOrderId, maker.orderId, takerSide,
                    level.priceTicks(), fill, remaining, maker.remainingQuantity, takerMember, maker.memberId,
                    takerTrader, maker.traderId));
            traded(takerMember, takerTrader, takerSide, maker.memberId, maker.traderId, fill);
            if (replenished) {
                events.add(new OrderReplenished(
                        nextSequence++, maker.orderId, maker.side, maker.priceTicks, maker.displayed));
            }
        }
        return remaining;
    }

    /** Cancels an incoming order's remainder because it met an order of its own group (SP-002). */
    private void cancelForSelfTrade(long orderId, long remaining, List<Event> events) {
        events.add(new OrderCancelled(nextSequence++, orderId, remaining, CancelReason.SELF_TRADE_PREVENTION));
    }

    private static boolean isWithinLimit(Side takerSide, long limitPriceTicks, long makerPriceTicks) {
        return takerSide == Side.BUY ? makerPriceTicks <= limitPriceTicks : makerPriceTicks >= limitPriceTicks;
    }

    /** A limit that every resting price satisfies, so a market order is bounded by liquidity only. */
    private static long marketLimit(Side takerSide) {
        return takerSide == Side.BUY ? Long.MAX_VALUE : Long.MIN_VALUE;
    }

    private RejectReason validateQuantity(long quantity) {
        if (quantity <= 0) {
            return RejectReason.INVALID_QUANTITY;
        }
        if (quantity > instrument.maxOrderQuantity()) {
            return RejectReason.QUANTITY_ABOVE_MAXIMUM;
        }
        return null;
    }

    private RejectReason validatePrice(long priceTicks) {
        if (priceTicks <= 0) {
            return RejectReason.INVALID_PRICE;
        }
        if (priceTicks > instrument.maxPriceTicks()) {
            return RejectReason.PRICE_ABOVE_MAXIMUM;
        }
        if (priceTicks % instrument.stepAt(priceTicks) != 0) {
            return RejectReason.INVALID_TICK_SIZE;                               // TK-002
        }
        return null;
    }
}
