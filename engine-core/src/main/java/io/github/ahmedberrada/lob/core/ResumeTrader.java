package io.github.ahmedberrada.lob.core;

/** Ends a trader's suspension (RK-012). */
public record ResumeTrader(long memberId, long traderId) implements Command {
}
