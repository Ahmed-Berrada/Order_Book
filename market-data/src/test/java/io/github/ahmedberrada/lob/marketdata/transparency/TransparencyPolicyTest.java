package io.github.ahmedberrada.lob.marketdata.transparency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.TradeExecuted;
import java.math.BigDecimal;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class TransparencyPolicyTest {

    static final TradingCalendar CALENDAR = new TradingCalendar(ZoneOffset.UTC, LocalTime.of(16, 30));
    static final BigDecimal TICK = new BigDecimal("0.01");
    /** 2026-12-02T10:00:00.000007Z, a Wednesday. */
    static final long TEN_AM = 1_796_205_600_000_007L;

    static final TransparencyPolicy POLICY = TransparencyPolicy.of("XLOB", CALENDAR, List.of(
            new InstrumentTransparency("AAPL", "US0378331005", "EUR", LargeInScale.parse("400000:MINUTES_60")),
            new InstrumentTransparency("MSFT", null, "USD", LargeInScale.NONE)));

    private static TradeExecuted trade(long sequence, long priceTicks, long quantity) {
        return new TradeExecuted(sequence, 2, 1, Side.BUY, priceTicks, quantity, 0, 0, 7, 8, 3, 4);
    }

    @Test
    @Rulebook({"TT-001", "TT-003"})
    void anOrdinaryTradeIsPublishedAtOnceWithTheFieldsOfRts1() {
        TradePublication publication = POLICY.publication("AAPL", TICK, TEN_AM, trade(42, 18_550, 100));

        assertThat(publication).isEqualTo(new TradePublication("AAPL0000000000000000042", "AAPL", "ISIN",
                "US0378331005", new BigDecimal("185.50"), "EUR", 100, "XLOB", TEN_AM, TEN_AM, List.of(), 42));
        assertThat(publication.deferred()).isFalse();
        assertThat(publication.toString()).doesNotContain("member", "trader", "order");
    }

    @Test
    @Rulebook("TT-001")
    void withoutAnIsinTheSymbolIdentifiesTheInstrument() {
        TradePublication publication = POLICY.publication("MSFT", TICK, TEN_AM, trade(3, 40_000, 1_000_000));
        assertThat(publication.instrumentIdType()).isEqualTo("SYMBOL");
        assertThat(publication.instrumentId()).isEqualTo("MSFT");
        assertThat(publication.currency()).isEqualTo("USD");
        assertThat(publication.flags()).isEmpty();                            // no thresholds: never deferred
        TradePublication unconfigured = POLICY.publication("TSLA", TICK, TEN_AM, trade(3, 100, 1));
        assertThat(unconfigured.currency()).isEqualTo(InstrumentTransparency.DEFAULT_CURRENCY);
        assertThat(unconfigured.instrumentId()).isEqualTo("TSLA");
    }

    @Test
    @Rulebook({"TT-004", "TT-008"})
    void aLargeInScaleTradeIsFlaggedAndDeferredFromItsValue() {
        // 4,000 at 100.00 is 400,000.00: the threshold itself
        TradePublication large = POLICY.publication("AAPL", TICK, TEN_AM, trade(5, 10_000, 4_000));
        assertThat(large.flags()).containsExactly("LRGS");
        assertThat(large.deferred()).isTrue();
        assertThat(large.publicationTimeMicros()).isEqualTo(TEN_AM + 3_600_000_000L);
        assertThat(POLICY.deferred("AAPL", TICK, trade(5, 10_000, 4_000))).isTrue();
        // one tick lower: 399,996.00, published at once
        TradePublication below = POLICY.publication("AAPL", TICK, TEN_AM, trade(6, 9_999, 4_000));
        assertThat(below.flags()).isEmpty();
        assertThat(below.publicationTimeMicros()).isEqualTo(TEN_AM);
        assertThat(POLICY.deferral("AAPL", TICK, 9_999, 4_000)).isEmpty();
    }

    @Test
    @Rulebook({"TT-002", "TT-006"})
    void theSameTradeAlwaysGivesTheSamePublication() {
        TradePublication first = POLICY.publication("AAPL", TICK, TEN_AM, trade(5, 10_000, 4_000));
        TradePublication again = TransparencyPolicy.of("XLOB", CALENDAR, List.copyOf(POLICY.instruments().values()))
                .publication("AAPL", TICK, TEN_AM, trade(5, 10_000, 4_000));
        assertThat(again).isEqualTo(first);
        assertThat(TransparencyPolicy.transactionId("AAPL", 1)).isEqualTo("AAPL0000000000000000001");
        assertThat(TransparencyPolicy.transactionId("AAPL", Long.MAX_VALUE)).isEqualTo("AAPL9223372036854775807");
    }

    @Test
    @Rulebook("TT-010")
    void identifiersAreChecked() {
        assertThatIllegalArgumentException().isThrownBy(() -> TransparencyPolicy.of("XLO", CALENDAR, List.of()))
                .withMessageContaining("MIC");
        assertThatIllegalArgumentException().isThrownBy(() -> TransparencyPolicy.of("xlob", CALENDAR, List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> TransparencyPolicy.of("XLOB", CALENDAR, List.of(
                InstrumentTransparency.unconfigured("AAPL"), InstrumentTransparency.unconfigured("AAPL"))))
                .withMessageContaining("twice");
        assertThatIllegalArgumentException().isThrownBy(() -> new InstrumentTransparency("AAPL", "US0378331006", "EUR",
                LargeInScale.NONE)).withMessageContaining("ISIN");
        assertThatIllegalArgumentException().isThrownBy(() -> new InstrumentTransparency("AAPL", "US037833100", "EUR",
                LargeInScale.NONE)).withMessageContaining("ISIN");
        assertThatIllegalArgumentException().isThrownBy(() -> new InstrumentTransparency("AAPL", null, "Eur",
                LargeInScale.NONE)).withMessageContaining("ISO 4217");
        assertThat(InstrumentTransparency.isIsin("DE0007164600")).isTrue();      // SAP
        assertThat(InstrumentTransparency.isIsin("GB0002634946")).isTrue();      // BAE Systems
        assertThat(InstrumentTransparency.isIsin("FR0000131104")).isTrue();      // BNP Paribas
    }
}
