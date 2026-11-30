package io.github.ahmedberrada.lob.core;

/** A trader was suspended; {@code cancelledOrders} cancels with reason KILL_SWITCH follow (RK-012). */
public record TraderSuspended(long sequence, long memberId, long traderId, long cancelledOrders) implements Event {
}
