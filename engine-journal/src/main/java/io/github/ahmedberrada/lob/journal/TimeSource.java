package io.github.ahmedberrada.lob.journal;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Source of ingress timestamps, in microseconds since the Unix epoch (UTC). Injected so that tests
 * control time; the engine itself never reads a clock (rulebook RS-006).
 */
@FunctionalInterface
public interface TimeSource {

    long nowMicros();

    /** The operating system's UTC clock, at microsecond granularity. */
    static TimeSource system() {
        return () -> {
            Instant now = Instant.now();
            return Math.addExact(Math.multiplyExact(now.getEpochSecond(), 1_000_000L), now.getNano() / 1_000);
        };
    }

    /**
     * A clock that never goes back, across every thread that reads it: the running maximum of {@code source}'s
     * readings. When {@code source} steps back (an NTP correction), it holds the highest time read until
     * {@code source} catches up. Shared by every reader, so no reading is ever below one already given to another
     * (TT-006).
     */
    static TimeSource monotonic(TimeSource source) {
        Objects.requireNonNull(source, "source");
        AtomicLong highest = new AtomicLong(Long.MIN_VALUE);
        return () -> {
            long now = source.nowMicros();
            return highest.accumulateAndGet(now, Math::max);
        };
    }
}
