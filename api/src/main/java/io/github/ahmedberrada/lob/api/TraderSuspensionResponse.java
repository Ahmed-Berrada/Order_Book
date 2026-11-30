package io.github.ahmedberrada.lob.api;

/** Outcome of a trader's kill switch: how many of its open orders were cancelled across all instruments (RK-012). */
public record TraderSuspensionResponse(long memberId, long traderId, boolean suspended, long cancelledOrders) {
}
