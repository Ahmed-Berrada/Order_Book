package io.github.ahmedberrada.lob.api;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.DefaultAuthenticationEventPublisher;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Authentication and authorisation of the REST API (docs/rulebook/access-control.md, ADR-0017): HTTP Basic
 * over a stateless chain, users from the configuration, secrets as salted hashes. A venue that enables
 * security but has no usable users does not start (AC-003).
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
class SecurityConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SecurityConfiguration.class);
    /** An algorithm prefix, as the delegating password encoder reads it: {@code {bcrypt}...}. */
    private static final Pattern PREFIXED_HASH = Pattern.compile("^\\{[a-z0-9]+}.+");
    /** The authority that names the member of a user (AC-005). */
    static final String MEMBER_AUTHORITY = "MEMBER:";
    /** The authority that names the trader of its member a user acts for, if not the member itself (AC-016). */
    static final String TRADER_AUTHORITY = "TRADER:";

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /** Refuses to start with a port open beyond loopback in clear (AC-010). */
    @Bean
    TransportSecurity.Checked transportSecurityCheck(LobProperties properties,
            org.springframework.core.env.Environment environment) {
        TransportSecurity.check(properties, environment);
        return TransportSecurity.Checked.PASSED;
    }

    /** Logs failed authentications (AC-006). */
    @Bean
    LoginAudit loginAudit() {
        return new LoginAudit();
    }

    /** Checks secrets for names not locked out, and counts the outcome (AC-009). */
    @Bean
    AuthenticationProvider authenticationProvider(UserDetailsService users, PasswordEncoder encoder,
            LoginThrottle logins, LobProperties properties) {
        DaoAuthenticationProvider secrets = new DaoAuthenticationProvider(users);
        secrets.setPasswordEncoder(encoder);
        return new ThrottledAuthentication(secrets, logins,
                new VerifiedCredentials(properties.security().credentialCache(), System::nanoTime));
    }

    /** Lockouts after repeated failed authentications, REST and FIX (AC-009); none with security disabled. */
    @Bean
    LoginThrottle loginThrottle(LobProperties properties) {
        LobProperties.SecurityProperties security = properties.security();
        return security.enabled()
                ? new LoginThrottle(security.maxFailures(), security.lockout(), Duration.ofSeconds(2),
                        System::nanoTime) : LoginThrottle.NONE;
    }

    @Bean
    UserDetailsService userDetailsService(LobProperties properties) {
        LobProperties.SecurityProperties security = properties.security();
        if (!security.enabled()) {
            return new InMemoryUserDetailsManager();
        }
        if (security.users().isEmpty() && !oidc(properties)) {
            throw new IllegalStateException(
                    "lob.security.enabled is true but no user is configured (lob.security.users); "
                            + "configure users, or disable security explicitly with lob.security.enabled=false");
        }
        List<UserDetails> users = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (LobProperties.UserProperties user : security.users()) {
            if (!names.add(user.name())) {
                throw new IllegalStateException("user configured twice: " + user.name());
            }
            if (!PREFIXED_HASH.matcher(user.password()).matches()) {
                throw new IllegalStateException("the password of " + user.name()
                        + " is not a hash with an algorithm prefix such as {bcrypt}; plain text is refused");
            }
            boolean admin = user.roles().contains(LobProperties.Role.ADMIN);
            if (!admin && user.roles().contains(LobProperties.Role.MEMBER)
                    && user.memberId() > 0 && !properties.memberIds().contains(user.memberId())) {
                throw new IllegalStateException("the member user " + user.name() + " acts for member "
                        + user.memberId() + ", which is not in lob.members (AC-015)");
            }
            if (user.traderId() > 0 && (admin || !user.roles().contains(LobProperties.Role.MEMBER))) {
                throw new IllegalStateException("the user " + user.name() + " names a trader-id but is not a "
                        + "MEMBER user: only a member's user acts for one of its traders (AC-016)");
            }
            if (!properties.hasTrader(user.memberId(), user.traderId())) {
                throw new IllegalStateException("the member user " + user.name() + " acts for trader "
                        + user.traderId() + ", which is not a trader of member " + user.memberId()
                        + " in lob.members (AC-016)");
            }
            users.add(org.springframework.security.core.userdetails.User.withUsername(user.name())
                    .password(user.password())
                    .authorities(authorities(user.name(), user.roles(), user.memberId(), user.traderId())).build());
        }
        return new InMemoryUserDetailsManager(users);
    }

    /** Whether bearer tokens from an OpenID Connect provider are accepted (AC-014). */
    static boolean oidc(LobProperties properties) {
        return properties.security().oidc() != null && properties.security().oidc().enabled();
    }

    /**
     * A higher role includes the lower ones; a member user, or token, also carries the member it acts for. The same
     * for a configured user and a bearer token (AC-014).
     */
    static List<org.springframework.security.core.GrantedAuthority> authorities(String name,
            List<LobProperties.Role> roles, long memberId) {
        return authorities(name, roles, memberId, 0);
    }

    /** Like {@link #authorities(String, List, long)}, for a trader of the member other than 0 (AC-016). */
    static List<org.springframework.security.core.GrantedAuthority> authorities(String name,
            List<LobProperties.Role> roles, long memberId, long traderId) {
        Set<String> names = new LinkedHashSet<>();
        for (LobProperties.Role role : roles) {
            switch (role) {
                case ADMIN -> {
                    names.add("ROLE_ADMIN");
                    names.add("ROLE_MEMBER");
                    names.add("ROLE_READ");
                }
                case MEMBER -> {
                    names.add("ROLE_MEMBER");
                    names.add("ROLE_READ");
                }
                case READ -> names.add("ROLE_READ");
            }
        }
        if (names.contains("ROLE_MEMBER") && !names.contains("ROLE_ADMIN")) {
            if (memberId <= 0) {
                throw new IllegalStateException("the member user " + name + " needs a member ID (member-id)");
            }
            names.add(MEMBER_AUTHORITY + memberId);
            if (traderId > 0) {
                names.add(TRADER_AUTHORITY + traderId);
            }
        }
        return AuthorityUtils.createAuthorityList(names.toArray(String[]::new));
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, LobProperties properties,
            org.springframework.context.ApplicationEventPublisher events) throws Exception {
        // A browser that has answered a Basic challenge resends the credentials on its own, so a page on
        // another site could make it act for the user. The CSRF filter therefore applies to every write a
        // browser marks as cross-site, and to form bodies; such a request cannot carry a token (none is ever
        // stored or handed out, so no session is created either) and is refused. Machine clients send no
        // Fetch Metadata and a JSON body, and are not affected (AC-008, ADR-0017 §2).
        http.csrf(c -> c.requireCsrfProtectionMatcher(CrossSiteWrites.MATCHER)
                        .csrfTokenRepository(CrossSiteWrites.NO_TOKENS))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
        if (!properties.security().enabled()) {
            LOG.warn("lob.security.enabled is false: every caller who reaches this port is trusted as the operator");
            return http.authorizeHttpRequests(a -> a.anyRequest().permitAll()).build();
        }
        if (!properties.security().users().isEmpty()) {
            http.httpBasic(b -> b.authenticationEntryPoint(ThrottledAuthentication.ENTRY_POINT));
        }
        if (oidc(properties)) {                                            // AC-014
            LobProperties.OidcProperties oidc = properties.security().oidc();
            // Its own manager: a refused token is audited once (AC-006), never handed on to the Basic provider.
            JwtAuthenticationProvider tokens = new JwtAuthenticationProvider(BearerTokens.decoder(oidc));
            tokens.setJwtAuthenticationConverter(BearerTokens.converter(oidc, properties.memberIds(),
                    properties.traderIds()));
            ProviderManager manager = new ProviderManager(tokens);
            manager.setAuthenticationEventPublisher(new DefaultAuthenticationEventPublisher(events));
            http.oauth2ResourceServer(o -> o.jwt(j -> j.authenticationManager(manager)));
        }
        return http.authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers(HttpMethod.PUT, "/api/v1/instruments/*/phase").hasRole("ADMIN")
                        .requestMatchers("/api/v1/members/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/fix/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1/instruments/*/orders").hasRole("MEMBER")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/instruments/*/orders/*").hasRole("MEMBER")
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/instruments/*/orders/*").hasRole("MEMBER")
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/instruments/*/orders").hasRole("MEMBER")
                        // an order's status is answered for its owner only, as unknown to others (AC-017)
                        .requestMatchers(HttpMethod.GET, "/**").hasRole("READ")
                        .anyRequest().denyAll())
                .build();
    }
}
