package io.github.ahmedberrada.lob.marketdata.transparency;

import io.github.ahmedberrada.lob.core.TradeExecuted;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The venue's post-trade transparency (ADR-0029): its MIC, and the settings in force over time, each version with its
 * trading days and each instrument's identifier, currency and large-in-scale thresholds. Turns a trade into its
 * publication, deterministically: a trade is evaluated with the version in force at its timestamp, so the same trade
 * gives the same publication on every run, whatever the clock, and a version added later leaves the trades before it
 * as they were published (TT-006, TT-007).
 *
 * @param mic      the venue's market identifier code (ISO 10383): four capital letters or digits
 * @param versions the settings in the order they came into force: the first in force since forever, each later one
 *                 from the start of its date
 */
public record TransparencyPolicy(String mic, List<Version> versions) {

    /**
     * The settings in force from a date (TT-007).
     *
     * @param effectiveFrom the first day they apply to, from its start in the time zone of the version before; {@code
     *                      null} for the first version, in force since forever
     * @param calendar      the trading days
     * @param instruments   each configured instrument's settings, by symbol
     */
    public record Version(LocalDate effectiveFrom, TradingCalendar calendar,
            Map<String, InstrumentTransparency> instruments) {

        public Version {
            Objects.requireNonNull(calendar, "calendar");
            instruments = Map.copyOf(instruments);
        }

        /** An instrument's settings, or those of an instrument for which nothing is configured. */
        public InstrumentTransparency instrument(String symbol) {
            InstrumentTransparency configured = instruments.get(symbol);
            return configured != null ? configured : InstrumentTransparency.unconfigured(symbol);
        }
    }

    public TransparencyPolicy {
        Objects.requireNonNull(mic, "mic");
        versions = List.copyOf(versions);
        if (!mic.matches("[0-9A-Z]{4}")) {
            throw new IllegalArgumentException("not a MIC (ISO 10383): " + mic);
        }
        if (versions.isEmpty() || versions.getFirst().effectiveFrom() != null) {
            throw new IllegalArgumentException("the first transparency settings are in force since forever, "
                    + "with no effective date");
        }
        for (int i = 1; i < versions.size(); i++) {
            LocalDate date = versions.get(i).effectiveFrom();
            if (date == null) {
                throw new IllegalArgumentException("a change of the transparency settings needs an effective date");
            }
            LocalDate before = versions.get(i - 1).effectiveFrom();
            if (before != null && !date.isAfter(before)) {
                throw new IllegalArgumentException("changes of the transparency settings must be in date order, each "
                        + "date once: " + before + " then " + date);
            }
            if (i > 1 && start(versions, i) <= start(versions, i - 1)) {
                throw new IllegalArgumentException("the transparency settings of " + date + " would come into force "
                        + "before those of " + before + ", with the time zone changed between them");
            }
        }
    }

    /**
     * A policy from a list of instruments, in force since forever.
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
        return new TransparencyPolicy(mic, List.of(new Version(null, calendar, bySymbol)));
    }

    /**
     * This policy with a change from {@code effectiveFrom}: the trading days become {@code calendar}, and the
     * instruments of {@code largeInScale} take those thresholds, keeping their ISIN and currency; the other
     * instruments keep their thresholds. The trades before that date keep the settings they were published with
     * (TT-007).
     *
     * @throws IllegalArgumentException if the date is not after that of the last change
     */
    public TransparencyPolicy changedFrom(LocalDate effectiveFrom, TradingCalendar calendar,
            Map<String, LargeInScale> largeInScale) {
        Objects.requireNonNull(effectiveFrom, "effectiveFrom");
        Version last = versions.getLast();
        Map<String, InstrumentTransparency> instruments = new HashMap<>(last.instruments());
        largeInScale.forEach((symbol, thresholds) -> {
            InstrumentTransparency before = last.instrument(symbol);
            instruments.put(symbol, new InstrumentTransparency(symbol, before.isin(), before.currency(), thresholds));
        });
        List<Version> changed = new ArrayList<>(versions);
        changed.add(new Version(effectiveFrom, calendar, instruments));
        return new TransparencyPolicy(mic, changed);
    }

    /** The settings in force at a time, in microseconds since the epoch (TT-007). */
    public Version version(long timestampMicros) {
        for (int i = versions.size() - 1; i > 0; i--) {
            if (timestampMicros >= start(versions, i)) {
                return versions.get(i);
            }
        }
        return versions.getFirst();
    }

    /** The deferral a trade at this price and quantity, at this time, may have, if it is large in scale (TT-004). */
    public Optional<Deferral> deferral(String symbol, BigDecimal tickSize, long timestampMicros, long priceTicks,
            long quantity) {
        return version(timestampMicros).instrument(symbol).largeInScale()
                .deferral(value(tickSize, priceTicks, quantity));
    }

    /** Whether a trade's publication is deferred, and so kept out of the real-time feeds (TT-006). */
    public boolean deferred(String symbol, BigDecimal tickSize, long timestampMicros, TradeExecuted trade) {
        return deferral(symbol, tickSize, timestampMicros, trade.priceTicks(), trade.quantity()).isPresent();
    }

    /**
     * A trade's publication (TT-001 to TT-005, TT-008), with the settings in force at its time (TT-007).
     *
     * @param timestampMicros the journal timestamp of the command that made the trade (RS-006)
     */
    public TradePublication publication(String symbol, BigDecimal tickSize, long timestampMicros, TradeExecuted trade) {
        Version version = version(timestampMicros);
        InstrumentTransparency instrument = version.instrument(symbol);
        Optional<Deferral> deferral = instrument.largeInScale()
                .deferral(value(tickSize, trade.priceTicks(), trade.quantity()));
        long published = deferral.map(d -> version.calendar().publicationMicros(timestampMicros, d))
                .orElse(timestampMicros);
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

    /** When version {@code i}, not the first, comes into force: its date's start, in the time zone in force before. */
    private static long start(List<Version> versions, int i) {
        return TradingCalendar.micros(
                versions.get(i).effectiveFrom().atStartOfDay(versions.get(i - 1).calendar().zone()));
    }

    private static BigDecimal value(BigDecimal tickSize, long priceTicks, long quantity) {
        return tickSize.multiply(BigDecimal.valueOf(priceTicks)).multiply(BigDecimal.valueOf(quantity));
    }
}
