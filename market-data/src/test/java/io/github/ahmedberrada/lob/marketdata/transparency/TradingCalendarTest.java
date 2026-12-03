package io.github.ahmedberrada.lob.marketdata.transparency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.github.ahmedberrada.lob.core.Rulebook;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

@Rulebook("TT-005")
class TradingCalendarTest {

    private static final TradingCalendar PARIS = new TradingCalendar(ZoneId.of("Europe/Paris"), LocalTime.of(17, 30));
    private static final TradingCalendar UTC = new TradingCalendar(ZoneOffset.UTC, LocalTime.of(16, 30));

    private static long micros(String instant) {
        Instant i = Instant.parse(instant);
        return i.getEpochSecond() * 1_000_000L + i.getNano() / 1_000;
    }

    private static String published(TradingCalendar calendar, String trade, Deferral deferral) {
        return TradingCalendar.instant(calendar.publicationMicros(micros(trade), deferral)).toString();
    }

    @Test
    void sixtyAndOneHundredTwentyMinutesAfterTheTradeToTheMicrosecond() {
        assertThat(published(UTC, "2026-12-02T10:15:30.123456Z", Deferral.MINUTES_60))
                .isEqualTo("2026-12-02T11:15:30.123456Z");
        assertThat(published(UTC, "2026-12-02T10:15:30.123456Z", Deferral.MINUTES_120))
                .isEqualTo("2026-12-02T12:15:30.123456Z");
        // a period that ends after the trading day ends then: the deferral is a maximum, never stretched
        assertThat(published(UTC, "2026-12-04T16:00:00Z", Deferral.MINUTES_120)).isEqualTo("2026-12-04T18:00:00Z");
    }

    @Test
    void endOfDayIsTheEndOfTheTradesTradingDayInTheVenuesTimeZone() {
        // 17:30 in Paris is 16:30 UTC in winter, 15:30 UTC in summer
        assertThat(published(PARIS, "2026-12-02T09:00:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-02T16:30:00Z");
        assertThat(published(PARIS, "2026-07-01T09:00:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-07-01T15:30:00Z");
    }

    @Test
    void aTradeLessThanTwoHoursBeforeTheEndIsPublishedAtNoonOfTheNextTradingDay() {
        // exactly two hours before the end is not less than two hours: the end of the day
        assertThat(published(UTC, "2026-12-02T14:30:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-02T16:30:00Z");
        assertThat(published(UTC, "2026-12-02T14:30:00.000001Z", Deferral.END_OF_DAY))
                .isEqualTo("2026-12-03T12:00:00Z");
        assertThat(published(UTC, "2026-12-02T20:00:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-03T12:00:00Z");
    }

    @Test
    void weekendsAreNotTradingDays() {
        // Friday late: Monday noon; Saturday and Sunday: Monday noon
        assertThat(published(UTC, "2026-12-04T15:00:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-07T12:00:00Z");
        assertThat(published(UTC, "2026-12-05T09:00:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-07T12:00:00Z");
        assertThat(published(UTC, "2026-12-06T23:59:59Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-07T12:00:00Z");
        // Monday before the open: that Monday's end
        assertThat(published(UTC, "2026-12-07T01:00:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-07T16:30:00Z");
        assertThat(TradingCalendar.tradingDay(java.time.LocalDate.of(2026, 12, 4))).isTrue();
    }

    @Test
    void theLocalDateDecidesTheTradingDay() {
        // 23:30 UTC on Thursday is already Friday 00:30 in Paris: Friday's end
        assertThat(published(PARIS, "2026-12-03T23:30:00Z", Deferral.END_OF_DAY)).isEqualTo("2026-12-04T16:30:00Z");
    }

    @Test
    @Rulebook("TT-010")
    void theTradingDayMustLeaveRoomForItsLastTwoHours() {
        assertThatIllegalArgumentException().isThrownBy(() -> new TradingCalendar(ZoneOffset.UTC, LocalTime.of(1, 59)));
        assertThat(new TradingCalendar(ZoneOffset.UTC, LocalTime.of(2, 0)).dayEnd()).isEqualTo(LocalTime.of(2, 0));
    }

    @Test
    void timestampsBeforeTheEpochConvertExactly() {
        assertThat(TradingCalendar.instant(-1)).isEqualTo(Instant.parse("1969-12-31T23:59:59.999999Z"));
    }
}
