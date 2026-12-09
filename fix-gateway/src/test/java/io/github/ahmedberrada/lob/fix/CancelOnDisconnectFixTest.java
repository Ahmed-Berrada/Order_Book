package io.github.ahmedberrada.lob.fix;

import static io.github.ahmedberrada.lob.fix.Orders.field;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.fix.FixGatewayConfig.CancelOnDisconnect;
import io.github.ahmedberrada.lob.fix.FixGatewayConfig.CancelOnDisconnect.Scope;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import quickfix.ConfigError;
import quickfix.Message;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.field.ClOrdID;
import quickfix.field.EncryptMethod;
import quickfix.field.ExecType;
import quickfix.field.HeartBtInt;
import quickfix.field.MsgSeqNum;
import quickfix.field.SenderCompID;
import quickfix.field.SendingTime;
import quickfix.field.Side;
import quickfix.field.TargetCompID;
import quickfix.field.Text;
import quickfix.fix44.Logon;

/**
 * Cancel on disconnect (RK-016): a session configured for it that disconnects, by a Logout, a dropped connection or a
 * heartbeat timeout, and does not log on again within its grace period has its party's orders cancelled, in every
 * instrument. The grace periods are timed by a scheduler the test moves.
 */
class CancelOnDisconnectFixTest {

    private static final long ALPHA = 1;
    private static final long BETA = 2;
    private static final InstrumentConfig MSFT =
            new InstrumentConfig("MSFT", new BigDecimal("0.01"), 1_000, new BigDecimal("10000.00"));
    private static final Duration GRACE = Duration.ofSeconds(5);

    @TempDir
    Path directory;

    private final ManualScheduler scheduler = new ManualScheduler();
    private MatchingService service;
    private FixGateway gateway;
    private final List<FixTestClient> clients = new ArrayList<>();
    private int port;

    @BeforeEach
    void start() throws Exception {
        port = FixVenue.freePort();
        service = MatchingService.start(directory.resolve("journals"), List.of(FixVenue.AAPL, MSFT),
                new JournalOptions(FsyncPolicy.OS, 0), TimeSource.system(), 1_000);
        gateway = FixGateway.start(service, config(Map.of(
                "ALPHA", new CancelOnDisconnect(Scope.MEMBER, Duration.ZERO),
                "ALPHA_T7", new CancelOnDisconnect(Scope.TRADER, GRACE),
                "RAW", new CancelOnDisconnect(Scope.TRADER, Duration.ZERO))), LogonAuthenticator.ALLOW_ALL, null,
                scheduler);
    }

    private FixGatewayConfig config(Map<String, CancelOnDisconnect> cancelOnDisconnect) {
        return new FixGatewayConfig("127.0.0.1", port, "LOB", List.of("ALPHA", "ALPHA_T7", "ALPHA_T8", "RAW", "BETA"),
                List.of(), directory.resolve("fix-store"), SelfTradeMode.CANCEL_NEWEST,
                Map.of("ALPHA", ALPHA, "ALPHA_T7", ALPHA, "ALPHA_T8", ALPHA, "RAW", ALPHA, "BETA", BETA),
                Map.of("ALPHA_T7", 7L, "ALPHA_T8", 8L, "RAW", 9L)).withCancelOnDisconnect(cancelOnDisconnect);
    }

    @AfterEach
    void stop() throws Exception {
        clients.forEach(FixTestClient::close);
        gateway.close();
        service.close();
    }

    private FixTestClient logon(String compId) throws Exception {
        FixTestClient client = new FixTestClient(compId, port, directory.resolve("clients")).logon();
        clients.add(client);
        return client;
    }

    /** Enters a resting buy, in AAPL or MSFT, and waits for its acknowledgement. */
    private static void bid(FixTestClient client, String clOrdId, String symbol, String price) throws Exception {
        Message order = Orders.order(clOrdId, symbol, Side.BUY, quickfix.field.OrdType.LIMIT, "5");
        order.setDecimal(quickfix.field.Price.FIELD, new BigDecimal(price));
        client.send(order);
        assertThat(field(client.next(), ExecType.FIELD)).isEqualTo("0");
    }

    private int bids(String symbol) {
        return service.book(symbol, 10).join().bids().size();
    }

    private static void await(BooleanSupplier condition, String what) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out: " + what);
            }
            Thread.sleep(10);
        }
    }

    @Test
    @Rulebook({"RK-016", "RK-013"})
    void aTradersSessionThatStaysDisconnectedHasItsTradersOrdersCancelledInEveryInstrumentOnceItsGraceEnds()
            throws Exception {
        FixTestClient trader7 = logon("ALPHA_T7");
        FixTestClient trader8 = logon("ALPHA_T8");
        FixTestClient desk = logon("ALPHA");
        bid(trader7, "B-1", "AAPL", "185.00");
        bid(trader7, "B-2", "MSFT", "400.00");
        bid(trader8, "B-3", "AAPL", "184.00");
        bid(desk, "B-4", "MSFT", "399.00");

        trader7.disconnect();
        await(() -> gateway.isCancelOnDisconnectPending("ALPHA_T7"), "the cancel to be armed");
        scheduler.advance(GRACE.minusMillis(1));
        assertThat(bids("AAPL") + bids("MSFT")).as("nothing within the grace period").isEqualTo(4);

        scheduler.advance(Duration.ofMillis(1));
        await(() -> bids("AAPL") == 1 && bids("MSFT") == 1, "trader 7's orders to be cancelled");
        assertThat(gateway.isCancelOnDisconnectPending("ALPHA_T7")).isFalse();
        trader8.expectNothing(Duration.ofMillis(200));

        FixTestClient back = logon("ALPHA_T7");
        List<String> cancelled = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Message report = back.next();                      // stored while it was away, resent at its logon
            assertThat(field(report, ExecType.FIELD)).isEqualTo("4");
            assertThat(field(report, Text.FIELD)).isEqualTo("CANCEL_ON_DISCONNECT");
            cancelled.add(field(report, ClOrdID.FIELD));
        }
        assertThat(cancelled).containsExactlyInAnyOrder("B-1", "B-2");
    }

    @Test
    @Rulebook("RK-016")
    void aSessionThatLogsOnAgainWithinItsGracePeriodKeepsItsOrders() throws Exception {
        FixTestClient trader7 = logon("ALPHA_T7");
        bid(trader7, "B-1", "AAPL", "185.00");

        trader7.disconnect();
        await(() -> gateway.isCancelOnDisconnectPending("ALPHA_T7"), "the cancel to be armed");
        scheduler.advance(Duration.ofSeconds(4));
        FixTestClient back = logon("ALPHA_T7");
        assertThat(gateway.isCancelOnDisconnectPending("ALPHA_T7")).isFalse();
        assertThat(scheduler.scheduled()).as("its timer is cancelled").isZero();

        scheduler.advance(Duration.ofMinutes(1));
        assertThat(bids("AAPL")).isEqualTo(1);
        back.send(Orders.limit("B-2", Side.BUY, "184.00", "1"));
        assertThat(field(back.next(), ClOrdID.FIELD)).as("no cancel report before it").isEqualTo("B-2");

        back.disconnect();
        await(() -> gateway.isCancelOnDisconnectPending("ALPHA_T7"), "armed again by the next disconnection");
        scheduler.advance(GRACE);
        await(() -> bids("AAPL") == 0, "both orders to be cancelled");
    }

    @Test
    @Rulebook("RK-016")
    void aSessionNotConfiguredForItKeepsItsOrdersWhenItDisconnects() throws Exception {
        FixTestClient trader8 = logon("ALPHA_T8");
        FixTestClient beta = logon("BETA");
        bid(trader8, "B-1", "AAPL", "185.00");
        bid(beta, "B-2", "AAPL", "184.00");

        trader8.disconnect();
        beta.disconnect();
        Thread.sleep(200);
        assertThat(gateway.isCancelOnDisconnectPending("ALPHA_T8")).isFalse();
        scheduler.advance(Duration.ofHours(1));
        assertThat(scheduler.scheduled()).isZero();
        assertThat(bids("AAPL")).isEqualTo(2);
    }

    @Test
    @Rulebook({"RK-016", "RK-006"})
    void theMembersOwnSessionCancelsAllItsMembersOrdersAtOnceWithAGraceOfZero() throws Exception {
        FixTestClient desk = logon("ALPHA");
        FixTestClient trader8 = logon("ALPHA_T8");
        FixTestClient beta = logon("BETA");
        bid(desk, "B-1", "AAPL", "185.00");
        bid(trader8, "B-2", "MSFT", "400.00");
        bid(beta, "B-3", "AAPL", "184.00");
        service.submit("AAPL", new LimitOrder(io.github.ahmedberrada.lob.core.Side.BUY, 18_300, 5), ALPHA, 7, null)
                .join();                                           // trader 7 over REST, say

        desk.disconnect();
        await(() -> bids("AAPL") == 1 && bids("MSFT") == 0, "all of the member's orders to be cancelled");
        assertThat(service.book("AAPL", 10).join().bids().getFirst().priceTicks()).as("another member's stays")
                .isEqualTo(18_400);
        assertThat(scheduler.scheduled()).as("no timer for a grace of zero").isZero();
        Message report = trader8.next();
        assertThat(field(report, ClOrdID.FIELD)).isEqualTo("B-2");
        assertThat(field(report, Text.FIELD)).as("to the order's own session").isEqualTo("CANCEL_ON_DISCONNECT");
    }

    @Test
    @Rulebook({"RK-016", "RK-015"})
    void aSessionLoggedOutByItsKillSwitchOrByTheVenueStoppingCancelsNothing() throws Exception {
        FixTestClient desk = logon("ALPHA");
        FixTestClient trader7 = logon("ALPHA_T7");
        bid(desk, "B-1", "AAPL", "185.00");
        bid(trader7, "B-2", "AAPL", "184.00");

        gateway.suspend("ALPHA");
        await(() -> !desk.isLoggedOn(), "the member's session to be logged out");
        Thread.sleep(200);
        assertThat(bids("AAPL")).as("RK-015: the member's own session cancels nothing").isEqualTo(2);

        gateway.close();
        assertThat(gateway.isCancelOnDisconnectPending("ALPHA_T7")).isFalse();
        scheduler.advance(Duration.ofHours(1));
        Thread.sleep(200);
        assertThat(bids("AAPL")).as("orders outlive a restart of the venue").isEqualTo(2);
    }

    @Test
    @Rulebook({"RK-016", "RK-015"})
    void aSessionResumedBeforeItsKillSwitchLogoutCompletesCancelsNothingButItsNextDisconnectionDoes()
            throws Exception {
        restingOrderOfTrader9();
        try (Socket socket = rawLogon(30, 1)) {                    // never answers the venue's Logout
            gateway.suspend("RAW");
            awaitReceived(socket, "\u000135=5\u0001");
            gateway.resume("RAW");                                 // the operator undoes the kill switch at once
        }                                                          // and only now is the logout complete
        await(() -> !Session.lookupSession(new SessionID(FixGateway.BEGIN_STRING, "LOB", "RAW")).isLoggedOn(),
                "the session to be logged out");
        Thread.sleep(200);
        assertThat(bids("AAPL")).as("RK-015: the venue's logout is no disconnection").isEqualTo(1);

        try (Socket socket = rawLogon(30, 2)) {
            assertThat(bids("AAPL")).isEqualTo(1);
        }                                                          // a genuine disconnection, once back
        await(() -> bids("AAPL") == 0, "trader 9's order to be cancelled");
    }

    @Test
    @Rulebook("RK-016")
    void aConnectionDroppedWithoutALogoutCancelsToo() throws Exception {
        restingOrderOfTrader9();
        try (Socket socket = rawLogon(30)) {
            assertThat(bids("AAPL")).isEqualTo(1);
        }                                                          // the connection drops: no Logout is sent
        await(() -> bids("AAPL") == 0, "trader 9's order to be cancelled");
    }

    @Test
    @Rulebook("RK-016")
    void aSessionThatStopsHeartbeatingIsDisconnectedAndCancels() throws Exception {
        restingOrderOfTrader9();
        try (Socket socket = rawLogon(1)) {                        // then silent: no heartbeat, no test request answer
            await(() -> bids("AAPL") == 0, "the heartbeat timeout to cancel trader 9's order");
        }
    }

    @Test
    @Rulebook("RK-016")
    void theVenuesOwnSchedulerTimesTheGracePeriod() throws Exception {
        gateway.close();
        service.close();                                           // its listener would be the old gateway's
        port = FixVenue.freePort();
        service = MatchingService.start(directory.resolve("journals-2"), List.of(FixVenue.AAPL),
                new JournalOptions(FsyncPolicy.OS, 0), TimeSource.system(), 1_000);
        gateway = FixGateway.start(service, config(Map.of(
                "ALPHA_T7", new CancelOnDisconnect(Scope.TRADER, Duration.ofMillis(50)))));
        FixTestClient trader7 = logon("ALPHA_T7");
        bid(trader7, "B-1", "AAPL", "185.00");
        trader7.disconnect();
        await(() -> bids("AAPL") == 0, "the order to be cancelled 50 ms after the disconnection");
    }

    @Test
    void aGatewayThatCannotStartLeavesNoTimerThreadBehind() throws Exception {
        gateway.close();
        try (ServerSocket taken = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            port = taken.getLocalPort();                           // the port is in use: the acceptor cannot bind
            assertThatThrownBy(() -> FixGateway.start(service, config(Map.of(
                    "ALPHA_T7", new CancelOnDisconnect(Scope.TRADER, GRACE)))))
                    .isInstanceOfAny(ConfigError.class, RuntimeException.class);
        }
        assertThat(Thread.getAllStackTraces().keySet()).noneMatch(
                thread -> thread.getName().equals("lob-fix-cancel-on-disconnect") && thread.isAlive());
        port = FixVenue.freePort();
        gateway = FixGateway.start(service, config(Map.of(
                "ALPHA_T7", new CancelOnDisconnect(Scope.TRADER, Duration.ofMillis(50)))));
        FixTestClient trader7 = logon("ALPHA_T7");                 // and the venue starts as usual afterwards
        bid(trader7, "B-1", "AAPL", "185.00");
        trader7.disconnect();
        await(() -> bids("AAPL") == 0, "the order to be cancelled 50 ms after the disconnection");
    }

    @Test
    @Rulebook("RK-016")
    void theScopeMustBeTheSessionsOwnAndTheGraceNotNegative() {
        assertThatIllegalArgumentException().as("a trader's session cannot cancel its member's orders")
                .isThrownBy(() -> config(Map.of("ALPHA_T7", new CancelOnDisconnect(Scope.MEMBER, GRACE))))
                .withMessageContaining("its scope is TRADER");
        assertThatIllegalArgumentException().as("nor the member's own session only a trader's")
                .isThrownBy(() -> config(Map.of("ALPHA", new CancelOnDisconnect(Scope.TRADER, GRACE))))
                .withMessageContaining("its scope is MEMBER");
        assertThatIllegalArgumentException().as("a session the gateway does not serve")
                .isThrownBy(() -> config(Map.of("NOBODY", new CancelOnDisconnect(Scope.MEMBER, GRACE))))
                .withMessageContaining("not a member session");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new CancelOnDisconnect(Scope.TRADER, Duration.ofSeconds(-1)))
                .withMessageContaining("negative");
        assertThat(config(Map.of()).cancelOnDisconnect()).isEmpty();
        assertThat(new FixGatewayConfig("127.0.0.1", 9_000, "LOB", List.of("A"), List.of(), directory,
                SelfTradeMode.CANCEL_NEWEST, Map.of(), Map.of()).cancelOnDisconnect()).as("off by default").isEmpty();
    }

    private void restingOrderOfTrader9() {
        service.submit("AAPL", new LimitOrder(io.github.ahmedberrada.lob.core.Side.BUY, 18_500, 5), ALPHA, 9, null)
                .join();
    }

    /** Logs RAW on over a bare socket, as an engine that may then go silent or drop the connection. */
    private Socket rawLogon(int heartbeatSeconds) throws IOException, InterruptedException {
        return rawLogon(heartbeatSeconds, 1);
    }

    private Socket rawLogon(int heartbeatSeconds, int seqNum) throws IOException, InterruptedException {
        Logon logon = new Logon(new EncryptMethod(EncryptMethod.NONE_OTHER), new HeartBtInt(heartbeatSeconds));
        logon.getHeader().setString(SenderCompID.FIELD, "RAW");
        logon.getHeader().setString(TargetCompID.FIELD, "LOB");
        logon.getHeader().setInt(MsgSeqNum.FIELD, seqNum);
        logon.getHeader().setUtcTimeStamp(SendingTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        Socket socket = new Socket("127.0.0.1", port);
        socket.getOutputStream().write(logon.toString().getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        socket.setSoTimeout(5_000);
        awaitReceived(socket, "\u000135=A\u0001");
        return socket;
    }

    /** Reads from a bare socket until the venue has sent {@code expected}. */
    private static void awaitReceived(Socket socket, String expected) throws IOException {
        InputStream in = socket.getInputStream();
        StringBuilder received = new StringBuilder();
        while (!received.toString().contains(expected)) {
            int b = in.read();
            if (b < 0) {
                throw new AssertionError("the venue closed the connection: " + received);
            }
            received.append((char) b);
        }
    }
}
