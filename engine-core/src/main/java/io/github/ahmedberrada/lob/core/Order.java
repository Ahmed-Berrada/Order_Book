package io.github.ahmedberrada.lob.core;

/**
 * A resting order. Mutable and internal to the core: only its quantities change, and only through
 * {@link OrderBook}. A replace that changes the price creates a new instance.
 *
 * <p>A fully visible order has {@code displayQuantity == 0} and {@code displayed == remainingQuantity}.
 * An iceberg shows {@code displayed <= displayQuantity} and hides the rest (IC-002). A hidden order, under the
 * large-in-scale waiver, shows nothing: {@code displayed == 0} always (PW-001, PW-006).
 *
 * <p>Equality is identity on purpose, so that removing an order from a queue removes that exact
 * order.
 */
final class Order {

    final long orderId;
    final Side side;
    final long priceTicks;
    final boolean postOnly;
    final long displayQuantity;
    final SelfTradeInstruction selfTrade;
    final boolean day;
    final long memberId;
    /** The trader of the member that entered it; 0 for the member itself (MB-005). */
    final long traderId;
    /** Whether it rests hidden under the large-in-scale waiver (PW-001): never shown, behind what is shown (PW-005). */
    final boolean hidden;
    long remainingQuantity;
    long displayed;
    /** Neighbours in the price level's queue, oldest first; {@code null} at the ends (O(1) removal). */
    Order previous;
    Order next;

    Order(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly, long displayQuantity,
            SelfTradeInstruction selfTrade, boolean day, long memberId, long traderId) {
        this(orderId, side, priceTicks, remainingQuantity, postOnly, displayQuantity, selfTrade, day, memberId,
                traderId, false);
    }

    Order(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly, long displayQuantity,
            SelfTradeInstruction selfTrade, boolean day, long memberId, long traderId, boolean hidden) {
        this.hidden = hidden;
        this.day = day;
        this.memberId = memberId;
        this.traderId = traderId;
        this.orderId = orderId;
        this.side = side;
        this.priceTicks = priceTicks;
        this.remainingQuantity = remainingQuantity;
        this.postOnly = postOnly;
        this.displayQuantity = displayQuantity;
        this.selfTrade = selfTrade;
        this.displayed = peak(remainingQuantity);
    }

    /** What this order shows when it holds {@code quantity}: all of it, a full peak, or nothing if hidden. */
    long peak(long quantity) {
        return hidden ? 0 : displayQuantity == 0 ? quantity : Math.min(displayQuantity, quantity);
    }

    /** What an aggressor can trade with now: the peak, or a hidden order's whole remainder (IC-003, PW-005). */
    long executable() {
        return hidden ? remainingQuantity : displayed;
    }
}
