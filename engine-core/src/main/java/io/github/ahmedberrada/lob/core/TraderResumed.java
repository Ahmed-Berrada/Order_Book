package io.github.ahmedberrada.lob.core;

/** A trader's suspension ended (RK-012). */
public record TraderResumed(long sequence, long memberId, long traderId) implements Event {
}
