package io.github.ahmedberrada.lob.core;

import java.util.Objects;

/**
 * A stop order waiting for its trigger, as captured in an {@link EngineSnapshot} (ST-008).
 *
 * @param memberId the member that entered it (MB-002)
 * @param traderId the trader of that member that entered it, 0 for the member itself (MB-006)
 */
public record ParkedStop(
        long orderId, Side side, long stopPriceTicks, long limitPriceTicks, long quantity, SelfTradeInstruction selfTrade,
        long memberId, long traderId) {

    public ParkedStop {
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(selfTrade, "selfTrade");
    }

    /** A stop of a member itself, trader 0. */
    public ParkedStop(long orderId, Side side, long stopPriceTicks, long limitPriceTicks, long quantity,
            SelfTradeInstruction selfTrade, long memberId) {
        this(orderId, side, stopPriceTicks, limitPriceTicks, quantity, selfTrade, memberId, 0);
    }

    /** A stop of member 0. */
    public ParkedStop(long orderId, Side side, long stopPriceTicks, long limitPriceTicks, long quantity,
            SelfTradeInstruction selfTrade) {
        this(orderId, side, stopPriceTicks, limitPriceTicks, quantity, selfTrade, 0);
    }

    /** A stop with no self-trade prevention. */
    public ParkedStop(long orderId, Side side, long stopPriceTicks, long limitPriceTicks, long quantity) {
        this(orderId, side, stopPriceTicks, limitPriceTicks, quantity, SelfTradeInstruction.NONE);
    }

    /** Whether a trade at this price triggers the stop (ST-004). */
    boolean isTriggeredBy(long tradePriceTicks) {
        return side == Side.BUY ? tradePriceTicks >= stopPriceTicks : tradePriceTicks <= stopPriceTicks;
    }

    /** The price a parked stop is reckoned at for a member's exposure: its limit or its stop, whichever is higher. */
    long exposurePriceTicks() {
        return Math.max(limitPriceTicks, stopPriceTicks);
    }
}
