package io.github.ahmedberrada.lob.fix;

import static io.github.ahmedberrada.lob.fix.Orders.field;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.MemberLimits;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.core.SetTraderLimits;
import io.github.ahmedberrada.lob.core.SuspendTrader;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.TimeSource;
import io.github.ahmedberrada.lob.service.CommandObserver;
import io.github.ahmedberrada.lob.service.IngressLimits;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import quickfix.FieldNotFound;
import quickfix.Group;
import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.CxlRejReason;
import quickfix.field.ExecType;
import quickfix.field.MsgType;
import quickfix.field.NoPartyIDs;
import quickfix.field.OrdRejReason;
import quickfix.field.OrdType;
import quickfix.field.OrderID;
import quickfix.field.OrigClOrdID;
import quickfix.field.PartyID;
import quickfix.field.PartyIDSource;
import quickfix.field.PartyRole;
import quickfix.field.Price;
import quickfix.field.Side;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TransactTime;
import quickfix.fix44.OrderCancelReplaceRequest;
import quickfix.fix44.OrderCancelRequest;
import quickfix.fix44.component.Parties;

/**
 * A trader per order on a member's own session (MB-009): the Parties block names the executing trader, a configured
 * trader of the member, and the order, cancel or replace acts as that trader, with its limits, ownership, throttles and
 * credit limit; its reports echo it. A trader's session may name only itself.
 */
class TraderPerOrderFixTest {

    private static final long ALPHA = 1;
    private static final long BETA = 2;

    @TempDir
    Path directory;

    private MatchingService service;
    private FixGateway gateway;
    private FixTestClient alpha;
    private FixTestClient trader7;
    private FixTestClient beta;

    @BeforeEach
    void connect() throws Exception {
        int port = FixVenue.freePort();
        service = MatchingService.start(directory.resolve("journals"), List.of(FixVenue.AAPL),
                new JournalOptions(FsyncPolicy.OS, 0), TimeSource.system(), 1_000, CommandObserver.NONE,
                IngressLimits.NONE, Map.of(), Map.of(), Map.of(),
                Map.of(ALPHA, Map.of(9L, new BigDecimal("1000"))),                       // RK-014: trader 9's credit
                Map.of(ALPHA, Map.of(8L, new IngressLimits(1, 0, 0))));                   // OE-011: trader 8's rate
        gateway = FixGateway.start(service, new FixGatewayConfig("127.0.0.1", port, "LOB",
                List.of("ALPHA", "ALPHA_T7", "BETA"), List.of(), directory.resolve("fix-store"),
                SelfTradeMode.CANCEL_NEWEST, Map.of("ALPHA", ALPHA, "ALPHA_T7", ALPHA, "BETA", BETA),
                Map.of("ALPHA_T7", 7L)).withTraders(Map.of(ALPHA, Set.of(8L, 9L))));
        alpha = new FixTestClient("ALPHA", port, directory).logon();
        trader7 = new FixTestClient("ALPHA_T7", port, directory).logon();
        beta = new FixTestClient("BETA", port, directory).logon();
    }

    @AfterEach
    void disconnect() throws Exception {
        alpha.close();
        trader7.close();
        beta.close();
        gateway.close();
        service.close();
    }

    /** The Parties block naming an executing trader, as a member's engine sends it. */
    static <T extends Message> T naming(T message, String trader, char source, int role) {
        Parties.NoPartyIDs party = new Parties.NoPartyIDs();
        party.setString(PartyID.FIELD, trader);
        party.setChar(PartyIDSource.FIELD, source);
        party.setInt(PartyRole.FIELD, role);
        message.addGroup(party);
        return message;
    }

    static <T extends Message> T naming(T message, long trader) {
        return naming(message, Long.toString(trader), PartyIDSource.PROPRIETARY, PartyRole.EXECUTING_TRADER);
    }

    private static Message bid(String clOrdId, String quantity) {
        return Orders.limit(clOrdId, Side.BUY, "185.00", quantity);
    }

    private static Message cancel(String clOrdId, String origClOrdId) {
        OrderCancelRequest request = new OrderCancelRequest();
        request.setString(ClOrdID.FIELD, clOrdId);
        request.setString(OrigClOrdID.FIELD, origClOrdId);
        request.setString(Symbol.FIELD, "AAPL");
        request.setChar(Side.FIELD, Side.BUY);
        request.setUtcTimeStamp(TransactTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        return request;
    }

    private static Message replace(String clOrdId, String origClOrdId) {
        OrderCancelReplaceRequest request = new OrderCancelReplaceRequest();
        request.setString(ClOrdID.FIELD, clOrdId);
        request.setString(OrigClOrdID.FIELD, origClOrdId);
        request.setString(Symbol.FIELD, "AAPL");
        request.setChar(Side.FIELD, Side.BUY);
        request.setChar(OrdType.FIELD, OrdType.LIMIT);
        request.setDecimal(Price.FIELD, new BigDecimal("184.00"));
        request.setDecimal(quickfix.field.OrderQty.FIELD, new BigDecimal("5"));
        request.setUtcTimeStamp(TransactTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        return request;
    }

    /** The trader a report's Parties name as executing trader, or null if it has none. */
    private static String executingTrader(Message report) throws FieldNotFound {
        if (!report.isSetField(NoPartyIDs.FIELD)) {
            return null;
        }
        assertThat(report.getInt(NoPartyIDs.FIELD)).isEqualTo(1);
        Group party = report.getGroup(1, NoPartyIDs.FIELD);
        assertThat(party.getChar(PartyIDSource.FIELD)).isEqualTo(PartyIDSource.PROPRIETARY);
        assertThat(party.getInt(PartyRole.FIELD)).isEqualTo(PartyRole.EXECUTING_TRADER);
        return party.getString(PartyID.FIELD);
    }

    private static void assertRejected(Message report, String text) throws FieldNotFound {
        assertThat(field(report, ExecType.FIELD)).isEqualTo("8");
        assertThat(field(report, OrdRejReason.FIELD)).isEqualTo(String.valueOf(OrdRejReason.OTHER));
        assertThat(field(report, Text.FIELD)).isEqualTo(text);
        assertThat(field(report, OrderID.FIELD)).as("refused before the engine").isEqualTo("NONE");
    }

    private static void assertCancelRejected(Message reject, int reason, String text) throws FieldNotFound {
        assertThat(FixTestClient.type(reject)).isEqualTo(MsgType.ORDER_CANCEL_REJECT);
        assertThat(reject.getInt(CxlRejReason.FIELD)).isEqualTo(reason);
        assertThat(field(reject, Text.FIELD)).isEqualTo(text);
    }

    @Test
    @Rulebook({"MB-009", "RK-010", "RK-012"})
    void aMembersSessionEntersAnOrderForTheTraderItNamesWithThatTradersLimitsAndKillSwitch() throws Exception {
        Message named = alpha.next(naming(bid("B-1", "5"), 7));
        assertThat(field(named, ExecType.FIELD)).isEqualTo("0");
        assertThat(executingTrader(named)).as("echoed").isEqualTo("7");
        Message own = alpha.next(bid("B-2", "5"));
        assertThat(executingTrader(own)).as("no Parties, none echoed: the member itself").isNull();

        service.submit("AAPL", new SetTraderLimits(ALPHA, 7, new MemberLimits(2, 0, 0, 0, 0))).join();
        Message limited = alpha.next(naming(bid("B-3", "5"), 7));
        assertThat(field(limited, ExecType.FIELD)).isEqualTo("8");
        assertThat(field(limited, Text.FIELD)).isEqualTo("RISK_ORDER_QUANTITY");
        assertThat(executingTrader(limited)).isEqualTo("7");
        assertThat(field(alpha.next(bid("B-4", "5")), ExecType.FIELD)).as("the member's own limits only").isEqualTo("0");

        service.submit("AAPL", new SuspendTrader(ALPHA, 7)).join();
        Message killed = alpha.next();
        assertThat(field(killed, ClOrdID.FIELD)).as("trader 7's order, on the session that entered it").isEqualTo("B-1");
        assertThat(field(killed, Text.FIELD)).isEqualTo("KILL_SWITCH");
        assertThat(executingTrader(killed)).isEqualTo("7");
        assertThat(service.book("AAPL", 5).join().bids().getFirst().quantity()).as("B-2 and B-4 rest").isEqualTo(10);
        assertThat(field(alpha.next(naming(bid("B-5", "1"), 7)), Text.FIELD)).isEqualTo("TRADER_SUSPENDED");
    }

    @Test
    @Rulebook({"MB-009", "MB-007"})
    void aRequestNamingATraderReachesOnlyThatTradersOrders() throws Exception {
        alpha.next(naming(bid("B-1", "5"), 7));
        alpha.next(naming(bid("B-2", "5"), 8));

        assertCancelRejected(alpha.next(naming(cancel("C-1", "B-1"), 8)), CxlRejReason.UNKNOWN_ORDER, "UNKNOWN_ORDER");
        assertCancelRejected(alpha.next(naming(replace("R-1", "B-1"), 8)), CxlRejReason.UNKNOWN_ORDER,
                "UNKNOWN_ORDER");
        Message replaced = alpha.next(naming(replace("R-2", "B-1"), 7));
        assertThat(field(replaced, ExecType.FIELD)).isEqualTo("5");
        assertThat(executingTrader(replaced)).isEqualTo("7");
        Message cancelled = alpha.next(naming(cancel("C-2", "R-2"), 7));
        assertThat(field(cancelled, ExecType.FIELD)).isEqualTo("4");
        assertThat(executingTrader(cancelled)).isEqualTo("7");
        Message byMember = alpha.next(cancel("C-3", "B-2"));
        assertThat(field(byMember, ExecType.FIELD)).as("trader 0 cancels any of its member's").isEqualTo("4");
        assertThat(executingTrader(byMember)).as("the order's trader, echoed").isEqualTo("8");
        assertThat(service.book("AAPL", 5).join().bids()).isEmpty();
    }

    @Test
    @Rulebook("MB-009")
    void aTradersSessionMayNameOnlyItself() throws Exception {
        assertRejected(trader7.next(naming(bid("B-1", "5"), 8)), "TRADER_NOT_ALLOWED");
        assertRejected(trader7.next(naming(bid("B-2", "5"), "x", PartyIDSource.PROPRIETARY,
                PartyRole.EXECUTING_TRADER)), "TRADER_NOT_ALLOWED");
        Message own = trader7.next(naming(bid("B-3", "5"), 7));
        assertThat(field(own, ExecType.FIELD)).isEqualTo("0");
        assertThat(executingTrader(own)).isEqualTo("7");
        assertCancelRejected(trader7.next(naming(cancel("C-1", "B-3"), 8)), CxlRejReason.OTHER, "TRADER_NOT_ALLOWED");
        assertThat(field(trader7.next(cancel("C-2", "B-3")), ExecType.FIELD)).isEqualTo("4");
    }

    @Test
    @Rulebook("MB-009")
    void aTraderTheMemberDoesNotHaveOrMalformedPartiesAreRefused() throws Exception {
        assertRejected(alpha.next(naming(bid("B-1", "5"), 99)), "UNKNOWN_TRADER");
        assertRejected(alpha.next(naming(bid("B-2", "5"), 0)), "UNKNOWN_TRADER");
        assertRejected(alpha.next(naming(bid("B-3", "5"), "desk", PartyIDSource.PROPRIETARY,
                PartyRole.EXECUTING_TRADER)), "UNKNOWN_TRADER");
        assertRejected(beta.next(naming(bid("B-4", "5"), 7)), "UNKNOWN_TRADER");
        assertRejected(alpha.next(naming(bid("B-5", "5"), "7", 'C',
                PartyRole.EXECUTING_TRADER)), "INVALID_PARTIES");
        assertRejected(alpha.next(naming(naming(bid("B-6", "5"), 7), 8)), "INVALID_PARTIES");

        Message otherRole = alpha.next(naming(bid("B-7", "5"), "CLIENT-1", PartyIDSource.PROPRIETARY,
                PartyRole.CLIENT_ID));
        assertThat(field(otherRole, ExecType.FIELD)).as("other roles are ignored").isEqualTo("0");
        assertThat(executingTrader(otherRole)).isNull();
        assertCancelRejected(alpha.next(naming(cancel("C-1", "B-7"), 99)), CxlRejReason.OTHER, "UNKNOWN_TRADER");
        assertCancelRejected(alpha.next(naming(replace("R-1", "B-7"), 99)), CxlRejReason.OTHER, "UNKNOWN_TRADER");
        assertThat(service.book("AAPL", 5).join().bids().getFirst().quantity()).isEqualTo(5);
    }

    @Test
    @Rulebook({"MB-009", "OE-011", "RK-014"})
    void theNamedTradersThrottlesAndCreditLimitApply() throws Exception {
        assertThat(field(alpha.next(naming(bid("B-1", "1"), 8)), ExecType.FIELD)).isEqualTo("0");
        Message throttled = alpha.next(naming(bid("B-2", "1"), 8));
        assertRejected(throttled, "THROTTLED");
        assertThat(executingTrader(throttled)).as("echoed on a refusal too").isEqualTo("8");
        assertThat(field(alpha.next(bid("B-3", "1")), ExecType.FIELD)).as("the member itself is not throttled")
                .isEqualTo("0");

        Message overCredit = alpha.next(naming(bid("B-4", "10"), 9));          // 1,850 at stake over 1,000
        assertRejected(overCredit, "CREDIT_LIMIT");
        assertThat(executingTrader(overCredit)).isEqualTo("9");
        assertThat(field(alpha.next(naming(bid("B-5", "5"), 9)), ExecType.FIELD)).as("925 fits").isEqualTo("0");
        assertThat(field(alpha.next(bid("B-6", "10")), ExecType.FIELD)).as("the member has no limit").isEqualTo("0");
    }

    @Test
    @Rulebook("MB-009")
    void aTraderIdNotInItsCanonicalFormIsRefusedRatherThanEchoedDifferently() throws Exception {
        for (String notCanonical : List.of("07", "+7", "-0")) {
            assertRejected(alpha.next(naming(bid("M-" + notCanonical, "5"), notCanonical,
                    PartyIDSource.PROPRIETARY, PartyRole.EXECUTING_TRADER)), "UNKNOWN_TRADER");
        }
        assertRejected(trader7.next(naming(bid("T-1", "5"), "07", PartyIDSource.PROPRIETARY,
                PartyRole.EXECUTING_TRADER)), "TRADER_NOT_ALLOWED");
        Message canonical = alpha.next(naming(bid("B-1", "5"), "7", PartyIDSource.PROPRIETARY,
                PartyRole.EXECUTING_TRADER));
        assertThat(field(canonical, ExecType.FIELD)).isEqualTo("0");
        assertThat(executingTrader(canonical)).as("echoed exactly as sent").isEqualTo("7");
        assertThat(service.book("AAPL", 5).join().bids()).hasSize(1);
    }
}
