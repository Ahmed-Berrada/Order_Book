package io.github.ahmedberrada.lob.api;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;

/**
 * Which member, and which trader of it, a REST request acts for (AC-005, AC-016), always ones the venue knows
 * (AC-015).
 */
@Component
class MemberResolver {

    /** A member and one of its traders; trader 0 is the member itself, member 0 the operator (MB-005). */
    record Party(long memberId, long traderId) {
    }

    private final java.util.Set<Long> known;
    private final java.util.Map<Long, java.util.Set<Long>> traders;

    MemberResolver(LobProperties properties) {
        this.known = properties.memberIds();
        this.traders = properties.traderIds();
    }

    /**
     * @param authentication the caller, or {@code null} when security is off
     * @param header         the {@code X-Member-Id} header, or {@code null}
     * @param traderHeader   the {@code X-Trader-Id} header, or {@code null}
     * @throws AccessDeniedException if a member user names another member, or a trader other than its own
     * @throws org.springframework.web.server.ResponseStatusException {@code 400} if the headers name a member the venue
     *                                                               does not have (AC-015), or a trader its member
     *                                                               does not have (AC-016)
     */
    Party resolve(Authentication authentication, Long header, Long traderHeader) {
        if (authentication == null || authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
            if (header != null && header != 0 && !known.contains(header)) {
                throw badRequest("X-Member-Id names no member of the venue (lob.members)");
            }
            long member = header == null ? 0 : header;
            long trader = traderHeader == null ? 0 : traderHeader;
            if (trader != 0 && !traders.getOrDefault(member, java.util.Set.of()).contains(trader)) {
                throw badRequest(member == 0 ? "X-Trader-Id needs the X-Member-Id of its member"
                        : "X-Trader-Id names no trader of member " + member + " (lob.members[].traders)");
            }
            return new Party(member, trader);
        }
        long member = -1;
        long trader = 0;
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String name = authority.getAuthority();
            if (name.startsWith(SecurityConfiguration.MEMBER_AUTHORITY)) {
                member = Long.parseLong(name.substring(SecurityConfiguration.MEMBER_AUTHORITY.length()));
            } else if (name.startsWith(SecurityConfiguration.TRADER_AUTHORITY)) {
                trader = Long.parseLong(name.substring(SecurityConfiguration.TRADER_AUTHORITY.length()));
            }
        }
        if (member < 0) {
            throw new AccessDeniedException("the user acts for no member");
        }
        if (header != null && header != member) {
            throw new AccessDeniedException("a member user acts for its own member only");
        }
        if (traderHeader != null && traderHeader != trader) {
            throw new AccessDeniedException("a member user acts for its own trader only");    // AC-016
        }
        return new Party(member, trader);
    }

    private static org.springframework.web.server.ResponseStatusException badRequest(String why) {
        return new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_REQUEST, why);
    }
}
