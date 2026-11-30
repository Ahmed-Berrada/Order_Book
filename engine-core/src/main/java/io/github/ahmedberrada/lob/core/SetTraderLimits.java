package io.github.ahmedberrada.lob.core;

import java.util.Objects;

/** Sets a trader's own pre-trade limits, which narrow its member's (RK-009). */
public record SetTraderLimits(long memberId, long traderId, MemberLimits limits) implements Command {
    public SetTraderLimits {
        Objects.requireNonNull(limits, "limits");
    }
}
