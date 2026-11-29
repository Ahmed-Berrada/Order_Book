package io.github.ahmedberrada.lob.api;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Bearer tokens from an OpenID Connect provider (AC-014): a signed JWT the venue checks (signature, issuer, audience,
 * expiry), whose roles and member become the same authorities a configured user has, so that every rule of access
 * (AC-004, AC-005) applies to it unchanged.
 */
final class BearerTokens {

    /** Signatures accepted: asymmetric only, so that the venue holds no key that could mint a token. */
    static final SignatureAlgorithm[] ALGORITHMS = {SignatureAlgorithm.RS256, SignatureAlgorithm.PS256,
        SignatureAlgorithm.ES256};

    private BearerTokens() {
    }

    /** The decoder: keys from the JWK set (or the issuer's discovery, at the first token), every claim checked. */
    static JwtDecoder decoder(LobProperties.OidcProperties oidc) {
        if (oidc.audience() == null || oidc.audience().isBlank()) {
            throw new IllegalStateException("lob.security.oidc.issuer-uri is set but lob.security.oidc.audience is "
                    + "not: a token issued for another service would be accepted");
        }
        if (oidc.jwkSetUri() == null || oidc.jwkSetUri().isBlank()) {
            // Discovery reaches the provider: done at the first token, so that the venue starts without it.
            return new SupplierJwtDecoder(() -> validated(NimbusJwtDecoder.withIssuerLocation(oidc.issuerUri())
                    .jwsAlgorithms(a -> a.addAll(List.of(ALGORITHMS))).build(), oidc));
        }
        return validated(NimbusJwtDecoder.withJwkSetUri(oidc.jwkSetUri())
                .jwsAlgorithms(a -> a.addAll(List.of(ALGORITHMS))).build(), oidc);
    }

    private static JwtDecoder validated(NimbusJwtDecoder decoder, LobProperties.OidcProperties oidc) {
        decoder.setJwtValidator(validator(oidc));
        return decoder;
    }

    static OAuth2TokenValidator<Jwt> validator(LobProperties.OidcProperties oidc) {
        return new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(oidc.clockSkew()),
                new JwtIssuerValidator(oidc.issuerUri()),
                required(JwtClaimNames.EXP, "a token must expire"),
                required(JwtClaimNames.SUB, "a token must name its subject"),
                jwt -> jwt.getAudience() != null && jwt.getAudience().contains(oidc.audience())
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(error("the token is not for this venue's audience")));
    }

    private static OAuth2TokenValidator<Jwt> required(String claim, String why) {
        return jwt -> jwt.hasClaim(claim) ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(error(why));
    }

    /** From a checked token to the venue's authorities; a token whose roles the venue cannot read is refused. */
    static Converter<Jwt, AbstractAuthenticationToken> converter(LobProperties.OidcProperties oidc) {
        return jwt -> {
            List<LobProperties.Role> roles = new ArrayList<>();
            Object claim = jwt.getClaims().get(oidc.rolesClaim());
            if (!(claim instanceof Collection<?> values) || values.isEmpty()) {
                throw refused("the token has no roles in its " + oidc.rolesClaim() + " claim");
            }
            for (Object value : values) {
                try {
                    roles.add(LobProperties.Role.valueOf(String.valueOf(value).toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException e) {
                    throw refused("the token has a role the venue does not know: " + value);
                }
            }
            long member = member(jwt.getClaims().get(oidc.memberClaim()));
            Collection<GrantedAuthority> authorities;
            try {
                authorities = SecurityConfiguration.authorities(jwt.getSubject(), roles, member);
            } catch (IllegalStateException e) {
                throw refused("a MEMBER token needs a positive member ID in its " + oidc.memberClaim() + " claim");
            }
            return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
        };
    }

    private static long member(Object claim) {
        if (claim == null) {
            return 0;
        }
        String text = String.valueOf(claim);
        if (!text.matches("[1-9]\\d{0,17}")) {
            throw refused("the member claim is not a member ID: " + text);
        }
        return Long.parseLong(text);
    }

    private static OAuth2AuthenticationException refused(String why) {
        return new OAuth2AuthenticationException(error(why));
    }

    private static OAuth2Error error(String why) {
        return new OAuth2Error("invalid_token", why, null);
    }
}
