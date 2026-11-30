package io.github.ahmedberrada.lob.fix;

import io.github.ahmedberrada.lob.core.SelfTradeMode;
import java.nio.file.Path;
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
 */
public record FixGatewayConfig(
        String bindAddress, int port, String senderCompId, List<String> memberCompIds, List<String> dropCopyCompIds,
        Path storeDirectory, SelfTradeMode selfTradeMode, Map<String, Long> memberIds, Map<String, Long> traderIds) {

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
    }
}
