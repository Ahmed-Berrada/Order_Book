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
import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.ExecType;
import quickfix.field.PartyID;
import quickfix.field.PartyIDSource;
import quickfix.field.PartyRole;
import quickfix.field.Side;
import quickfix.field.Text;
import quickfix.fix44.component.Parties;

/**
 * The venue as configured in {@code lob.members} and {@code lob.fix}: a member's own session names a trader configured
 * under it that has no session of its own (MB-009), whose kill switch over REST reaches that order; and the member's
 * session, configured to cancel on disconnect, cancels all the member's orders when it drops (RK-016).
 */
class FixTradersApiTest {

    @TempDir
    Path directory;

    @Test
    @Rulebook({"MB-009", "RK-016", "RK-012"})
    void aMembersSessionTradesForATraderWithoutASessionAndCancelsOnDisconnect() throws Exception {
        int fixPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            fixPort = socket.getLocalPort();
        }
        try (ConfigurableApplicationContext venue = new SpringApplicationBuilder(LobEngineApplication.class)
                .run("--server.port=0", "--lob.data-directory=" + directory.resolve("venue"), "--lob.fsync=OS",
                        "--lob.security.enabled=false", "--lob.binary-feed.enabled=false", "--lob.fix.enabled=true",
                        "--lob.fix.port=" + fixPort, "--lob.fix.members=ALPHA",
                        "--lob.fix.cancel-on-disconnect.ALPHA.scope=MEMBER",
                        "--lob.fix.cancel-on-disconnect.ALPHA.grace=0s",
                        "--lob.members[0].id=1", "--lob.members[0].name=Alpha", "--lob.members[0].fix-comp-ids=ALPHA",
                        "--lob.members[0].traders[0].id=9", "--lob.members[0].traders[0].name=algo-9")) {
            MatchingService service = venue.getBean(MatchingService.class);
            FixTestClient desk = new FixTestClient("ALPHA", fixPort, directory.resolve("clients")).logon();
            try {
                Message accepted = desk.next(naming(Orders.limit("B-1", Side.BUY, "185.00", "5"), "9"));
                assertThat(field(accepted, ExecType.FIELD)).isEqualTo("0");
                assertThat(accepted.getGroup(1, quickfix.field.NoPartyIDs.FIELD).getString(PartyID.FIELD))
                        .isEqualTo("9");
                assertThat(field(desk.next(naming(Orders.limit("B-2", Side.BUY, "185.00", "5"), "7")), Text.FIELD))
                        .as("not a trader of the member").isEqualTo("UNKNOWN_TRADER");

                assertThat(rest(venue, "PUT", "/api/v1/members/1/traders/9/suspension").statusCode()).isEqualTo(200);
                Message killed = desk.next();
                assertThat(field(killed, ClOrdID.FIELD)).isEqualTo("B-1");
                assertThat(field(killed, Text.FIELD)).isEqualTo("KILL_SWITCH");
                assertThat(field(desk.next(naming(Orders.limit("B-3", Side.BUY, "185.00", "5"), "9")), Text.FIELD))
                        .isEqualTo("TRADER_SUSPENDED");
                assertThat(field(desk.next(Orders.limit("B-4", Side.BUY, "184.00", "5")), ExecType.FIELD))
                        .as("the member itself trades on").isEqualTo("0");
                assertThat(service.book("AAPL", 5).join().bids()).hasSize(1);

                desk.disconnect();
                long deadline = System.nanoTime() + 10_000_000_000L;
                while (!service.book("AAPL", 5).join().bids().isEmpty()) {
                    assertThat(System.nanoTime()).as("cancelled on disconnect").isLessThan(deadline);
                    Thread.sleep(10);
                }
            } finally {
                desk.close();
            }
        }
    }

    private static Message naming(Message order, String trader) {
        Parties.NoPartyIDs party = new Parties.NoPartyIDs();
        party.setString(PartyID.FIELD, trader);
        party.setChar(PartyIDSource.FIELD, PartyIDSource.PROPRIETARY);
        party.setInt(PartyRole.FIELD, PartyRole.EXECUTING_TRADER);
        order.addGroup(party);
        return order;
    }

    private static HttpResponse<String> rest(ConfigurableApplicationContext venue, String method, String path)
            throws Exception {
        int port = ((WebServerApplicationContext) venue).getWebServer().getPort();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
