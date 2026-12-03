package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.marketdata.transparency.TradePublication;
import io.github.ahmedberrada.lob.marketdata.transparency.TradePublications;
import java.time.Instant;
import java.util.List;

/**
 * An instrument's trades as the venue makes them public (TT-001), in the order they became public, up to
 * {@code asOf}: none is shown before its publication time (TT-006).
 *
 * @param asOf     every trade made public by this time and after {@code since} is in the response, unless it is not
 *                 {@code complete}
 * @param next     the {@code since} of the next request: it misses none and repeats none
 * @param complete whether the response holds every trade up to {@code asOf}, or stopped at the limit
 */
public record TradesResponse(String symbol, Instant asOf, Instant next, boolean complete, List<Trade> trades) {

    /**
     * One trade (RTS 1 Annex I Table 2).
     *
     * @param transactionId    the transaction identification code (TT-002)
     * @param tradeTime        the trading date and time, to the microsecond
     * @param publicationTime  when it was made public: the trade time, or later for a deferred trade
     * @param instrumentIdType {@code ISIN}, or {@code SYMBOL} for an instrument the venue has no ISIN for
     * @param price            a decimal string, in {@code currency}
     * @param venue            the venue's MIC
     * @param flags            RTS 1 Table 3: {@code LRGS} for a deferred trade (TT-008)
     */
    public record Trade(String transactionId, Instant tradeTime, Instant publicationTime, String instrumentIdType,
            String instrumentId, String price, String currency, long quantity, String venue, List<String> flags) {

        static Trade of(TradePublication p) {
            return new Trade(p.transactionId(), Timestamps.of(p.tradeTimeMicros()),
                    Timestamps.of(p.publicationTimeMicros()), p.instrumentIdType(), p.instrumentId(),
                    p.price().toPlainString(), p.currency(), p.quantity(), p.venue(), p.flags());
        }
    }

    static TradesResponse of(String symbol, long horizonMicros, TradePublications.Page page) {
        return new TradesResponse(symbol, Timestamps.of(horizonMicros), Timestamps.of(page.next()), page.complete(),
                page.publications().stream().map(Trade::of).toList());
    }
}
