package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.core.RejectReason;

/** The engine refused a trader limits, suspend or resume command (RK-009, RK-012). */
final class TraderCommandRejectedException extends RuntimeException {

    private final RejectReason reason;

    TraderCommandRejectedException(long memberId, long traderId, RejectReason reason) {
        super("trader " + traderId + " of member " + memberId + ": " + reason);
        this.reason = reason;
    }

    RejectReason reason() {
        return reason;
    }
}
