package io.github.ahmedberrada.lob.core;

import java.util.Objects;

/**
 * A resting order as captured in an {@link EngineSnapshot}.
 *
 * @param displayQuantity   an iceberg's peak size, or 0 for a fully visible order
 * @param displayedQuantity the quantity currently visible: the remainder, or the current peak; 0 for an order hidden
 *                          under the large-in-scale waiver (PW-001), and for no other
 * @param selfTrade         the instruction the order came with, applied if it becomes incoming again (SP-008)
 * @param day               whether it expires when the instrument closes (DY-002, DY-003)
 * @param memberId          the member that entered it (MB-002)
 * @param traderId          the trader of that member that entered it, 0 for the member itself (MB-006)
 */
public record RestingOrder(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly,
        long displayQuantity, long displayedQuantity, SelfTradeInstruction selfTrade, boolean day, long memberId,
        long traderId) {

    public RestingOrder {
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(selfTrade, "selfTrade");
    }

    /** Whether it rests hidden under the large-in-scale waiver (PW-001): it shows nothing. */
    public boolean hidden() {
        return displayedQuantity == 0;
    }

    /** An order of a member itself, trader 0. */
    public RestingOrder(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly,
            long displayQuantity, long displayedQuantity, SelfTradeInstruction selfTrade, boolean day, long memberId) {
        this(orderId, side, priceTicks, remainingQuantity, postOnly, displayQuantity, displayedQuantity, selfTrade,
                day, memberId, 0);
    }

    /** An order of member 0. */
    public RestingOrder(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly,
            long displayQuantity, long displayedQuantity, SelfTradeInstruction selfTrade, boolean day) {
        this(orderId, side, priceTicks, remainingQuantity, postOnly, displayQuantity, displayedQuantity, selfTrade,
                day, 0);
    }

    /** A good-till-cancelled order. */
    public RestingOrder(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly,
            long displayQuantity, long displayedQuantity, SelfTradeInstruction selfTrade) {
        this(orderId, side, priceTicks, remainingQuantity, postOnly, displayQuantity, displayedQuantity, selfTrade,
                false);
    }

    /** A resting order with no self-trade prevention. */
    public RestingOrder(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly,
            long displayQuantity, long displayedQuantity) {
        this(orderId, side, priceTicks, remainingQuantity, postOnly, displayQuantity, displayedQuantity,
                SelfTradeInstruction.NONE);
    }

    /** A fully visible resting order. */
    public RestingOrder(long orderId, Side side, long priceTicks, long remainingQuantity, boolean postOnly) {
        this(orderId, side, priceTicks, remainingQuantity, postOnly, 0, remainingQuantity);
    }

    /** A fully visible resting order without the post-only attribute. */
    public RestingOrder(long orderId, Side side, long priceTicks, long remainingQuantity) {
        this(orderId, side, priceTicks, remainingQuantity, false);
    }
}
