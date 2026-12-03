package io.github.ahmedberrada.lob.marketdata.transparency;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * One trade as the venue makes it public (MiFIR art. 6, RTS 1 Annex I Table 2, TT-001). No member, trader or order:
 * only what the market may see.
 *
 * @param transactionId      the transaction identification code (TT-002)
 * @param instrumentIdType   {@code ISIN}, or {@code SYMBOL} for an instrument the venue has no ISIN for
 * @param price              in {@code currency}
 * @param venue              the venue's MIC
 * @param tradeTimeMicros    the trading date and time: the command's journal timestamp, microseconds since the epoch, UTC
 * @param publicationTimeMicros when it is made public: the trade time, or later for a deferred trade (TT-003, TT-005)
 * @param flags              RTS 1 Table 3 flags: {@code LRGS} for a deferred trade, none otherwise (TT-008)
 * @param eventSequence      the event sequence of the trade in its instrument's journal
 */
public record TradePublication(String transactionId, String symbol, String instrumentIdType, String instrumentId,
        BigDecimal price, String currency, long quantity, String venue, long tradeTimeMicros,
        long publicationTimeMicros, List<String> flags, long eventSequence) {

    /** RTS 1 Table 3: the post-trade large-in-scale deferral flag. */
    public static final String LARGE_IN_SCALE = "LRGS";

    public TradePublication {
        Objects.requireNonNull(transactionId, "transactionId");
        Objects.requireNonNull(price, "price");
        flags = List.copyOf(flags);
    }

    /** Whether its publication was deferred (TT-004). */
    public boolean deferred() {
        return flags.contains(LARGE_IN_SCALE);
    }
}
