package io.github.ahmedberrada.lob.core;

/**
 * One fill between an incoming order (taker) and a resting order (maker). The price is always the
 * maker's (CT-003). The remaining quantities correspond to FIX {@code LeavesQty}.
 *
 * @param aggressorSide         side of the taker; the buyer and seller follow from it
 * @param takerRemainingQuantity quantity of the taker still unfilled after this trade
 * @param makerRemainingQuantity quantity of the maker still resting after this trade
 * @param takerMemberId          the member of the taker (MB-002)
 * @param makerMemberId          the member of the maker (MB-002)
 * @param takerTraderId          the trader of the taker's member, 0 for the member itself (MB-006)
 * @param makerTraderId          the trader of the maker's member, 0 for the member itself (MB-006)
 */
public record TradeExecuted(
        long sequence,
        long takerOrderId,
        long makerOrderId,
        Side aggressorSide,
        long priceTicks,
        long quantity,
        long takerRemainingQuantity,
        long makerRemainingQuantity,
        long takerMemberId,
        long makerMemberId,
        long takerTraderId,
        long makerTraderId) implements Event {

    /** A trade between members themselves, traders 0. */
    public TradeExecuted(long sequence, long takerOrderId, long makerOrderId, Side aggressorSide, long priceTicks,
            long quantity, long takerRemainingQuantity, long makerRemainingQuantity, long takerMemberId,
            long makerMemberId) {
        this(sequence, takerOrderId, makerOrderId, aggressorSide, priceTicks, quantity, takerRemainingQuantity,
                makerRemainingQuantity, takerMemberId, makerMemberId, 0, 0);
    }

    /** A trade between members 0, as when the engine is used without members. */
    public TradeExecuted(long sequence, long takerOrderId, long makerOrderId, Side aggressorSide, long priceTicks,
            long quantity, long takerRemainingQuantity, long makerRemainingQuantity) {
        this(sequence, takerOrderId, makerOrderId, aggressorSide, priceTicks, quantity, takerRemainingQuantity,
                makerRemainingQuantity, 0, 0);
    }
}
