package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.journal.EventBatch;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Converts the journal's microsecond timestamps (RS-006) to instants for JSON. */
final class Timestamps {

    private Timestamps() {
    }

    static Instant of(EventBatch batch) {
        return of(batch.timestampMicros());
    }

    static Instant of(long micros) {
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS);
    }

    /** An instant in microseconds since the epoch, any finer part dropped. */
    static long micros(Instant instant) {
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1_000);
    }
}
