package io.github.ahmedberrada.lob.core;

/** A trader's limits were set (RK-009). */
public record TraderLimitsChanged(long sequence, long memberId, long traderId, MemberLimits limits) implements Event {
}
