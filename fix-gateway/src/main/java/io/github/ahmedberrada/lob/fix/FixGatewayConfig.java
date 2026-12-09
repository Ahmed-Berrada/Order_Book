package io.github.ahmedberrada.lob.fix;

import io.github.ahmedberrada.lob.core.SelfTradeMode;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Configuration of the FIX acceptor (ADR-0006 §2).
 *
 * @param bindAddress     interface to listen on; {@code 127.0.0.1} by default, since sessions are not
 *                        authenticated yet (phase 8)
 * @param port            TCP port to accept member connections on
 * @param senderCompId    the venue's CompID, {@code LOB} by default
 * @param memberCompIds   one TargetCompID per member session, provisioned in advance
 * @param dropCopyCompIds read-only sessions that receive a copy of every execution report (DC-001)
 * @param storeDirectory  where sequence numbers and sent messages are persisted
 * @param memberIds       the member ID of sessions that have a configured one; any other member session
 *                        takes {@link #selfTradeGroup(String)}. The member ID is also the session's self-trade
 *                        group (MB-002), shared by every session of the member
 * @param selfTradeMode   what the venue does when a member's order meets its own resting order (SP-002 to
 *                        SP-004); every member is its own self-trade prevention group
 * @param traderIds       the trader of sessions that act for a trader of their configured member (MB-005); any
 *                        other session is trader 0, the member itself. One session per trader
 * @param cancelOnDisconnect the member sessions whose party's orders are cancelled when they disconnect and do not log
 *                        on again within a grace period (RK-016); any other session's orders stay in the book
 * @param memberTraders   the configured traders of each configured member, which its own sessions may name order by
 *                        order (MB-009), besides those that have a session of their own
 */
public record FixGatewayConfig(
        String bindAddress, int port, String senderCompId, List<String> memberCompIds, List<String> dropCopyCompIds,
        Path storeDirectory, SelfTradeMode selfTradeMode, Map<String, Long> memberIds, Map<String, Long> traderIds,
        Map<String, CancelOnDisconnect> cancelOnDisconnect, Map<Long, Set<Long>> memberTraders) {

    /**
     * Cancel on disconnect for one session (RK-016). The scope names what is cancelled, and must be the session's own:
     * a trader's session cancels its trader's orders, a member's own session all its member's.
     *
     * @param scope what is cancelled: {@link Scope#TRADER} for a trader's session, {@link Scope#MEMBER} for a member's
     *              own session (trader 0)
     * @param grace how long the session may stay disconnected before its orders are cancelled; zero, at once
     */
    public record CancelOnDisconnect(Scope scope, Duration grace) {

        /** What a session's disconnection cancels. */
        public enum Scope {
            /** The orders of the session's trader, in every instrument, whoever entered them (RK-013). */
            TRADER,
            /** All the orders of the session's member, in every instrument, its traders' included (RK-006). */
            MEMBER
        }

        public CancelOnDisconnect {
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(grace, "grace");
            if (grace.isNegative()) {
                throw new IllegalArgumentException("a negative grace period for cancel on disconnect: " + grace);
            }
        }
    }

    /** No session cancels its orders on disconnect. */
    public FixGatewayConfig(
            String bindAddress, int port, String senderCompId, List<String> memberCompIds,
            List<String> dropCopyCompIds, Path storeDirectory, SelfTradeMode selfTradeMode,
            Map<String, Long> memberIds, Map<String, Long> traderIds) {
        this(bindAddress, port, senderCompId, memberCompIds, dropCopyCompIds, storeDirectory, selfTradeMode,
                memberIds, traderIds, Map.of(), Map.of());
    }

    /** This configuration, with cancel on disconnect for the sessions given (RK-016). */
    public FixGatewayConfig withCancelOnDisconnect(Map<String, CancelOnDisconnect> sessions) {
        return new FixGatewayConfig(bindAddress, port, senderCompId, memberCompIds, dropCopyCompIds, storeDirectory,
                selfTradeMode, memberIds, traderIds, sessions, memberTraders);
    }

    /** This configuration, with the configured traders of each member, which its sessions may name (MB-009). */
    public FixGatewayConfig withTraders(Map<Long, Set<Long>> traders) {
        return new FixGatewayConfig(bindAddress, port, senderCompId, memberCompIds, dropCopyCompIds, storeDirectory,
                selfTradeMode, memberIds, traderIds, cancelOnDisconnect, traders);
    }

    /**
     * Whether a member's own session may name a trader in an order's Parties (MB-009): a configured trader of its
     * configured member, or the trader of one of the member's sessions.
     */
    public boolean isTraderOf(long memberId, long traderId) {
        if (traderId <= 0) {
            return false;
        }
        if (memberTraders.getOrDefault(memberId, Set.of()).contains(traderId)) {
            return true;
        }
        return traderIds.entrySet().stream().anyMatch(session -> session.getValue() == traderId
                && memberIds.getOrDefault(session.getKey(), -1L) == memberId);
    }

    /** Every session acts for its member itself, trader 0. */
    public FixGatewayConfig(
            String bindAddress, int port, String senderCompId, List<String> memberCompIds,
            List<String> dropCopyCompIds, Path storeDirectory, SelfTradeMode selfTradeMode,
            Map<String, Long> memberIds) {
        this(bindAddress, port, senderCompId, memberCompIds, dropCopyCompIds, storeDirectory, selfTradeMode,
                memberIds, Map.of());
    }

    /** Members take the member ID derived from their CompID. */
    public FixGatewayConfig(
            String bindAddress, int port, String senderCompId, List<String> memberCompIds,
            List<String> dropCopyCompIds, Path storeDirectory, SelfTradeMode selfTradeMode) {
        this(bindAddress, port, senderCompId, memberCompIds, dropCopyCompIds, storeDirectory, selfTradeMode,
                Map.of());
    }

    /** Cancels the incoming order when it meets one of its own member's orders. */
    public FixGatewayConfig(
            String bindAddress, int port, String senderCompId, List<String> memberCompIds,
            List<String> dropCopyCompIds, Path storeDirectory) {
        this(bindAddress, port, senderCompId, memberCompIds, dropCopyCompIds, storeDirectory,
                SelfTradeMode.CANCEL_NEWEST);
    }

    /** Listens on the loopback interface only, with no drop copy session. */
    public FixGatewayConfig(int port, String senderCompId, List<String> memberCompIds, Path storeDirectory) {
        this("127.0.0.1", port, senderCompId, memberCompIds, List.of(), storeDirectory);
    }

    /**
     * The self-trade prevention group of a member (SP-001): a number derived from its CompID alone, so
     * that reordering or extending the configured members never gives a journaled order another owner.
     * {@link String#hashCode()} is specified by the language, hence stable across JVMs and releases.
     */
    public static long selfTradeGroup(String compId) {
        return compId.hashCode() & 0x7fff_ffffL;
    }

    /** The member a session acts for: its configured member ID, or one derived from its CompID. */
    public long memberId(String compId) {
        Long configured = memberIds.get(compId);
        return configured != null ? configured : selfTradeGroup(compId);
    }

    /** The trader of its member a session acts for (MB-005): its configured trader, or 0, the member itself. */
    public long traderId(String compId) {
        return traderIds.getOrDefault(compId, 0L);
    }

    public FixGatewayConfig {
        Objects.requireNonNull(bindAddress, "bindAddress");
        memberIds = Map.copyOf(memberIds);
        traderIds = Map.copyOf(traderIds);
        cancelOnDisconnect = Map.copyOf(cancelOnDisconnect);
        Map<Long, Set<Long>> traders = new java.util.HashMap<>();
        memberTraders.forEach((member, ids) -> traders.put(member, Set.copyOf(ids)));
        memberTraders = Map.copyOf(traders);
        Objects.requireNonNull(senderCompId, "senderCompId");
        Objects.requireNonNull(storeDirectory, "storeDirectory");
        Objects.requireNonNull(selfTradeMode, "selfTradeMode");
        memberCompIds = List.copyOf(memberCompIds);
        dropCopyCompIds = List.copyOf(dropCopyCompIds);
        if (port < 1 || port > 65_535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        if (memberCompIds.isEmpty()) {
            throw new IllegalArgumentException("at least one member session is required");
        }
        List<String> all = new ArrayList<>(memberCompIds);
        all.addAll(dropCopyCompIds);
        if (all.stream().distinct().count() != all.size()) {
            throw new IllegalArgumentException("duplicate CompID among members and drop copies: " + all);
        }
        // The sessions of one configured member share its group, so that they never trade with each other. Two
        // members in one group would be prevented from trading with each other: refuse to start instead. A session
        // with no configured member is a member of its own, whose group is derived from its CompID.
        Set<Long> configuredGroups = new HashSet<>();
        Set<Long> derivedGroups = new HashSet<>();
        Set<List<Long>> parties = new HashSet<>();
        for (String member : memberCompIds) {
            Long configured = memberIds.get(member);                            // the fields are not set yet
            long id = configured != null ? configured : selfTradeGroup(member);
            boolean collides = id <= 0 || derivedGroups.contains(id)
                    || (configured == null && configuredGroups.contains(id));
            if (collides) {
                throw new IllegalArgumentException("self-trade group collision for member " + member);
            }
            (configured != null ? configuredGroups : derivedGroups).add(id);
            Long trader = traderIds.get(member);
            if (trader != null && (trader <= 0 || configured == null)) {
                throw new IllegalArgumentException("the FIX session " + member + " names trader " + trader
                        + ": a trader is positive and belongs to a configured member (MB-005)");
            }
            if (!parties.add(List.of(id, trader == null ? 0L : trader))) {
                throw new IllegalArgumentException("the FIX session " + member + " acts for the same trader of member "
                        + id + " as another session: one session per trader");
            }
        }
        // RK-016: the scope says what a disconnection cancels, so it must be the session's own: a trader's session
        // cannot cancel its member's orders, nor the member's own session only some of them.
        for (Map.Entry<String, CancelOnDisconnect> session : cancelOnDisconnect.entrySet()) {
            if (!memberCompIds.contains(session.getKey())) {
                throw new IllegalArgumentException("cancel on disconnect for " + session.getKey()
                        + ", which is not a member session (RK-016)");
            }
            CancelOnDisconnect.Scope own = traderIds.containsKey(session.getKey())
                    ? CancelOnDisconnect.Scope.TRADER : CancelOnDisconnect.Scope.MEMBER;
            if (session.getValue().scope() != own) {
                throw new IllegalArgumentException("cancel on disconnect for " + session.getKey() + " has scope "
                        + session.getValue().scope() + ", but the session acts for its "
                        + (own == CancelOnDisconnect.Scope.TRADER ? "trader" : "member itself")
                        + ": its scope is " + own + " (RK-016)");
            }
        }
    }
}
