package io.github.ahmedberrada.lob.core;

/** A trader's kill switch: suspends the trader and cancels all its open orders (RK-012). */
public record SuspendTrader(long memberId, long traderId) implements Command {
}
