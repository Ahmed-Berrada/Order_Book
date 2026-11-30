package io.github.ahmedberrada.lob.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.ResumeTrader;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SuspendTrader;
import io.github.ahmedberrada.lob.core.TraderResumed;
import io.github.ahmedberrada.lob.core.TraderSuspended;
import io.github.ahmedberrada.lob.service.MatchingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;

/** The trader kill switch over REST across two instruments: it converges whatever state each instrument is in. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class TraderKillSwitchApiTest {

    private static final String TRADER_7 = "/api/v1/members/1/traders/7";

    @DynamicPropertySource
    static void venue(DynamicPropertyRegistry registry) {
        TemporaryVenue.register(registry);
        String[] symbols = {"AAPL", "MSFT"};
        for (int i = 0; i < symbols.length; i++) {
            String symbol = symbols[i];
            registry.add("lob.instruments[%d].symbol".formatted(i), () -> symbol);
            registry.add("lob.instruments[%d].tick-size".formatted(i), () -> "0.01");
            registry.add("lob.instruments[%d].max-order-quantity".formatted(i), () -> "1000000");
            registry.add("lob.instruments[%d].max-price".formatted(i), () -> "100000.00");
        }
        registry.add("lob.members[0].id", () -> "1");
        registry.add("lob.members[0].name", () -> "Alpha");
        registry.add("lob.members[0].traders[0].id", () -> "7");
        registry.add("lob.members[0].traders[0].name", () -> "desk-7");
    }

    @Autowired
    MockMvcTester mvc;

    @Autowired
    MatchingService service;

    private MvcTestResult order(String symbol) {
        return mvc.post().uri("/api/v1/instruments/" + symbol + "/orders").contentType(MediaType.APPLICATION_JSON)
                .header("X-Member-Id", "1").header("X-Trader-Id", "7")
                .content("{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"10.00\",\"quantity\":1}").exchange();
    }

    @Test
    @Rulebook("RK-012")
    void anInstrumentAlreadyInTheRequestedStateCountsAsDone() {
        assertThat(order("AAPL")).hasStatus(HttpStatus.CREATED);
        assertThat(order("MSFT")).hasStatus(HttpStatus.CREATED);
        assertThat(order("MSFT")).hasStatus(HttpStatus.CREATED);
        assertThat(service.submit("AAPL", new SuspendTrader(1, 7)).join().events().getFirst())
                .as("suspended in one instrument only, as by a request that failed half-way")
                .isInstanceOf(TraderSuspended.class);

        assertThat(mvc.put().uri(TRADER_7 + "/suspension")).hasStatusOk().bodyJson().isLenientlyEqualTo("""
                {"memberId":1,"traderId":7,"suspended":true,"cancelledOrders":2}""");
        assertThat(mvc.get().uri(TRADER_7)).hasStatusOk().bodyJson().isLenientlyEqualTo("""
                {"instruments":[{"symbol":"AAPL","suspended":true},{"symbol":"MSFT","suspended":true}]}""");
        assertThat(mvc.put().uri(TRADER_7 + "/suspension")).as("suspended everywhere already").hasStatusOk()
                .bodyJson().isLenientlyEqualTo("{\"suspended\":true,\"cancelledOrders\":0}");

        assertThat(service.submit("MSFT", new ResumeTrader(1, 7)).join().events().getFirst())
                .isInstanceOf(TraderResumed.class);
        assertThat(mvc.delete().uri(TRADER_7 + "/suspension")).hasStatusOk().bodyJson()
                .isLenientlyEqualTo("{\"suspended\":false,\"cancelledOrders\":0}");
        assertThat(mvc.get().uri(TRADER_7)).hasStatusOk().bodyJson().isLenientlyEqualTo("""
                {"instruments":[{"symbol":"AAPL","suspended":false},{"symbol":"MSFT","suspended":false}]}""");
        assertThat(mvc.delete().uri(TRADER_7 + "/suspension")).as("resumed everywhere already").hasStatusOk();
        assertThat(order("AAPL")).hasStatus(HttpStatus.CREATED);
    }
}
