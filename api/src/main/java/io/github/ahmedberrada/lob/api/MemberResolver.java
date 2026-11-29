package io.github.ahmedberrada.lob.api;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;

/** Which member a REST request acts for (AC-005), always one the venue knows (AC-015). */
@Component
class MemberResolver {

    private final java.util.Set<Long> known;

    MemberResolver(LobProperties properties) {
        this.known = properties.memberIds();
    }

    /**
     * @param authentication the caller, or {@code null} when security is off
     * @param header         the {@code X-Member-Id} header, or {@code null}
     * @throws AccessDeniedException if a member user names another member
     * @throws org.springframework.web.server.ResponseStatusException {@code 400} if the header names a member the venue
     *                                                               does not have (AC-015)
     */
    long resolve(Authentication authentication, Long header) {
        if (authentication == null || authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
            if (header != null && header != 0 && !known.contains(header)) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "X-Member-Id names no member of the venue (lob.members)");
            }
            return header == null ? 0 : header;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if (authority.getAuthority().startsWith(SecurityConfiguration.MEMBER_AUTHORITY)) {
                long member = Long.parseLong(
                        authority.getAuthority().substring(SecurityConfiguration.MEMBER_AUTHORITY.length()));
                if (header != null && header != member) {
                    throw new AccessDeniedException("a member user acts for its own member only");
                }
                return member;
            }
        }
        throw new AccessDeniedException("the user acts for no member");
    }
}
