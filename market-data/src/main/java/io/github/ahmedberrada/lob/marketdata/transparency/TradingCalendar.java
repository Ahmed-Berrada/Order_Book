package io.github.ahmedberrada.lob.marketdata.transparency;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Objects;

/**
 * The venue's trading days, for the end-of-day deferral (TT-005): Monday to Friday, each ending at {@code dayEnd} in
 * the venue's time zone. There is no holiday calendar: a public holiday on a weekday counts as a trading day.
 *
 * <p>Everything is computed from a trade's timestamp, never from a clock, so a publication time is the same on
 * every run (TT-006).
 */
public record TradingCalendar(ZoneId zone, LocalTime dayEnd) {

    /** A trade less than this close to the end of its trading day, or later, is published at noon of the next (TT-005). */
    static final long LATE_HOURS = 2;

    private static final LocalTime NOON = LocalTime.NOON;

    public TradingCalendar {
        Objects.requireNonNull(zone, "zone");
        Objects.requireNonNull(dayEnd, "dayEnd");
        if (dayEnd.isBefore(LocalTime.of((int) LATE_HOURS, 0))) {
            throw new IllegalArgumentException("the trading day must end at " + LATE_HOURS + ":00 or later: "
                    + dayEnd);
        }
    }

    /**
     * When a trade with this deferral is published, in microseconds since the epoch (TT-005): 60 or 120 minutes
     * after it; at the end of its trading day; or, for a trade less than two hours before that end, after it or on a
     * day that is not a trading day, at noon of the next trading day.
     */
    long publicationMicros(long tradeMicros, Deferral deferral) {
        if (deferral != Deferral.END_OF_DAY) {
            return Math.addExact(tradeMicros, deferral.delayMicros());
        }
        LocalDateTime trade = LocalDateTime.ofInstant(instant(tradeMicros), zone);
        LocalDate date = trade.toLocalDate();
        if (tradingDay(date) && !trade.isAfter(date.atTime(dayEnd).minusHours(LATE_HOURS))) {
            return micros(ZonedDateTime.of(date, dayEnd, zone));
        }
        LocalDate next = date.plusDays(1);
        while (!tradingDay(next)) {
            next = next.plusDays(1);
        }
        return micros(ZonedDateTime.of(next, NOON, zone));
    }

    static boolean tradingDay(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
    }

    static Instant instant(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L);
    }

    private static long micros(ZonedDateTime time) {
        Instant instant = time.toInstant();
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1_000);
    }
}
