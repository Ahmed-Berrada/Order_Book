package io.github.ahmedberrada.lob.api;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.github.ahmedberrada.lob.core.Rulebook;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** The REST API with bearer tokens from an OpenID Connect provider, alongside HTTP Basic (AC-014). */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
@Rulebook("AC-014")
class BearerTokenApiTest {

    private static final String ISSUER = "https://idp.example.test/realms/venue";
    private static final String AUDIENCE = "lob-venue";
    private static final String AAPL = "/api/v1/instruments/AAPL";

    private static final RSAKey KEY = generate("venue-idp");
    private static final RSAKey OTHER_KEY = generate("venue-idp");      // same key ID, not the provider's key
    private static final java.util.concurrent.atomic.AtomicInteger FETCHES = new java.util.concurrent.atomic.AtomicInteger();
    private static final HttpServer JWKS = jwks();

    private static RSAKey generate(String id) {
        try {
            return new RSAKeyGenerator(2048).keyID(id).generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static HttpServer jwks() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            byte[] body = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            server.createContext("/keys", exchange -> {
                FETCHES.incrementAndGet();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void stop() {
        JWKS.stop(0);
    }

    @DynamicPropertySource
    static void venue(DynamicPropertyRegistry registry) {
        TemporaryVenue.register(registry);
        registry.add("lob.security.enabled", () -> "true");
        registry.add("lob.security.users[0].name", () -> "admin");
        registry.add("lob.security.users[0].password", () -> "{bcrypt}" + new BCryptPasswordEncoder(4).encode("pw"));
        registry.add("lob.security.users[0].roles[0]", () -> "ADMIN");
        registry.add("lob.security.oidc.issuer-uri", () -> ISSUER);
        registry.add("lob.security.oidc.jwk-set-uri", () -> "http://127.0.0.1:" + JWKS.getAddress().getPort() + "/keys");
        registry.add("lob.security.oidc.audience", () -> AUDIENCE);
        registry.add("lob.instruments[0].symbol", () -> "AAPL");
        registry.add("lob.instruments[0].tick-size", () -> "0.01");
        registry.add("lob.instruments[0].max-order-quantity", () -> "1000000");
        registry.add("lob.instruments[0].max-price", () -> "100000.00");
        registry.add("lob.members[0].id", () -> "1");
        registry.add("lob.members[0].name", () -> "Alpha");
        registry.add("lob.members[0].traders[0].id", () -> "7");
        registry.add("lob.members[0].traders[0].name", () -> "desk-7");
        registry.add("lob.members[1].id", () -> "2");
        registry.add("lob.members[1].name", () -> "Beta");
    }

    @Autowired
    MockMvcTester mvc;

    private static String token(Consumer<JWTClaimsSet.Builder> change) {
        return token(KEY, change);
    }

    private static String token(RSAKey key, Consumer<JWTClaimsSet.Builder> change) {
        return token(key, key.getKeyID(), JOSEObjectType.JWT, change);
    }

    private static String token(RSAKey key, String keyId, JOSEObjectType type, Consumer<JWTClaimsSet.Builder> change) {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).subject("alice")
                .expirationTime(Date.from(Instant.now().plusSeconds(300))).issueTime(new Date())
                .claim("lob_roles", List.of("MEMBER")).claim("lob_member", 1);
        change.accept(claims);
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(keyId)
                    .type(type).build(), claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private MvcTestResult order(String token, String memberHeader) {
        var request = mvc.post().uri(AAPL + "/orders").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .content("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"10.00\",\"quantity\":1}");
        return (memberHeader == null ? request : request.header("X-Member-Id", memberHeader)).exchange();
    }

    @Test
    void aMemberTokenEntersOrdersForItsOwnMemberOnly() {
        assertThat(order(token(c -> { }), null)).hasStatus(HttpStatus.CREATED);
        assertThat(order(token(c -> { }), "1")).as("its own member").hasStatus(HttpStatus.CREATED);
        assertThat(order(token(c -> { }), "2")).as("a member token cannot act for another member (AC-005)")
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(order(token(c -> c.claim("lob_roles", List.of("READ"))), null)).as("a READ token cannot trade")
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/instruments").header(HttpHeaders.AUTHORIZATION,
                "Bearer " + token(c -> c.claim("lob_roles", List.of("read"))))).hasStatus(HttpStatus.OK);
    }

    @Test
    @Rulebook("AC-015")
    void onlyMembersOfTheVenueCanBeActedFor() {
        assertThat(order(token(c -> c.claim("lob_member", 999)), null)).as("a token for no member of the venue")
                .hasStatus(HttpStatus.UNAUTHORIZED);
        String admin = token(c -> c.claim("lob_roles", List.of("ADMIN")).claim("lob_member", null));
        assertThat(order(admin, "999")).as("an admin naming no member of the venue").hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(order(admin, "2")).hasStatus(HttpStatus.CREATED);
        assertThat(order(admin, "0")).as("the operator, explicitly").hasStatus(HttpStatus.CREATED);
    }

    @Test
    @Rulebook({"AC-016", "RK-013"})
    void aTokenNamingATraderActsForThatTraderOfItsMemberOnly() {
        String trader = token(c -> c.claim("lob_trader", 7));
        assertThat(order(token(c -> { }), null)).as("the member itself").hasStatus(HttpStatus.CREATED);
        assertThat(order(trader, null)).hasStatus(HttpStatus.CREATED);
        assertThat(mvc.post().uri(AAPL + "/orders").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + trader).header("X-Trader-Id", "0")
                .content("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"10.00\",\"quantity\":1}"))
                .as("not its member's own orders").hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.delete().uri(AAPL + "/orders").header(HttpHeaders.AUTHORIZATION, "Bearer " + trader))
                .hasStatusOk().bodyJson().isLenientlyEqualTo("{\"cancelledOrders\":1}");

        assertThat(order(token(c -> c.claim("lob_trader", 8)), null)).as("no trader 8 under member 1")
                .hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(order(token(c -> c.claim("lob_member", 2).claim("lob_trader", 7)), null))
                .as("trader 7 is member 1's").hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(order(token(c -> c.claim("lob_trader", "7x")), null)).hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(order(token(c -> c.claim("lob_roles", List.of("ADMIN")).claim("lob_trader", 7)), "1"))
                .as("an admin token acts for no trader").hasStatus(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @Rulebook("AC-016")
    void aTraderClaimOfZeroIsTheMemberItself() {
        for (Object zero : List.of(0, "0")) {
            String member = token(c -> c.claim("lob_trader", zero));
            assertThat(order(member, null)).as("trader 0, %s", zero).hasStatus(HttpStatus.CREATED);
            assertThat(orderFor(member, "0")).as("the header may name trader 0").hasStatus(HttpStatus.CREATED);
            assertThat(orderFor(member, "7")).as("not one of its traders").hasStatus(HttpStatus.FORBIDDEN);
            assertThat(mvc.get().uri("/api/v1/members/1").header(HttpHeaders.AUTHORIZATION,
                    "Bearer " + token(c -> c.claim("lob_roles", List.of("ADMIN")).claim("lob_member", null)
                            .claim("lob_trader", zero)))).as("harmless on an admin token").hasStatus(HttpStatus.OK);
            assertThat(order(token(c -> c.claim("lob_roles", List.of("READ")).claim("lob_member", null)
                    .claim("lob_trader", zero)), null)).as("harmless on a token without a member: it may not trade")
                    .hasStatus(HttpStatus.FORBIDDEN);
        }
        for (Object invalid : List.of(-1, "-1", "00", "-0", " 0", 1.5)) {
            assertThat(order(token(c -> c.claim("lob_trader", invalid)), null)).as("trader claim %s", invalid)
                    .hasStatus(HttpStatus.UNAUTHORIZED);
        }
    }

    private MvcTestResult orderFor(String token, String traderHeader) {
        return mvc.post().uri(AAPL + "/orders").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token).header("X-Trader-Id", traderHeader)
                .content("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"10.00\",\"quantity\":1}").exchange();
    }

    @Test
    void anAdminTokenAndABasicUserStillWork() {
        assertThat(mvc.get().uri("/api/v1/members/1").header(HttpHeaders.AUTHORIZATION,
                "Bearer " + token(c -> c.claim("lob_roles", List.of("ADMIN")).claim("lob_member", null))))
                .hasStatus(HttpStatus.OK);
        assertThat(mvc.get().uri("/api/v1/members/1").header(HttpHeaders.AUTHORIZATION, "Bearer " + token(c -> { })))
                .as("a member token is not the operator").hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri("/api/v1/members/1").header(HttpHeaders.AUTHORIZATION,
                "Basic " + Base64.getEncoder().encodeToString("admin:pw".getBytes(StandardCharsets.UTF_8))))
                .hasStatus(HttpStatus.OK);
    }

    @Test
    void aTokenThatFailsAnyCheckIsRefusedAndNeverLogged(CapturedOutput output) throws Exception {
        List<String> refused = List.of(
                token(c -> c.audience("another-service")),
                token(c -> c.issuer("https://attacker.example.test")),
                token(c -> c.expirationTime(Date.from(Instant.now().minusSeconds(3_600)))),
                token(c -> c.expirationTime(null)),
                token(c -> c.subject(null)),
                token(OTHER_KEY, c -> { }),                                          // not the provider's key
                token(c -> c.claim("lob_roles", null)),
                token(c -> c.claim("lob_roles", List.of("OPERATOR"))),
                token(c -> c.claim("lob_member", null)),                             // MEMBER needs a member
                token(c -> c.claim("lob_member", "01")),
                new PlainJWT(new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).subject("alice")
                        .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                        .claim("lob_roles", List.of("ADMIN")).build()).serialize(),   // alg none
                hmac(),                                                               // a shared-secret signature
                token(KEY, KEY.getKeyID(), new JOSEObjectType("logout+jwt"), c -> { }),  // not an access token
                token(c -> c.claim("cnf", java.util.Map.of("x5t#S256", "bound-to-a-certificate"))),
                token(c -> c.subject("")),
                token(c -> c.claim("lob_roles", List.of("adm\u0131n"))));               // a dotless i: never ADMIN
        for (String token : refused) {
            assertThat(order(token, null)).as(token).hasStatus(HttpStatus.UNAUTHORIZED);
        }
        for (String token : refused) {
            assertThat(output.getAll()).doesNotContain(token);
        }
        MvcTestResult injected = order(token(c -> c.claim("lob_member", "a\",error=\"x")), null);
        assertThat(injected).hasStatus(HttpStatus.UNAUTHORIZED);
        assertThat(String.join(" ", injected.getResponse().getHeaders(HttpHeaders.WWW_AUTHENTICATE)))
                .as("a claim's value is never echoed into the challenge").doesNotContain("error=\"x");
        assertThat(output.getAll()).as("a refused token is audited, without its value")
                .contains("authentication failed for user '(bearer token)'");
    }

    @Test
    void unknownKeyIdsCannotMakeTheVenueFetchTheKeysAgainAndAgain() {
        assertThat(order(token(c -> { }), null)).hasStatus(HttpStatus.CREATED);
        int before = FETCHES.get();
        for (int i = 0; i < 20; i++) {
            assertThat(order(token(OTHER_KEY, "unknown-" + i, JOSEObjectType.JWT, c -> { }), null))
                    .hasStatus(HttpStatus.UNAUTHORIZED);
        }
        assertThat(FETCHES.get() - before).as("at most one fetch in 30 s, whatever the tokens name")
                .isLessThanOrEqualTo(1);
    }

    private static String hmac() throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), new JWTClaimsSet.Builder().issuer(ISSUER)
                .audience(AUDIENCE).subject("alice").expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .claim("lob_roles", List.of("ADMIN")).build());
        jwt.sign(new MACSigner(KEY.toRSAPublicKey().getEncoded()));
        return jwt.serialize();
    }
}
