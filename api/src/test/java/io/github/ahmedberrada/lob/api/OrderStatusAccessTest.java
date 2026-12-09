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

/**
 * An order's status is its owner's (AC-017): any other caller, a reader or another member, gets exactly the answer to an
 * unknown order, so that a hidden order's remainder is not public (PW-006).
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class OrderStatusAccessTest {

    private static final String AAPL = "/api/v1/instruments/AAPL";

    @DynamicPropertySource
    static void venue(DynamicPropertyRegistry registry) {
        TemporaryVenue.register(registry);
        registry.add("lob.security.enabled", () -> "true");
        String[][] users = {{"admin", "ADMIN", "0", "0"}, {"alice", "MEMBER", "1", "0"}, {"tom", "MEMBER", "1", "7"},
            {"tina", "MEMBER", "1", "8"}, {"bob", "MEMBER", "2", "0"}, {"reader", "READ", "0", "0"}};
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
        registry.add("lob.members[0].traders[0].id", () -> "7");
        registry.add("lob.members[0].traders[0].name", () -> "desk-7");
        registry.add("lob.members[0].traders[1].id", () -> "8");
        registry.add("lob.members[0].traders[1].name", () -> "desk-8");
        registry.add("lob.members[1].id", () -> "2");
        registry.add("lob.members[1].name", () -> "Beta");
        registry.add("lob.transparency.instruments[0].symbol", () -> "AAPL");
        registry.add("lob.transparency.instruments[0].large-in-scale-order", () -> "50000");
    }

    @Autowired
    MockMvcTester mvc;

    private static String basic(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user + "-pass").getBytes(StandardCharsets.UTF_8));
    }

    private MvcTestResult status(String user, long orderId) {
        return mvc.get().uri(AAPL + "/orders/" + orderId).header(HttpHeaders.AUTHORIZATION, basic(user)).exchange();
    }

    private static String resting(long orderId, long quantity) {
        return "{\"orderId\":%d,\"resting\":true,\"restingQuantity\":%d}".formatted(orderId, quantity);
    }

    private static String unknown(long orderId) {
        return "{\"orderId\":%d,\"resting\":false,\"restingQuantity\":0}".formatted(orderId);
    }

    /** A hidden sell of 300 lots at 185.25, 55,575.00: large in scale. */
    private void hiddenOrder(String user) {
        assertThat(mvc.post().uri(AAPL + "/orders").contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION, basic(user))
                .content("{\"side\":\"SELL\",\"type\":\"LIMIT\",\"price\":\"185.25\",\"quantity\":300,\"hidden\":true}"))
                .hasStatus(HttpStatus.CREATED).bodyJson().isLenientlyEqualTo("{\"orderId\":1}");
    }

    @Test
    @Rulebook({"AC-017", "PW-006"})
    void aHiddenOrdersStatusIsTheMembersAndTheOperatorsOnly() {
        hiddenOrder("alice");
        for (String other : new String[] {"reader", "bob"}) {
            MvcTestResult unknownOrder = status(other, 2);
            assertThat(unknownOrder).hasStatusOk().bodyJson().isStrictlyEqualTo(unknown(2));
            assertThat(status(other, 1)).as("%s: as an unknown order", other)
                    .hasStatus(HttpStatus.valueOf(unknownOrder.getResponse().getStatus()))
                    .bodyJson().isStrictlyEqualTo(unknown(1));
        }
        assertThat(status("alice", 1)).hasStatusOk().bodyJson().isStrictlyEqualTo(resting(1, 300));
        assertThat(status("admin", 1)).hasStatusOk().bodyJson().isStrictlyEqualTo(resting(1, 300));
        assertThat(status("tom", 1)).as("trader 7 sees its own trader's orders only")
                .hasStatusOk().bodyJson().isStrictlyEqualTo(unknown(1));
    }

    @Test
    @Rulebook({"AC-016", "AC-017"})
    void aTraderSeesItsOwnOrdersAndTraderZeroAllItsMembers() {
        hiddenOrder("tom");
        assertThat(status("tom", 1)).hasStatusOk().bodyJson().isStrictlyEqualTo(resting(1, 300));
        assertThat(status("alice", 1)).as("trader 0, the member itself")
                .hasStatusOk().bodyJson().isStrictlyEqualTo(resting(1, 300));
        assertThat(status("tina", 1)).as("another trader of the member")
                .hasStatusOk().bodyJson().isStrictlyEqualTo(unknown(1));
        assertThat(status("bob", 1)).hasStatusOk().bodyJson().isStrictlyEqualTo(unknown(1));
        assertThat(status("admin", 1)).hasStatusOk().bodyJson().isStrictlyEqualTo(resting(1, 300));
        assertThat(mvc.delete().uri(AAPL + "/orders/1").header(HttpHeaders.AUTHORIZATION, basic("tom")))
                .hasStatusOk();
        assertThat(status("tom", 1)).as("cancelled: not resting").hasStatusOk().bodyJson()
                .isStrictlyEqualTo(unknown(1));
    }
}
