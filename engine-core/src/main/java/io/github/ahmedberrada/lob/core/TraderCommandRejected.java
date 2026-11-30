package io.github.ahmedberrada.lob.core;

/** A trader limits, suspend or resume command was refused and changed nothing (RK-009, RK-012). */
public record TraderCommandRejected(long sequence, long memberId, long traderId, RejectReason reason)
        implements Event {
}
