package io.github.ahmedberrada.lob.api;

import static io.github.ahmedberrada.lob.fix.Orders.field;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.fix.FixTestClient;
import io.github.ahmedberrada.lob.fix.Orders;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import quickfix.field.ExecType;
import quickfix.field.Side;

/**
 * A FIX session's kill switch over REST (RK-015): the session is logged out and cannot log on until resumed; a trader's
 * session also suspends its trader, whose orders, FIX and REST, are cancelled and refused; the member's own session
 * cancels nothing.
 */
class FixSessionKillSwitchApiTest {

    private static final String SESSIONS = "/api/v1/fix/sessions/";

    @TempDir
    Path directory;

    @Test
    @Rulebook({"RK-015", "RK-012"})
    void aSessionIsLoggedOutAndBlockedAndATradersSessionSuspendsItsTrader() throws Exception {
        int fixPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            fixPort = socket.getLocalPort();
        }
        Path clients = directory.resolve("clients");
        try (ConfigurableApplicationContext venue = new SpringApplicationBuilder(LobEngineApplication.class)
                .run("--server.port=0", "--lob.data-directory=" + directory.resolve("venue"), "--lob.fsync=OS",
                        "--lob.security.enabled=false", "--lob.binary-feed.enabled=false", "--lob.fix.enabled=true",
                        "--lob.fix.port=" + fixPort, "--lob.fix.members=ALPHA,ALPHA_T7",
                        "--lob.members[0].id=1", "--lob.members[0].name=Alpha", "--lob.members[0].fix-comp-ids=ALPHA",
                        "--lob.members[0].traders[0].id=7", "--lob.members[0].traders[0].name=desk-7",
                        "--lob.members[0].traders[0].fix-comp-ids=ALPHA_T7")) {
            MatchingService service = venue.getBean(MatchingService.class);
            FixTestClient desk = new FixTestClient("ALPHA", fixPort, clients).logon();
            FixTestClient trader7 = new FixTestClient("ALPHA_T7", fixPort, clients).logon();
            try {
                trader7.send(Orders.limit("B-1", Side.BUY, "185.00", "5"));
                assertThat(field(trader7.next(), ExecType.FIELD)).isEqualTo("0");
                desk.send(Orders.limit("B-2", Side.BUY, "184.00", "5"));
                assertThat(field(desk.next(), ExecType.FIELD)).isEqualTo("0");
                assertThat(order(venue, "7").statusCode()).as("trader 7 over REST").isEqualTo(201);

                HttpResponse<String> suspended = rest(venue, "PUT", SESSIONS + "ALPHA_T7/suspension");
                assertThat(suspended.statusCode()).isEqualTo(200);
                assertThat(suspended.body()).contains("\"compId\":\"ALPHA_T7\"", "\"memberId\":1", "\"traderId\":7",
                        "\"suspended\":true", "\"cancelledOrders\":2");
                awaitLoggedOut(trader7);
                assertThat(service.book("AAPL", 5).join().bids()).as("the desk's order only").hasSize(1);
                HttpResponse<String> refused = order(venue, "7");
                assertThat(refused.statusCode()).as("its REST orders too").isEqualTo(422);
                assertThat(refused.body()).contains("TRADER_SUSPENDED");
                trader7.close();
                trader7 = new FixTestClient("ALPHA_T7", fixPort, clients);
                assertThat(trader7.tryLogon(1_000)).as("its Logon is refused").isFalse();
                assertThat(order(venue, "0").statusCode()).as("the member itself trades on").isEqualTo(201);

                HttpResponse<String> member = rest(venue, "PUT", SESSIONS + "ALPHA/suspension");
                assertThat(member.body()).contains("\"traderId\":0", "\"suspended\":true", "\"cancelledOrders\":0");
                awaitLoggedOut(desk);
                assertThat(service.book("AAPL", 5).join().bids()).as("the member's session cancels nothing")
                        .hasSize(2);

                assertThat(rest(venue, "PUT", SESSIONS + "RISK/suspension").statusCode()).as("a drop copy")
                        .isEqualTo(404);
                assertThat(rest(venue, "DELETE", SESSIONS + "NOBODY/suspension").statusCode()).isEqualTo(404);

                HttpResponse<String> resumed = rest(venue, "DELETE", SESSIONS + "ALPHA_T7/suspension");
                assertThat(resumed.statusCode()).isEqualTo(200);
                assertThat(resumed.body()).contains("\"suspended\":false");
                assertThat(order(venue, "7").statusCode()).as("the trader resumed").isEqualTo(201);
                trader7.close();
                trader7 = new FixTestClient("ALPHA_T7", fixPort, clients).logon();
                trader7.send(Orders.limit("B-3", Side.BUY, "183.00", "1"));
                assertThat(field(trader7.next(), ExecType.FIELD)).isEqualTo("0");
                assertThat(rest(venue, "DELETE", SESSIONS + "ALPHA/suspension").body())
                        .contains("\"traderId\":0", "\"suspended\":false");
            } finally {
                desk.close();
                trader7.close();
            }
        }
    }

    private static void awaitLoggedOut(FixTestClient client) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (client.isLoggedOn()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("still logged on");
            }
            Thread.sleep(10);
        }
    }

    private static HttpResponse<String> order(ConfigurableApplicationContext venue, String trader) throws Exception {
        return send(venue, "POST", "/api/v1/instruments/AAPL/orders",
                "{\"side\":\"BUY\",\"type\":\"LIMIT\",\"price\":\"10.00\",\"quantity\":1}", trader);
    }

    private static HttpResponse<String> rest(ConfigurableApplicationContext venue, String method, String path)
            throws Exception {
        return send(venue, method, path, null, null);
    }

    private static HttpResponse<String> send(ConfigurableApplicationContext venue, String method, String path,
            String json, String trader) throws Exception {
        int port = ((WebServerApplicationContext) venue).getWebServer().getPort();
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, json == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json));
        if (trader != null) {
            request.header("X-Member-Id", "1").header("X-Trader-Id", trader);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
