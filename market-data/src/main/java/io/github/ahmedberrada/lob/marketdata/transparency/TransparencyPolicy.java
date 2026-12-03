package io.github.ahmedberrada.lob.marketdata.transparency;

import io.github.ahmedberrada.lob.core.TradeExecuted;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The venue's post-trade transparency (ADR-0029): its MIC, its trading days, and each instrument's identifier,
 * currency and large-in-scale thresholds. Turns a trade into its publication, deterministically: the same trade gives
 * the same publication on every run, whatever the clock (TT-006).
 *
 * @param mic the venue's market identifier code (ISO 10383): four capital letters or digits
 */
public record TransparencyPolicy(String mic, TradingCalendar calendar, Map<String, InstrumentTransparency> instruments) {

    public TransparencyPolicy {
        Objects.requireNonNull(mic, "mic");
        Objects.requireNonNull(calendar, "calendar");
        instruments = Map.copyOf(instruments);
        if (!mic.matches("[0-9A-Z]{4}")) {
            throw new IllegalArgumentException("not a MIC (ISO 10383): " + mic);
        }
    }

    /**
     * A policy from a list of instruments.
     *
     * @throws IllegalArgumentException if an instrument is listed twice
     */
    public static TransparencyPolicy of(String mic, TradingCalendar calendar, List<InstrumentTransparency> instruments) {
        Map<String, InstrumentTransparency> bySymbol = new HashMap<>();
        for (InstrumentTransparency instrument : instruments) {
            if (bySymbol.put(instrument.symbol(), instrument) != null) {
                throw new IllegalArgumentException("transparency is configured twice for " + instrument.symbol());
            }
        }
        return new TransparencyPolicy(mic, calendar, bySymbol);
    }

    /** An instrument's settings, or those of an instrument for which nothing is configured. */
    public InstrumentTransparency instrument(String symbol) {
        InstrumentTransparency configured = instruments.get(symbol);
        return configured != null ? configured : InstrumentTransparency.unconfigured(symbol);
    }

    /** The deferral a trade at this price and quantity may have, if it is large in scale (TT-004). */
    public Optional<Deferral> deferral(String symbol, BigDecimal tickSize, long priceTicks, long quantity) {
        return instrument(symbol).largeInScale().deferral(value(tickSize, priceTicks, quantity));
    }

    /** Whether a trade's publication is deferred, and so kept out of the real-time feeds (TT-006). */
    public boolean deferred(String symbol, BigDecimal tickSize, TradeExecuted trade) {
        return deferral(symbol, tickSize, trade.priceTicks(), trade.quantity()).isPresent();
    }

    /**
     * A trade's publication (TT-001 to TT-005, TT-008).
     *
     * @param timestampMicros the journal timestamp of the command that made the trade (RS-006)
     */
    public TradePublication publication(String symbol, BigDecimal tickSize, long timestampMicros, TradeExecuted trade) {
        InstrumentTransparency instrument = instrument(symbol);
        Optional<Deferral> deferral = deferral(symbol, tickSize, trade.priceTicks(), trade.quantity());
        long published = deferral.map(d -> calendar.publicationMicros(timestampMicros, d)).orElse(timestampMicros);
        return new TradePublication(transactionId(symbol, trade.sequence()), symbol,
                instrument.isin() == null ? "SYMBOL" : "ISIN",
                instrument.isin() == null ? symbol : instrument.isin(),
                tickSize.multiply(BigDecimal.valueOf(trade.priceTicks())), instrument.currency(), trade.quantity(), mic,
                timestampMicros, published,
                deferral.isPresent() ? List.of(TradePublication.LARGE_IN_SCALE) : List.of(), trade.sequence());
    }

    /**
     * The transaction identification code (TT-002): the symbol, then the trade's event sequence in 19 digits, as the
     * venue's trade code in its RTS 22 reports (TR-001).
     */
    public static String transactionId(String symbol, long eventSequence) {
        String sequence = Long.toString(eventSequence);
        return symbol + "0".repeat(Math.max(0, 19 - sequence.length())) + sequence;
    }

    private static BigDecimal value(BigDecimal tickSize, long priceTicks, long quantity) {
        return tickSize.multiply(BigDecimal.valueOf(priceTicks)).multiply(BigDecimal.valueOf(quantity));
    }
}
