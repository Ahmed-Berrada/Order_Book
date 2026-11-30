package io.github.ahmedberrada.lob.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.Rulebook;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** Traders over REST with security on: users bound to a trader, the X-Trader-Id header, limits, the kill switch. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TradersApiTest {

    private static final String AAPL = "/api/v1/instruments/AAPL";
    private static final String TRADER_7 = "/api/v1/members/1/traders/7";

    @DynamicPropertySource
    static void venue(DynamicPropertyRegistry registry) {
        TemporaryVenue.register(registry);
        registry.add("lob.security.enabled", () -> "true");
        String[][] users = {{"admin", "ADMIN", "0", "0"}, {"alice", "MEMBER", "1", "0"}, {"tom", "MEMBER", "1", "7"}};
        BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
        for (int i = 0; i < users.length; i++) {
            int index = i;
            registry.add("lob.security.users[%d].name".formatted(i), () -> users[index][0]);
            registry.add("lob.security.users[%d].password".formatted(i),
                    () -> "{bcrypt}" + encoder.encode(users[index][0] + "-pass"));
            registry.add("lob.security.users[%d].roles[0]".formatted(i), () -> users[index][1]);
            registry.add("lob.security.users[%d].member-id".formatted(i), () -> users[index][2]);
            registry.add("lob.security.users[%d].trader-id".formatted(i), () -> users[index][3]);
        }
        registry.add("lob.instruments[0].symbol", () -> "AAPL");
        registry.add("lob.instruments[0].tick-size", () -> "0.01");
        registry.add("lob.instruments[0].max-order-quantity", () -> "1000000");
        registry.add("lob.instruments[0].max-price", () -> "100000.00");
        registry.add("lob.members[0].id", () -> "1");
        registry.add("lob.members[0].name", () -> "Alpha");
        registry.add("lob.members[0].limits.max-order-quantity", () -> "100");
        registry.add("lob.members[0].traders[0].id", () -> "7");
        registry.add("lob.members[0].traders[0].name", () -> "desk-7");
        registry.add("lob.members[0].traders[0].limits.max-order-quantity", () -> "5");
        registry.add("lob.members[0].traders[1].id", () -> "8");
        registry.add("lob.members[0].traders[1].name", () -> "desk-8");
        registry.add("lob.members[1].id", () -> "2");
        registry.add("lob.members[1].name", () -> "Beta");
    }

    @Autowired
    MockMvcTester mvc;

    private static String basic(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user + "-pass").getBytes(StandardCharsets.UTF_8));
    }

    private MvcTestResult order(String user, String member, String trader, long quantity) {
        var request = mvc.post().uri(AAPL + "/orders").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, basic(user))
                .content("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"10.00\",\"quantity\":%d}".formatted(quantity));
        if (member != null) {
            request = request.header("X-Member-Id", member);
        }
        return (trader == null ? request : request.header("X-Trader-Id", trader)).exchange();
    }

    @Test
    @Rulebook({"AC-016", "RK-009", "RK-010"})
    void aTradersLimitsFromConfigurationApplyToItsOrdersOnly() {
        assertThat(order("tom", null, null, 6)).hasStatus(HttpStatus.UNPROCESSABLE_CONTENT).bodyJson()
                .isLenientlyEqualTo("{\"reason\":\"RISK_ORDER_QUANTITY\"}");
        assertThat(order("tom", null, null, 5)).hasStatus(HttpStatus.CREATED);
        assertThat(order("alice", null, null, 6)).as("the member itself").hasStatus(HttpStatus.CREATED);
        assertThat(order("alice", null, null, 101)).as("the member's limit").hasStatus(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(order("admin", "1", "7", 6)).hasStatus(HttpStatus.UNPROCESSABLE_CONTENT);
        assertThat(order("admin", "1", "8", 6)).as("trader 8 has no limits").hasStatus(HttpStatus.CREATED);
        assertThat(mvc.get().uri(TRADER_7).header(HttpHeaders.AUTHORIZATION, basic("admin"))).hasStatusOk()
                .bodyJson().isLenientlyEqualTo("""
                        {"memberId":1,"traderId":7,"instruments":[{"symbol":"AAPL","suspended":false,
                         "netPosition":0,"maxOrderQuantity":5}]}""");
    }

    @Test
    @Rulebook("AC-016")
    void theTraderHeaderNamesOnlyTheCallersOwnTraderOrAConfiguredOne() {
        assertThat(order("tom", "1", "7", 1)).as("its own trader").hasStatus(HttpStatus.CREATED);
        assertThat(order("tom", null, "8", 1)).as("another trader").hasStatus(HttpStatus.FORBIDDEN);
        assertThat(order("tom", null, "0", 1)).as("its member itself").hasStatus(HttpStatus.FORBIDDEN);
        assertThat(order("alice", null, "7", 1)).as("a trader of its member").hasStatus(HttpStatus.FORBIDDEN);
        assertThat(order("alice", null, "0", 1)).hasStatus(HttpStatus.CREATED);
        assertThat(order("admin", null, "7", 1)).as("a trader without a member").hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(order("admin", "2", "7", 1)).as("trader 7 is member 1's").hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(order("admin", "1", "9", 1)).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(order("admin", "1", "-1", 1)).hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(order("admin", "1", "0", 1)).hasStatus(HttpStatus.CREATED);
    }

    @Test
    @Rulebook({"AC-004", "AC-016", "RK-012"})
    void onlyAnAdminSuspendsAndResumesAConfiguredTrader() {
        assertThat(order("tom", null, null, 1)).hasStatus(HttpStatus.CREATED);
        assertThat(mvc.put().uri(TRADER_7 + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("alice")))
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.put().uri(TRADER_7 + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("tom")))
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.get().uri(TRADER_7).header(HttpHeaders.AUTHORIZATION, basic("tom")))
                .hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.put().uri(TRADER_7 + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("admin")))
                .hasStatusOk().bodyJson().isLenientlyEqualTo("""
                        {"memberId":1,"traderId":7,"suspended":true,"cancelledOrders":1}""");
        assertThat(order("tom", null, null, 1)).hasStatus(HttpStatus.UNPROCESSABLE_CONTENT).bodyJson()
                .isLenientlyEqualTo("{\"reason\":\"TRADER_SUSPENDED\"}");
        assertThat(order("alice", null, null, 1)).as("the member is not suspended").hasStatus(HttpStatus.CREATED);
        assertThat(mvc.put().uri(TRADER_7 + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("admin")))
                .as("already suspended: done").hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"suspended\":true,\"cancelledOrders\":0}");
        assertThat(mvc.get().uri(TRADER_7).header(HttpHeaders.AUTHORIZATION, basic("admin"))).hasStatusOk()
                .bodyJson().isLenientlyEqualTo("{\"instruments\":[{\"suspended\":true}]}");
        assertThat(mvc.delete().uri(TRADER_7 + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("admin")))
                .hasStatusOk().bodyJson().isLenientlyEqualTo("{\"suspended\":false,\"cancelledOrders\":0}");
        assertThat(mvc.delete().uri(TRADER_7 + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("admin")))
                .as("not suspended: done").hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"suspended\":false,\"cancelledOrders\":0}");
        assertThat(order("tom", null, null, 1)).hasStatus(HttpStatus.CREATED);

        for (String unknown : new String[] {"/api/v1/members/1/traders/9", "/api/v1/members/2/traders/7"}) {
            assertThat(mvc.get().uri(unknown).header(HttpHeaders.AUTHORIZATION, basic("admin")))
                    .as(unknown).hasStatus(HttpStatus.NOT_FOUND);
            assertThat(mvc.put().uri(unknown + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("admin")))
                    .hasStatus(HttpStatus.NOT_FOUND);
            assertThat(mvc.delete().uri(unknown + "/suspension").header(HttpHeaders.AUTHORIZATION, basic("admin")))
                    .hasStatus(HttpStatus.NOT_FOUND);
        }
    }

    @Test
    @Rulebook({"RK-009", "AC-004"})
    void anAdminSetsATradersLimits() {
        String limits = "{\"maxOrderQuantity\":0,\"maxOrderNotional\":0,\"priceCollarBps\":0,"
                + "\"maxOpenOrders\":1,\"maxNetPosition\":0}";
        assertThat(mvc.put().uri("/api/v1/members/1/traders/8/limits").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, basic("alice")).content(limits)).hasStatus(HttpStatus.FORBIDDEN);
        assertThat(mvc.put().uri("/api/v1/members/1/traders/8/limits").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, basic("admin")).content(limits)).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"traderId\":8,\"instruments\":[{\"maxOpenOrders\":1}]}");
        assertThat(order("admin", "1", "8", 1)).hasStatus(HttpStatus.CREATED);
        assertThat(order("admin", "1", "8", 1)).hasStatus(HttpStatus.UNPROCESSABLE_CONTENT).bodyJson()
                .isLenientlyEqualTo("{\"reason\":\"RISK_OPEN_ORDERS\"}");
        assertThat(mvc.put().uri("/api/v1/members/1/traders/8/limits").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, basic("admin")).content(limits.replace(":1,", ":-1,")))
                .hasStatus(HttpStatus.BAD_REQUEST);
        assertThat(mvc.put().uri("/api/v1/members/1/traders/9/limits").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, basic("admin")).content(limits)).hasStatus(HttpStatus.NOT_FOUND);
    }

    @Test
    @Rulebook({"RK-013", "MB-007", "AC-016"})
    void aTraderCancelsItsOwnOrdersOnly() {
        assertThat(order("tom", null, null, 1)).hasStatus(HttpStatus.CREATED);              // order 1
        assertThat(order("tom", null, null, 1)).hasStatus(HttpStatus.CREATED);              // order 2
        assertThat(order("alice", null, null, 1)).hasStatus(HttpStatus.CREATED);            // order 3
        assertThat(mvc.delete().uri(AAPL + "/orders/3").header(HttpHeaders.AUTHORIZATION, basic("tom")))
                .as("its member's order").hasStatus(HttpStatus.NOT_FOUND);
        assertThat(mvc.delete().uri(AAPL + "/orders").header(HttpHeaders.AUTHORIZATION, basic("tom")))
                .hasStatusOk().bodyJson().isLenientlyEqualTo("{\"cancelledOrders\":2,\"cancelledOrderIds\":[1,2]}");
        assertThat(order("tom", null, null, 1)).hasStatus(HttpStatus.CREATED);              // order 4
        assertThat(mvc.delete().uri(AAPL + "/orders").header(HttpHeaders.AUTHORIZATION, basic("alice")))
                .as("the member itself cancels all its orders").hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"cancelledOrders\":2,\"cancelledOrderIds\":[3,4]}");
    }
}
