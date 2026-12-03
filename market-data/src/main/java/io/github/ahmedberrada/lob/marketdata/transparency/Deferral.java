package io.github.ahmedberrada.lob.marketdata.transparency;

/**
 * How long a large-in-scale trade's publication may be deferred: the three timings of RTS 1 Annex II Table 4
 * (TT-004, TT-005). Ordered from the shortest to the longest.
 */
public enum Deferral {

    /** Published 60 minutes after the trade. */
    MINUTES_60(60),

    /** Published 120 minutes after the trade. */
    MINUTES_120(120),

    /** Published at the end of the trading day, or at noon of the next one for a late trade (TT-005). */
    END_OF_DAY(0);

    private final long minutes;

    Deferral(long minutes) {
        this.minutes = minutes;
    }

    /** The delay after the trade, in microseconds; 0 for {@link #END_OF_DAY}, which a calendar resolves. */
    long delayMicros() {
        return minutes * 60_000_000L;
    }
}
