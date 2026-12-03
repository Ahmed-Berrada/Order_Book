package io.github.ahmedberrada.lob.api;

/**
 * Outcome of a FIX session's kill switch (RK-015): the session, who it acts for, and how many open orders the trader's
 * kill switch cancelled across all instruments; always 0 for the member's own session, which cancels none.
 */
public record FixSessionSuspensionResponse(String compId, long memberId, long traderId, boolean suspended,
        long cancelledOrders) {
}
