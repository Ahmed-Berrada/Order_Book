package io.github.ahmedberrada.lob.core;

/**
 * A member's mass cancel; {@code cancelledOrders} cancels with reason MASS_CANCEL follow (RK-006).
 *
 * @param side     the side cancelled, or {@code null} for both
 * @param traderId the trader whose orders were cancelled, or 0 for all the member's (RK-013)
 */
public record MassCancelled(long sequence, long memberId, Side side, long cancelledOrders, long traderId)
        implements Event {

    /** A mass cancel of a member itself, trader 0. */
    public MassCancelled(long sequence, long memberId, Side side, long cancelledOrders) {
        this(sequence, memberId, side, cancelledOrders, 0);
    }
}
