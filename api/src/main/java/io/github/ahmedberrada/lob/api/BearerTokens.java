package io.github.ahmedberrada.lob.api;

import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Bearer tokens from an OpenID Connect provider (AC-014): a signed JWT the venue checks (signature, issuer, audience,
 * expiry), whose roles, member and trader become the same authorities a configured user has, so that every rule of
 * access (AC-004, AC-005, AC-016) applies to it unchanged.
 */
final class BearerTokens {

    /** Signatures accepted: asymmetric only, so that the venue holds no key that could mint a token. */
    static final SignatureAlgorithm[] ALGORITHMS = {SignatureAlgorithm.RS256, SignatureAlgorithm.PS256,
        SignatureAlgorithm.ES256};

    private BearerTokens() {
    }

    /** How long the provider may take to answer a key fetch: a request waiting on it holds a thread. */
    static final int FETCH_TIMEOUT_MILLIS = 2_000;

    /**
     * The decoder: keys from the provider's JWK set, cached; every claim checked. The key set is fetched at most
     * once in 30 s whatever the tokens name (an unknown key ID cannot make the venue fetch again), the cache is
     * refreshed ahead of its expiry and kept through an outage of the provider, and a fetch gives up after 2 s: a
     * slow or absent provider makes tokens fail fast, never holds the API.
     */
    static JwtDecoder decoder(LobProperties.OidcProperties oidc) {
        if (oidc.audience() == null || oidc.audience().isBlank()) {
            throw new IllegalStateException("lob.security.oidc.issuer-uri is set but lob.security.oidc.audience is "
                    + "not: a token issued for another service would be accepted");
        }
        if (oidc.jwkSetUri() == null || oidc.jwkSetUri().isBlank()) {
            throw new IllegalStateException("lob.security.oidc.issuer-uri is set but lob.security.oidc.jwk-set-uri "
                    + "is not: the venue does not reach the provider to discover it (ADR-0017 §9)");
        }
        URL keys;
        try {
            keys = URI.create(oidc.jwkSetUri()).toURL();
        } catch (IllegalArgumentException | MalformedURLException e) {
            throw new IllegalStateException("lob.security.oidc.jwk-set-uri is not a URL: " + oidc.jwkSetUri(), e);
        }
        JWKSource<SecurityContext> source = JWKSourceBuilder.<SecurityContext>create(keys,
                        new DefaultResourceRetriever(FETCH_TIMEOUT_MILLIS, FETCH_TIMEOUT_MILLIS, 1 << 20))
                .cache(Duration.ofMinutes(15).toMillis(), FETCH_TIMEOUT_MILLIS)
                .refreshAheadCache(true)
                .rateLimited(Duration.ofSeconds(30).toMillis())
                .outageTolerant(Duration.ofHours(4).toMillis())
                .retrying(false)
                .build();
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSource(source)
                .jwsAlgorithms(a -> a.addAll(List.of(ALGORITHMS))).build();
        decoder.setJwtValidator(validator(oidc));
        return token -> {
            try {
                return decoder.decode(token);
            } catch (BadJwtException e) {
                throw e;
            } catch (JwtException e) {
                // The keys could not be had (an unknown key ID past the rate limit, the provider down with no keys
                // cached): the token cannot be verified, so it is refused like any other bad token, at once.
                throw new BadJwtException("the token's signing key is not available", e);
            }
        };
    }

    /** Spring Security's defaults (token type, certificate binding), with the venue's checks in place of its own. */
    static OAuth2TokenValidator<Jwt> validator(LobProperties.OidcProperties oidc) {
        return JwtValidators.createDefaultWithValidators(List.of(
                new JwtTimestampValidator(oidc.clockSkew()),
                new JwtIssuerValidator(oidc.issuerUri()),
                jwt -> jwt.getExpiresAt() != null ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(error("a token must expire")),
                jwt -> jwt.getSubject() != null && !jwt.getSubject().isBlank() ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(error("a token must name its subject")),
                jwt -> jwt.getAudience() != null && jwt.getAudience().contains(oidc.audience())
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(error("the token is not for this venue's audience"))));
    }

    /**
     * From a checked token to the venue's authorities; a token whose roles the venue cannot read is refused, and so is
     * one naming a trader that is not configured under its member (AC-016).
     */
    static Converter<Jwt, AbstractAuthenticationToken> converter(LobProperties.OidcProperties oidc,
            java.util.Set<Long> members, java.util.Map<Long, java.util.Set<Long>> traders) {
        return jwt -> {
            List<LobProperties.Role> roles = new ArrayList<>();
            Object claim = jwt.getClaims().get(oidc.rolesClaim());
            if (!(claim instanceof Collection<?> values) || values.isEmpty()) {
                throw refused("the token has no roles");
            }
            for (Object value : values) {
                String text = String.valueOf(value);
                if (!text.matches("[A-Za-z]{1,16}")) {                  // ASCII only: no case fold can make ADMIN
                    throw refused("the token has a role the venue does not know");
                }
                try {
                    roles.add(LobProperties.Role.valueOf(text.toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException e) {
                    throw refused("the token has a role the venue does not know");
                }
            }
            long member = member(jwt.getClaims().get(oidc.memberClaim()));
            if (member > 0 && !roles.contains(LobProperties.Role.ADMIN) && !members.contains(member)) {
                throw refused("the token's member is not a member of the venue");      // AC-015
            }
            long trader = trader(jwt.getClaims().get(oidc.traderClaim()));    // 0: the member itself
            if (trader > 0 && (roles.contains(LobProperties.Role.ADMIN) || !roles.contains(LobProperties.Role.MEMBER)
                    || !traders.getOrDefault(member, java.util.Set.of()).contains(trader))) {
                throw refused("the token's trader is not a trader of its member");     // AC-016
            }
            Collection<GrantedAuthority> authorities;
            try {
                authorities = SecurityConfiguration.authorities(jwt.getSubject(), roles, member, trader);
            } catch (IllegalStateException e) {
                throw refused("a MEMBER token needs a member ID");
            }
            return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
        };
    }

    private static long member(Object claim) {
        if (claim == null) {
            return 0;
        }
        return member(claim, "the member claim is not a member ID");
    }

    /** The trader claim: absent or {@code 0} is the member itself, trader 0 (AC-016). */
    private static long trader(Object claim) {
        if (claim == null || "0".equals(String.valueOf(claim))) {
            return 0;
        }
        return member(claim, "the trader claim is not a trader ID");
    }

    /** A positive ID from a claim; its value is never echoed (AC-014). */
    private static long member(Object claim, String refusal) {
        String text = String.valueOf(claim);
        if (!text.matches("[1-9][0-9]{0,17}")) {
            throw refused(refusal);
        }
        return Long.parseLong(text);
    }

    /** A refusal Spring reports as a bad credential, so that it is audited like any other (AC-006). */
    private static InvalidBearerTokenException refused(String why) {
        return new InvalidBearerTokenException(why);
    }

    private static OAuth2Error error(String why) {
        return new OAuth2Error("invalid_token", why, null);
    }
}
