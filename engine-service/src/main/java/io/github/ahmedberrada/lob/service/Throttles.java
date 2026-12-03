package io.github.ahmedberrada.lob.service;

import io.github.ahmedberrada.lob.core.CancelOrder;
import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.Event;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MarketOrder;
import io.github.ahmedberrada.lob.core.MassCancel;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.StopOrder;
import io.github.ahmedberrada.lob.core.TradeExecuted;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The message-rate and order-to-trade throttles (OE-008, OE-009, ADR-0021): a member's, the venue's or its own
 * (OE-010), and those of a trader with throttles of its own, in addition to its member's (OE-011). Thread-safe:
 * {@link #check} runs on the submitting threads, {@link #onEvents} on the instruments' publisher threads (ADR-0026).
 */
final class Throttles implements EventListener {

    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long MICROS_PER_DAY = 86_400L * MICROS_PER_SECOND;

    private final IngressLimits venue;
    private final Map<Long, IngressLimits> members;
    /** The limits of traders with throttles of their own (OE-011), by member and trader. */
    private final Map<Trader, IngressLimits> traders;
    private final boolean anyRatio;
    private final boolean anyTraderRatio;
    private final TimeSource clock;
    private final Map<Long, Bucket> buckets = new ConcurrentHashMap<>();
    private final Map<Trader, Bucket> traderBuckets = new ConcurrentHashMap<>();
    private final Map<Key, Ratio> ratios = new ConcurrentHashMap<>();

    Throttles(IngressLimits limits, TimeSource clock) {
        this(limits, Map.of(), clock);
    }

    /** @param members the limits of members that do not take the venue's (OE-010) */
    Throttles(IngressLimits venue, Map<Long, IngressLimits> members, TimeSource clock) {
        this(venue, members, Map.of(), clock);
    }

    /**
     * @param members the limits of members that do not take the venue's (OE-010)
     * @param traders for each member, the limits of its traders that have throttles of their own (OE-011), each a
     *                trader other than 0
     */
    Throttles(IngressLimits venue, Map<Long, IngressLimits> members, Map<Long, Map<Long, IngressLimits>> traders,
            TimeSource clock) {
        this.venue = venue;
        this.members = Map.copyOf(members);
        Map<Trader, IngressLimits> own = new java.util.HashMap<>();
        traders.forEach((member, limits) -> limits.forEach((trader, limit) -> {
            if (member <= 0 || trader <= 0) {
                throw new IllegalArgumentException("throttles of their own are for a trader other than 0 of a member "
                        + "other than 0, not trader " + trader + " of member " + member + " (OE-011)");
            }
            own.put(new Trader(member, trader), java.util.Objects.requireNonNull(limit, "limits"));
        }));
        this.traders = Map.copyOf(own);
        this.anyTraderRatio = this.traders.values().stream().anyMatch(l -> l.maxOrderToTradeRatio() > 0);
        this.anyRatio = anyTraderRatio || venue.maxOrderToTradeRatio() > 0
                || this.members.values().stream().anyMatch(l -> l.maxOrderToTradeRatio() > 0);
        this.clock = clock;
    }

    /** Like {@link #check(String, Command, long, long)} for the member itself, trader 0. */
    RequestRefusedException check(String symbol, Command command, long memberId) {
        return check(symbol, command, memberId, 0);
    }

    /**
     * Refuses a command over its member's limits, then over its trader's own (OE-011), or counts it for both.
     *
     * @return the refusal, or {@code null} if the command may be queued
     */
    RequestRefusedException check(String symbol, Command command, long memberId, long traderId) {
        if (memberId == 0) {
            return null;
        }
        boolean entersOrder = entersOrder(command);
        if (!entersOrder && !(isCancel(command))) {
            return null;
        }
        long now = clock.nowMicros();
        IngressLimits limits = limitsOf(memberId);
        Ratio ratio = limits.maxOrderToTradeRatio() == 0 ? null
                : ratios.computeIfAbsent(new Key(symbol, memberId, 0), k -> new Ratio());
        Trader trader = traderId == 0 || traders.isEmpty() ? null : new Trader(memberId, traderId);
        IngressLimits own = trader == null ? null : traders.get(trader);
        Ratio traderRatio = own == null || own.maxOrderToTradeRatio() == 0 ? null
                : ratios.computeIfAbsent(new Key(symbol, memberId, traderId), k -> new Ratio());
        if (entersOrder) {
            RequestRefusedException refusal = admit(symbol, now, limits, ratio, buckets, memberId);
            if (refusal != null) {
                return refusal;
            }
            if (own != null) {
                refusal = admit(symbol, now, own, traderRatio, traderBuckets, trader);
                if (refusal != null) {
                    if (limits.messagesPerSecond() > 0) {
                        buckets.get(memberId).refund();         // both or neither: the member's message is not sent
                    }
                    return refusal;
                }
            }
        }
        if (ratio != null) {
            ratio.message(now);
        }
        if (traderRatio != null) {
            traderRatio.message(now);
        }
        return null;
    }

    /** One set of limits: the order-to-trade ratio, then a message from the bucket; the refusal, or null. */
    private static <K> RequestRefusedException admit(String symbol, long now, IngressLimits limits, Ratio ratio,
            Map<K, Bucket> buckets, K who) {
        if (ratio != null && ratio.over(now, limits)) {
            return new RequestRefusedException(Reason.ORDER_TO_TRADE_LIMIT, symbol,
                    Duration.ofNanos((MICROS_PER_DAY - Math.floorMod(now, MICROS_PER_DAY)) * 1_000));
        }
        if (limits.messagesPerSecond() > 0) {
            long waitMicros = buckets.computeIfAbsent(who, m -> new Bucket(limits.messagesPerSecond(), now)).take(now);
            if (waitMicros > 0) {
                return new RequestRefusedException(Reason.THROTTLED, symbol, Duration.ofNanos(waitMicros * 1_000));
            }
        }
        return null;
    }

    /** Like {@link #release(String, Command, long, long)} for the member itself, trader 0. */
    void release(String symbol, Command command, long memberId) {
        release(symbol, command, memberId, 0);
    }

    /**
     * Gives back what {@link #check} counted for a command that the instrument then refused before queueing it
     * ({@code OVERLOADED}, {@code HALTED}, {@code STOPPED}): it never reached the journal, so it is not a message, for
     * its member or its trader.
     */
    void release(String symbol, Command command, long memberId, long traderId) {
        if (memberId == 0 || !(entersOrder(command) || isCancel(command))) {
            return;
        }
        if (entersOrder(command) && limitsOf(memberId).messagesPerSecond() > 0) {
            Bucket bucket = buckets.get(memberId);
            if (bucket != null) {
                bucket.refund();
            }
        }
        unmessage(new Key(symbol, memberId, 0));
        if (traderId != 0 && !traders.isEmpty()) {
            Trader trader = new Trader(memberId, traderId);
            IngressLimits own = traders.get(trader);
            if (own != null && entersOrder(command) && own.messagesPerSecond() > 0) {
                Bucket bucket = traderBuckets.get(trader);
                if (bucket != null) {
                    bucket.refund();
                }
            }
            unmessage(new Key(symbol, memberId, traderId));
        }
    }

    private void unmessage(Key key) {
        Ratio ratio = ratios.get(key);
        if (ratio != null) {
            ratio.unmessage();
        }
    }

    /** A member's own limits, or the venue's (OE-010). */
    IngressLimits limitsOf(long memberId) {
        return members.getOrDefault(memberId, venue);
    }

    /** A trader's own limits (OE-011), or null if it has none and runs under its member's only. */
    IngressLimits limitsOf(long memberId, long traderId) {
        return traders.get(new Trader(memberId, traderId));
    }

    /** A cancel, of one order or all (RK-006): counted as a message, never refused. */
    private static boolean isCancel(Command command) {
        return command instanceof CancelOrder || command instanceof MassCancel;
    }

    private static boolean entersOrder(Command command) {
        return command instanceof LimitOrder || command instanceof MarketOrder || command instanceof StopOrder
                || command instanceof ReplaceOrder;
    }

    @Override
    public void onEvents(String symbol, EventBatch batch, Object context) {
        if (!anyRatio) {
            return;                                  // no member has an order-to-trade limit: nothing to count
        }
        for (Event event : batch.events()) {
            if (event instanceof TradeExecuted trade) {
                trade(symbol, trade.takerMemberId(), batch.timestampMicros());
                if (trade.makerMemberId() != trade.takerMemberId()) {
                    trade(symbol, trade.makerMemberId(), batch.timestampMicros());
                }
                if (anyTraderRatio) {
                    traderTrade(symbol, trade.takerMemberId(), trade.takerTraderId(), batch.timestampMicros());
                    if (trade.makerMemberId() != trade.takerMemberId()
                            || trade.makerTraderId() != trade.takerTraderId()) {
                        traderTrade(symbol, trade.makerMemberId(), trade.makerTraderId(), batch.timestampMicros());
                    }
                }
            }
        }
    }

    private void trade(String symbol, long memberId, long micros) {
        if (memberId != 0) {
            ratios.computeIfAbsent(new Key(symbol, memberId, 0), k -> new Ratio()).trade(micros);
        }
    }

    /** A trade of a trader whose own limits have an order-to-trade ratio (OE-011); others are not counted. */
    private void traderTrade(String symbol, long memberId, long traderId, long micros) {
        IngressLimits own = traderId == 0 ? null : traders.get(new Trader(memberId, traderId));
        if (own != null && own.maxOrderToTradeRatio() > 0) {
            ratios.computeIfAbsent(new Key(symbol, memberId, traderId), k -> new Ratio()).trade(micros);
        }
    }

    /** One instrument's counts for a member, trader 0, or for a trader of it. */
    private record Key(String symbol, long memberId, long traderId) {
    }

    private record Trader(long memberId, long traderId) {
    }

    /** One member's or trader's token bucket, in millionths of a message so that it refills without rounding. */
    private static final class Bucket {

        private final long capacity;
        private final long perSecond;
        private long tokens;
        private long lastMicros;

        Bucket(int perSecond, long now) {
            this.perSecond = perSecond;
            this.capacity = perSecond * MICROS_PER_SECOND;
            this.tokens = capacity;
            this.lastMicros = now;
        }

        /** Takes one message, or returns how many microseconds until one is available. */
        synchronized long take(long now) {
            // A clock that steps back refills nothing, and the bucket refills from the new time on: keeping the
            // later time would stop refilling until the clock caught up.
            long elapsed = Math.max(0, now - lastMicros);
            lastMicros = now;
            tokens = elapsed >= MICROS_PER_SECOND ? capacity : Math.min(capacity, tokens + elapsed * perSecond);
            if (tokens >= MICROS_PER_SECOND) {
                tokens -= MICROS_PER_SECOND;
                return 0;
            }
            return Math.ceilDiv(MICROS_PER_SECOND - tokens, perSecond);
        }

        synchronized void refund() {
            tokens = Math.min(capacity, tokens + MICROS_PER_SECOND);
        }
    }

    /** One member's or trader's messages and trades in one instrument, for the current UTC day. */
    private static final class Ratio {

        private long day = Long.MIN_VALUE;
        private long messages;
        private long trades;

        synchronized boolean over(long now, IngressLimits limits) {
            roll(now);
            return messages >= limits.orderToTradeMinimum()
                    && messages + 1 > (long) limits.maxOrderToTradeRatio() * Math.max(1, trades);
        }

        synchronized void message(long now) {
            roll(now);
            messages++;
        }

        synchronized void unmessage() {
            if (messages > 0) {
                messages--;
            }
        }

        synchronized void trade(long now) {
            roll(now);
            if (Math.floorDiv(now, MICROS_PER_DAY) == day) {        // not a trade of a day already over
                trades++;
            }
        }

        private void roll(long now) {
            long today = Math.floorDiv(now, MICROS_PER_DAY);
            if (today > day) {
                day = today;
                messages = 0;
                trades = 0;
            }
        }
    }
}
