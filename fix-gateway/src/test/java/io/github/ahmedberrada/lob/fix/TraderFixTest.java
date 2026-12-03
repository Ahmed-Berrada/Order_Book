package io.github.ahmedberrada.lob.fix;

import static io.github.ahmedberrada.lob.fix.Orders.field;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.core.SuspendTrader;
import io.github.ahmedberrada.lob.core.TraderSuspended;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.ExecType;
import quickfix.field.MassCancelRequestType;
import quickfix.field.OrdRejReason;
import quickfix.field.Side;
import quickfix.field.Text;
import quickfix.field.TotalAffectedOrders;

/**
 * Traders over FIX: a session acts for a trader of its configured member (MB-005), and every session of a member
 * shares the member's self-trade group (SP-001).
 */
class TraderFixTest {

    private static final long ALPHA = 1;
    private static final long BETA = 2;

    @TempDir
    Path directory;

    private MatchingService service;
    private FixGateway gateway;
    private FixTestClient desk;
    private FixTestClient trader7;
    private FixTestClient trader8;
    private FixTestClient beta;
    private int port;

    @BeforeEach
    void connect() throws Exception {
        port = FixVenue.freePort();
        service = MatchingService.start(directory.resolve("journals"), List.of(FixVenue.AAPL),
                new JournalOptions(FsyncPolicy.OS, 0), TimeSource.system(), 1_000);
        gateway = FixGateway.start(service, new FixGatewayConfig("127.0.0.1", port, "LOB",
                List.of("ALPHA", "ALPHA_T7", "ALPHA_T8", "BETA"), List.of(), directory.resolve("fix-store"),
                SelfTradeMode.CANCEL_NEWEST, Map.of("ALPHA", ALPHA, "ALPHA_T7", ALPHA, "ALPHA_T8", ALPHA, "BETA", BETA),
                Map.of("ALPHA_T7", 7L, "ALPHA_T8", 8L)));
        desk = new FixTestClient("ALPHA", port, directory).logon();
        trader7 = new FixTestClient("ALPHA_T7", port, directory).logon();
        trader8 = new FixTestClient("ALPHA_T8", port, directory).logon();
        beta = new FixTestClient("BETA", port, directory).logon();
    }

    @AfterEach
    void disconnect() throws Exception {
        desk.close();
        trader7.close();
        trader8.close();
        beta.close();
        gateway.close();
        service.close();
    }

    @Test
    @Rulebook({"SP-001", "SP-002", "MB-005"})
    void twoSessionsOfOneMemberNeverTradeWithEachOtherButAnotherMemberDoes() throws Exception {
        trader7.send(Orders.limit("S-1", Side.SELL, "185.25", "5"));
        assertThat(field(trader7.next(), ExecType.FIELD)).isEqualTo("0");

        trader8.send(Orders.limit("B-1", Side.BUY, "185.25", "3"));
        assertThat(field(trader8.next(), ExecType.FIELD)).isEqualTo("0");
        Message cancelled = trader8.next();
        assertThat(field(cancelled, ExecType.FIELD)).isEqualTo("4");
        assertThat(field(cancelled, Text.FIELD)).isEqualTo("SELF_TRADE_PREVENTION");
        desk.send(Orders.limit("B-2", Side.BUY, "185.25", "1"));
        desk.next();
        assertThat(field(desk.next(), Text.FIELD)).as("the member itself too").isEqualTo("SELF_TRADE_PREVENTION");
        assertThat(service.restingQuantity("AAPL", 1).join()).isEqualTo(5);

        beta.send(Orders.limit("B-3", Side.BUY, "185.25", "2"));
        beta.next();
        assertThat(field(beta.next(), ExecType.FIELD)).isEqualTo("F");
        assertThat(field(trader7.next(), ExecType.FIELD)).as("the maker's fill, to its own session").isEqualTo("F");
    }

    @Test
    @Rulebook({"RK-013", "MB-005"})
    void aMassCancelFromATraderSessionCancelsThatTradersOrdersOnly() throws Exception {
        trader7.send(Orders.limit("B-1", Side.BUY, "185.00", "5"));
        trader7.next();
        trader8.send(Orders.limit("B-2", Side.BUY, "184.00", "5"));
        trader8.next();
        desk.send(Orders.limit("B-3", Side.BUY, "183.00", "5"));
        desk.next();

        trader7.send(MemberRiskFixTest.massCancel("M-1", MassCancelRequestType.CANCEL_ALL_ORDERS, null, null));
        assertThat(field(trader7.next(), ClOrdID.FIELD)).isEqualTo("B-1");
        assertThat(field(trader7.next(), TotalAffectedOrders.FIELD)).isEqualTo("1");
        assertThat(service.book("AAPL", 5).join().bids()).hasSize(2);

        desk.send(MemberRiskFixTest.massCancel("M-2", MassCancelRequestType.CANCEL_ALL_ORDERS, null, null));
        assertThat(field(trader8.next(), ClOrdID.FIELD)).as("trader 0 cancels the member's").isEqualTo("B-2");
        assertThat(field(desk.next(), ClOrdID.FIELD)).isEqualTo("B-3");
        assertThat(field(desk.next(), TotalAffectedOrders.FIELD)).isEqualTo("2");
        assertThat(service.book("AAPL", 5).join().bids()).isEmpty();
    }

    @Test
    @Rulebook({"RK-012", "RK-010"})
    void aSuspendedTradersSessionIsRejectedWithTraderSuspendedAndItsMemberIsNot() throws Exception {
        trader7.send(Orders.limit("B-1", Side.BUY, "185.00", "5"));
        trader7.next();

        assertThat(service.submit("AAPL", new SuspendTrader(ALPHA, 7)).join().events().getFirst())
                .isInstanceOf(TraderSuspended.class);
        Message cancelled = trader7.next();
        assertThat(field(cancelled, ClOrdID.FIELD)).isEqualTo("B-1");
        assertThat(field(cancelled, Text.FIELD)).isEqualTo("KILL_SWITCH");

        trader7.send(Orders.limit("B-2", Side.BUY, "185.00", "5"));
        Message reject = trader7.next();
        assertThat(field(reject, ExecType.FIELD)).isEqualTo("8");
        assertThat(field(reject, OrdRejReason.FIELD)).isEqualTo(String.valueOf(OrdRejReason.OTHER));
        assertThat(field(reject, Text.FIELD)).isEqualTo("TRADER_SUSPENDED");

        trader8.send(Orders.limit("B-3", Side.BUY, "185.00", "5"));
        assertThat(field(trader8.next(), ExecType.FIELD)).isEqualTo("0");
        desk.send(Orders.limit("B-4", Side.BUY, "185.00", "5"));
        assertThat(field(desk.next(), ExecType.FIELD)).isEqualTo("0");
    }

    @Test
    @Rulebook({"SP-001", "MB-005"})
    void sessionsOfOneMemberShareItsGroupAndDifferentMembersNeverDo() {
        Path store = directory.resolve("store");
        FixGatewayConfig config = config(List.of("A", "A_T7"), Map.of("A", 5L, "A_T7", 5L), Map.of("A_T7", 7L));
        assertThat(config.memberId("A_T7")).isEqualTo(5);
        assertThat(config.traderId("A_T7")).isEqualTo(7);
        assertThat(config.traderId("A")).isZero();

        long derived = FixGatewayConfig.selfTradeGroup("B");
        assertThatIllegalArgumentException().as("a configured member in the group derived for another")
                .isThrownBy(() -> config(List.of("A", "B"), Map.of("A", derived), Map.of()))
                .withMessageContaining("self-trade group collision");
        assertThatIllegalArgumentException().as("in either order")
                .isThrownBy(() -> config(List.of("B", "A"), Map.of("A", derived), Map.of()))
                .withMessageContaining("self-trade group collision");
        assertThatIllegalArgumentException().as("two derived groups: \"Aa\" and \"BB\" have the same hash code")
                .isThrownBy(() -> config(List.of("Aa", "BB"), Map.of(), Map.of()))
                .withMessageContaining("self-trade group collision");
        assertThatIllegalArgumentException().as("two sessions for the member itself")
                .isThrownBy(() -> config(List.of("A", "A2"), Map.of("A", 5L, "A2", 5L), Map.of()))
                .withMessageContaining("one session per trader");
        assertThatIllegalArgumentException().as("two sessions for one trader")
                .isThrownBy(() -> config(List.of("A", "A2"), Map.of("A", 5L, "A2", 5L), Map.of("A", 7L, "A2", 7L)))
                .withMessageContaining("one session per trader");
        assertThatIllegalArgumentException().as("a trader of no configured member")
                .isThrownBy(() -> config(List.of("A"), Map.of(), Map.of("A", 7L)))
                .withMessageContaining("configured member");
        assertThatIllegalArgumentException().as("trader 0 is the member itself, not configured")
                .isThrownBy(() -> config(List.of("A"), Map.of("A", 5L), Map.of("A", 0L)))
                .withMessageContaining("positive");
        assertThat(new FixGatewayConfig("127.0.0.1", 9_000, "LOB", List.of("A"), List.of(), store,
                SelfTradeMode.CANCEL_NEWEST, Map.of("A", 5L)).traderIds()).isEmpty();
    }

    private FixGatewayConfig config(List<String> sessions, Map<String, Long> members, Map<String, Long> traders) {
        return new FixGatewayConfig("127.0.0.1", 9_000, "LOB", sessions, List.of(), directory.resolve("store"),
                SelfTradeMode.CANCEL_NEWEST, members, traders);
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

    @Test
    @Rulebook("RK-015")
    void aSuspendedSessionIsLoggedOutAndCannotLogOnUntilResumed() throws Exception {
        trader7.send(Orders.limit("B-1", Side.BUY, "185.00", "5"));
        trader7.next();
        assertThat(gateway.owner("ALPHA_T7")).contains(new FixGateway.SessionOwner(ALPHA, 7));
        assertThat(gateway.owner("ALPHA")).contains(new FixGateway.SessionOwner(ALPHA, 0));
        assertThat(gateway.owner("NOBODY")).isEmpty();
        assertThat(gateway.suspend("NOBODY")).isFalse();
        assertThat(gateway.resume("NOBODY")).isFalse();
        assertThat(gateway.isSuspended("NOBODY")).isFalse();

        assertThat(gateway.suspend("ALPHA_T7")).isTrue();
        awaitLoggedOut(trader7);
        assertThat(gateway.isSuspended("ALPHA_T7")).isTrue();
        assertThat(service.restingQuantity("AAPL", 1).join()).as("the gateway alone cancels nothing").isEqualTo(5);
        trader7.close();
        trader7 = new FixTestClient("ALPHA_T7", port, directory);
        assertThat(trader7.tryLogon(1_000)).as("its Logon is rejected").isFalse();
        trader8.send(Orders.limit("B-2", Side.BUY, "184.00", "1"));
        assertThat(field(trader8.next(), ExecType.FIELD)).as("the member's other sessions trade on").isEqualTo("0");

        assertThat(gateway.resume("ALPHA_T7")).isTrue();
        trader7.close();
        trader7 = new FixTestClient("ALPHA_T7", port, directory).logon();
        trader7.send(Orders.limit("B-3", Side.BUY, "183.00", "1"));
        assertThat(field(trader7.next(), ExecType.FIELD)).isEqualTo("0");
    }
}
