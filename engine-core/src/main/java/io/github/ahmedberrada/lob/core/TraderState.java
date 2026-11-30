package io.github.ahmedberrada.lob.core;

import java.util.Objects;

/**
 * What the engine keeps about a trader of a member, as captured in an {@link EngineSnapshot} (MB-008).
 *
 * @param limits      the trader's own pre-trade limits, the five of RK-001 (RK-009)
 * @param suspended   whether the trader's kill switch is on (RK-012)
 * @param netPosition the lots the trader bought minus the lots it sold (RK-011)
 */
public record TraderState(long memberId, long traderId, MemberLimits limits, boolean suspended, long netPosition) {

    public TraderState {
        Objects.requireNonNull(limits, "limits");
    }
}
