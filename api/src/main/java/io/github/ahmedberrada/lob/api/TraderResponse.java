package io.github.ahmedberrada.lob.api;

import io.github.ahmedberrada.lob.core.MemberLimits;
import io.github.ahmedberrada.lob.core.TraderState;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import java.math.BigDecimal;
import java.util.List;

/** A trader's limits, suspension and net position in every instrument (RK-009, RK-011, RK-012). */
public record TraderResponse(long memberId, long traderId, List<InstrumentState> instruments) {

    /** One instrument's view of the trader; limits in venue units, {@code 0} meaning none. */
    public record InstrumentState(
            String symbol, boolean suspended, long netPosition, long maxOrderQuantity, BigDecimal maxOrderNotional,
            long priceCollarBps, long maxOpenOrders, long maxNetPosition) {

        static InstrumentState of(InstrumentConfig instrument, TraderState state) {
            MemberLimits limits = state.limits();
            return new InstrumentState(instrument.symbol(), state.suspended(), state.netPosition(),
                    limits.maxOrderQuantity(), instrument.tickSize().multiply(BigDecimal.valueOf(limits.maxOrderNotional())),
                    limits.priceCollarBps(), limits.maxOpenOrders(), limits.maxNetPosition());
        }
    }
}
