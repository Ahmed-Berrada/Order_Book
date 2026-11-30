package io.github.ahmedberrada.lob.posttrade;

import static io.github.ahmedberrada.lob.posttrade.Journals.by;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SetPhase;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.TradingPhase;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** RTS 22 transaction reports from the journals and the venue's reference data, their cancellation and correction (TR-001 to TR-007). */
class TransactionReportsTest {

    static final String VENUE = "5299000VENUE0000LB98";
    static final String MEMBER1 = "5299000MEMBER1AAAA33";
    static final String MEMBER2 = "5299000MEMBER2BBBB58";
    static final String CCP = "5299000CCPCLEAR00069";
    static final String APPLE = "US0378331005";
    /** Member 1's LEI as corrected after its reports were sent. */
    static final String MEMBER1_FIXED = "5299000MEMBER1FIXD69";

    /** Long codes of the traders (TR-005): personal data, which no message may carry. */
    static final String JEAN = "FR19800913JEAN#DUPON";
    static final String HANS = "DE1234567890";
    static final String LUCA = "YA1234567";
    static final String VWAP = "ALGOVWAP7";
    static final List<String> TRADERS = List.of(
            "member.4.lei=" + MEMBER1, "member.5.lei=" + MEMBER1,
            "member.1.trader.7.person=" + JEAN, "member.1.trader.7.scheme=CONCAT", "member.1.trader.7.country=FR",
            "member.1.trader.7.investment-decision=true",
            "member.3.trader.2.algo=" + VWAP, "member.3.trader.2.investment-decision=true",
            "member.4.trader.1.person=" + HANS, "member.4.trader.1.scheme=NIDN", "member.4.trader.1.country=DE",
            "member.5.trader.3.person=" + LUCA, "member.5.trader.3.scheme=CCPT", "member.5.trader.3.country=IT",
            "member.5.trader.3.investment-decision=true");

    @TempDir
    Path directory;

    private String out;
    private String err;

    @BeforeEach
    void writeAMorning() throws IOException {
        Journals.write(directory, Journals.MORNING, List.of(
                by(1, new LimitOrder(Side.SELL, 18_550, 400)),                    // order 1
                by(2, new LimitOrder(Side.BUY, 18_560, 100)),                     // member 2 takes 100 at 185.50
                by(0, new SetPhase(TradingPhase.CALL)),
                by(3, new LimitOrder(Side.BUY, 18_600, 50)),                      // member 3: uncross at 185.50
                by(0, new SetPhase(TradingPhase.CONTINUOUS))));
    }

    private Path reporting(String... lines) throws IOException {
        List<String> all = new ArrayList<>(List.of("venue.lei=" + VENUE, "venue.mic=XLOB", "instrument.symbol=PTX",
                "instrument.isin=" + APPLE, "instrument.currency=USD", "member.1.lei=" + MEMBER1, "member.2.lei=" + MEMBER2,
                "member.2.investment-firm=true", "member.3.lei=" + MEMBER2));
        all.addAll(List.of(lines));
        return Files.write(directory.resolve("reporting-" + all.hashCode() + ".properties"), all);
    }

    private int run(String... args) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        int code = PostTradeTool.run(args, new PrintStream(o, true, StandardCharsets.UTF_8),
                new PrintStream(e, true, StandardCharsets.UTF_8));
        out = o.toString(StandardCharsets.UTF_8);
        err = e.toString(StandardCharsets.UTF_8);
        return code;
    }

    private int report(Path reporting) {
        return report(directory, reporting);
    }

    private int report(Path journals, Path reporting) {
        return run("transactions", journals.toString(), "--tick-size", "0.01", "--reporting", reporting.toString());
    }

    /**
     * Member 1's trader 7 sells 400 to: member 3's algorithm (trader 2), member 3 itself, member 4's trader 1,
     * member 5's trader 3, and member 2's trader 5, an investment firm's, which has no trader data and needs none.
     */
    private Path writeTraders() throws IOException {
        Path journals = directory.resolve("traders");
        Journals.write(journals, Journals.MORNING, List.of(
                by(1, 7, new LimitOrder(Side.SELL, 18_550, 400)),
                by(3, 2, new LimitOrder(Side.BUY, 18_560, 100)),
                by(3, new LimitOrder(Side.BUY, 18_550, 50)),
                by(4, 1, new LimitOrder(Side.BUY, 18_550, 100)),
                by(5, 3, new LimitOrder(Side.BUY, 18_550, 50)),
                by(2, 5, new LimitOrder(Side.BUY, 18_550, 50))));
        return journals;
    }

    private Path traders(String... lines) throws IOException {
        List<String> all = new ArrayList<>(TRADERS);
        all.addAll(List.of(lines));
        return reporting(all.toArray(String[]::new));
    }

    private static String golden(String name) throws IOException {
        try (var in = TransactionReportsTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Document parse(String xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static String text(Element parent, String path) {
        Element at = parent;
        for (String name : path.split("/")) {
            at = (Element) at.getElementsByTagNameNS(TransactionReports.NAMESPACE, name).item(0);
        }
        return at.getTextContent();
    }

    @Test
    @Rulebook({"TR-001", "TR-003"})
    void eachSideOfAMemberThatIsNotAnInvestmentFirmIsReportedWithWhatTheVenueKnows() throws Exception {
        assertThat(report(reporting())).isZero();
        Document document = parse(out);
        assertThat(document.getDocumentElement().getNamespaceURI()).isEqualTo(TransactionReports.NAMESPACE);
        NodeList reports = document.getElementsByTagNameNS(TransactionReports.NAMESPACE, "New");
        assertThat(reports.getLength()).as("member 1's two sales and member 3's purchase; member 2 reports itself")
                .isEqualTo(3);

        Element sale = (Element) reports.item(0);
        assertThat(text(sale, "TxId")).isEqualTo("PTX0000000000000000004S");
        assertThat(text(sale, "ExctgPty")).isEqualTo(MEMBER1);
        assertThat(text(sale, "SubmitgPty")).isEqualTo(VENUE);
        assertThat(text(sale, "Sellr/LEI")).isEqualTo(MEMBER1);
        assertThat(text(sale, "Buyr/MIC")).as("an anonymous book, not cleared: the venue").isEqualTo("XLOB");
        assertThat(text(sale, "TradDt")).isEqualTo("2026-11-26T09:00:00.000001Z");
        assertThat(text(sale, "Qty/Unit")).isEqualTo("100");
        assertThat(text(sale, "Amt")).isEqualTo("185.50");
        assertThat(((Element) sale.getElementsByTagNameNS(TransactionReports.NAMESPACE, "Amt").item(0))
                .getAttribute("Ccy")).isEqualTo("USD");
        assertThat(text(sale, "TradVn")).isEqualTo("XLOB");
        assertThat(text(sale, "TradPlcMtchgId")).isEqualTo("PTX0000000000000000004");
        assertThat(text(sale, "FinInstrm/Id")).isEqualTo(APPLE);
        assertThat(sale.getElementsByTagNameNS(TransactionReports.NAMESPACE, "TradgCpcty").getLength())
                .as("not held by the venue: left out, not guessed").isZero();
        assertThat(err).contains("trading capacity");
        assertThat(sale.getElementsByTagNameNS(TransactionReports.NAMESPACE, "ExctgPrsn").getLength())
                .as("trader 0, the member itself: fields 57 to 60 left out").isZero();
        assertThat(sale.getElementsByTagNameNS(TransactionReports.NAMESPACE, "InvstmtDcsnPrsn").getLength()).isZero();
        assertThat(err).contains(TransactionReports.NOT_HELD_EXECUTION, TransactionReports.NOT_HELD_DECISION);

        Element purchase = (Element) reports.item(1);
        assertThat(text(purchase, "TxId")).isEqualTo("PTX0000000000000000009B");
        assertThat(text(purchase, "Buyr/LEI")).isEqualTo(MEMBER2);       // member 3's LEI in this data
        assertThat(text(purchase, "Qty/Unit")).isEqualTo("50");
    }

    @Test
    @Rulebook("TR-003")
    void aClearedTradesCounterpartyIsTheCentralCounterparty() throws Exception {
        assertThat(report(reporting("venue.ccp-lei=" + CCP))).isZero();
        Element sale = (Element) parse(out).getElementsByTagNameNS(TransactionReports.NAMESPACE, "New").item(0);
        assertThat(text(sale, "Buyr/LEI")).isEqualTo(CCP);
    }

    @Test
    @Rulebook("TR-004")
    void theSameJournalsGiveTheSameReports() throws Exception {
        Path data = reporting();
        assertThat(report(data)).isZero();
        String first = out;
        assertThat(report(data)).isZero();
        assertThat(out).isEqualTo(first);
    }

    @Test
    @Rulebook("TR-002")
    void aMissingOrMalformedIdentifierRefusesTheWholeReport() throws Exception {
        assertThat(report(reporting("member.1.lei=5299000MEMBER1AAAA34"))).as("a wrong check digit").isEqualTo(1);
        assertThat(out).isEmpty();
        assertThat(err).contains("member.1.lei is not an LEI");
        assertThat(report(reporting("instrument.isin=US0378331006"))).isEqualTo(1);
        assertThat(err).contains("not an ISIN");
        assertThat(report(reporting("venue.unknown=x"))).isEqualTo(1);
        assertThat(err).contains("unknown reporting data");
        assertThat(report(reporting("member.1.investment-firm=maybe"))).isEqualTo(1);

        Path noMember3 = Files.write(directory.resolve("partial.properties"), List.of("venue.lei=" + VENUE,
                "venue.mic=XLOB", "instrument.symbol=PTX", "instrument.isin=" + APPLE, "instrument.currency=USD",
                "member.1.lei=" + MEMBER1, "member.2.lei=" + MEMBER2));
        assertThat(report(noMember3)).isEqualTo(1);
        assertThat(out).isEmpty();
        assertThat(err).contains("member 3 traded but has no LEI");
        Path noVenue = Files.write(directory.resolve("novenue.properties"), List.of("venue.mic=XLOB"));
        assertThat(report(noVenue)).isEqualTo(1);
        assertThat(err).contains("venue.lei is missing");
        assertThat(report(directory.resolve("absent.properties"))).isEqualTo(1);
        assertThat(run("transactions", directory.toString(), "--tick-size", "0.01")).as("no reporting data")
                .isEqualTo(2);

        assertThat(report(reporting("instrument.symbol=AAPL"))).as("another instrument's data").isEqualTo(1);
        assertThat(err).contains("describe AAPL, the journal is PTX's");
        assertThat(report(reporting("member.05.lei=" + MEMBER1))).as("a leading zero").isEqualTo(1);
        assertThat(err).contains("unknown reporting data: member.05.lei");
        assertThat(report(reporting("member.8.investment-firm=true"))).as("a flag with no LEI").isEqualTo(1);
        assertThat(err).contains("member.8.investment-firm is given for a member with no LEI");
    }

    @Test
    void theModesTakeOnlyTheirOwnOptions() throws Exception {
        Path data = reporting();
        assertThat(run("trades", directory.toString(), "--tick-size", "0.01", "--fees", "maker=0,taker=0,auction=0",
                "--reporting", data.toString())).as("never the reports in place of the trade file").isEqualTo(2);
        assertThat(err).contains("--reporting is for transactions, cancellations and corrections only");
        assertThat(run("transactions", directory.toString(), "--tick-size", "0.01", "--reporting", data.toString(),
                "--fees", "maker=0,taker=0,auction=0")).isEqualTo(2);
        assertThat(run("transactions", directory.toString(), "--reporting", data.toString())).isEqualTo(2);
    }

    @Test
    @Rulebook("TR-001")
    void withEveryTraderAnInvestmentFirmThereIsNoDocument() throws Exception {
        assertThat(report(reporting("member.1.investment-firm=true", "member.3.investment-firm=true"))).isZero();
        assertThat(out).isEmpty();
        assertThat(err).contains("no trade to report");
    }

    @Test
    @Rulebook("TR-002")
    void aSymbolATransactionReferenceCannotCarryIsRefused() {
        TradeRecord record = new TradeRecord("BRK.B-7", java.time.LocalDate.EPOCH, 0, "BRK.B", 1, 1, Side.BUY,
                Liquidity.TAKER, 1, java.math.BigDecimal.ONE, 1, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO);
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> TransactionReports.tradeCode(record)).withMessageContaining("BRK.B");
    }

    @Test
    @Rulebook("TR-002")
    void identifiersAreCheckedByTheirStandardsCheckDigits() {
        assertThat(Identifiers.isLei(VENUE)).isTrue();
        assertThat(Identifiers.isLei("5299000VENUE0000LB99")).isFalse();
        assertThat(Identifiers.isLei("5299000VENUE0000LB01")).as("check digits run from 02 to 98").isFalse();
        assertThat(Identifiers.isLei("short")).isFalse();
        assertThat(Identifiers.isLei(null)).isFalse();
        assertThat(Identifiers.isIsin(APPLE)).isTrue();
        assertThat(Identifiers.isIsin("GB0002634946")).as("BAE Systems").isTrue();
        assertThat(Identifiers.isIsin("US0378331005".replace('5', '4'))).isFalse();
        assertThat(Identifiers.isIsin("us0378331005")).isFalse();
        assertThat(Identifiers.isMic("XLOB")).isTrue();
        assertThat(Identifiers.isMic("XL")).isFalse();
        assertThat(Identifiers.isCurrency("EUR")).isTrue();
        assertThat(Identifiers.isCurrency("EURO")).isFalse();
    }

    @Test
    @Rulebook({"TR-005", "TR-003"})
    void aTradersSideNamesWhoExecutedAndWhoDecidedWithinTheFirm() throws Exception {
        Path journals = writeTraders();
        assertThat(report(journals, traders())).isZero();
        assertThat(out).isEqualTo(golden("rts22-traders.xml"));

        NodeList reports = parse(out).getElementsByTagNameNS(TransactionReports.NAMESPACE, "New");
        assertThat(reports.getLength()).as("five trades, two sides each; member 2 reports itself").isEqualTo(9);
        Element algo = (Element) reports.item(0);
        assertThat(text(algo, "TxId")).endsWith("B");
        assertThat(text(algo, "InvstmtDcsnPrsn/Algo")).isEqualTo(VWAP);
        assertThat(text(algo, "ExctgPrsn/Algo")).isEqualTo(VWAP);
        Element person = (Element) reports.item(1);
        assertThat(text(person, "ExctgPrsn/Prsn/CtryOfBrnch")).isEqualTo("FR");
        assertThat(text(person, "ExctgPrsn/Prsn/Othr/Id")).isEqualTo(JEAN);
        assertThat(text(person, "ExctgPrsn/Prsn/Othr/SchmeNm/Prtry")).isEqualTo("CONCAT");
        assertThat(text(person, "InvstmtDcsnPrsn/Prsn/Othr/Id")).isEqualTo(JEAN);
        Element member = (Element) reports.item(2);
        assertThat(member.getElementsByTagNameNS(TransactionReports.NAMESPACE, "ExctgPrsn").getLength())
                .as("member 3 itself, trader 0").isZero();
        Element national = (Element) reports.item(4);
        assertThat(text(national, "ExctgPrsn/Prsn/Othr/SchmeNm/Cd")).isEqualTo("NIDN");
        assertThat(national.getElementsByTagNameNS(TransactionReports.NAMESPACE, "InvstmtDcsnPrsn").getLength())
                .as("not marked as the decision maker: field 57 left out").isZero();
        Element passport = (Element) reports.item(6);
        assertThat(text(passport, "InvstmtDcsnPrsn/Prsn/CtryOfBrnch")).isEqualTo("IT");
        assertThat(text(passport, "ExctgPrsn/Prsn/Othr/SchmeNm/Cd")).isEqualTo("CCPT");

        assertThat(err).contains(TransactionReports.NOT_HELD_EXECUTION, TransactionReports.NOT_HELD_DECISION)
                .doesNotContain(JEAN, HANS, LUCA);
        assertThat(report(journals, traders())).isZero();
        assertThat(out).as("the same journals and data, the same bytes").isEqualTo(golden("rts22-traders.xml"));
    }

    @Test
    @Rulebook("TR-005")
    void withEveryTraderNamedNothingOfFieldsFiftySevenToSixtyIsLeftOut() throws Exception {
        Path journals = directory.resolve("named");
        Journals.write(journals, Journals.MORNING, List.of(
                by(1, 7, new LimitOrder(Side.SELL, 18_550, 100)),
                by(3, 2, new LimitOrder(Side.BUY, 18_550, 100))));
        assertThat(report(journals, traders())).isZero();
        assertThat(err).doesNotContain(TransactionReports.NOT_HELD_EXECUTION, TransactionReports.NOT_HELD_DECISION)
                .contains("trading capacity");
    }

    @Test
    @Rulebook("TR-005")
    void aTraderWithoutReferenceDataRefusesTheWholeReport() throws Exception {
        Path journals = writeTraders();
        List<String> without = TRADERS.stream().filter(line -> !line.startsWith("member.4.trader.")).toList();
        assertThat(report(journals, reporting(without.toArray(String[]::new)))).isEqualTo(1);
        assertThat(out).isEmpty();
        assertThat(err).contains("trader 1 of member 4 traded but has no reference data");
    }

    @Test
    @Rulebook("TR-005")
    void malformedTraderDataIsRefusedWithoutNamingTheCode() throws Exception {
        Path journals = writeTraders();
        String t = "member.1.trader.7";
        String[][] cases = {
                {t + ".person=FR19801313JEAN#DUPON", t + ".person is not a valid CONCAT code"},
                {t + ".person=FR19800913#JEANDUPON", t + ".person is not a valid CONCAT code"},
                {t + ".person=QQ19800913JEAN#DUPON", t + ".person is not a valid CONCAT code"},
                {t + ".scheme=LEI", t + ".scheme must be CONCAT, NIDN or CCPT"},
                {t + ".country=XX", t + ".country is not an ISO 3166 country code"},
                {t + ".algo=" + VWAP, t + " needs either a person or an algo, exactly one"},
                {t + ".investment-decision=yes", t + ".investment-decision must be true or false"},
                {"member.3.trader.2.country=FR", "member.3.trader.2.scheme and .country are for a person"},
                {"member.3.trader.2.algo=" + "A".repeat(51), "member.3.trader.2.algo is not 1 to 50"},
                {"member.4.trader.1.person=de1234567890", "member.4.trader.1.person is not a valid NIDN code"},
                {"member.5.trader.3.person=" + "9".repeat(36), "member.5.trader.3.person is not a valid CCPT code"},
                {"member.5.trader.4.scheme=CCPT", "member.5.trader.4 needs either a person or an algo"},
                {"member.5.trader.4.person=" + LUCA, "member.5.trader.4.scheme is missing"},
                {"member.1.trader.0.algo=" + VWAP, "trader 0 is the member itself and has no trader data"},
                {"member.9.trader.1.algo=" + VWAP, "member.9.trader.1 is given for a member with no LEI"},
                {"member.1.trader.07.algo=" + VWAP, "unknown reporting data: member.1.trader.07.algo"}};
        for (String[] c : cases) {
            List<String> lines = new ArrayList<>(TRADERS.stream()
                    .filter(line -> !line.startsWith(c[0].substring(0, c[0].indexOf('=')) + "=")).toList());
            lines.add(c[0]);
            assertThat(report(journals, reporting(lines.toArray(String[]::new)))).as(c[0]).isEqualTo(1);
            assertThat(out).isEmpty();
            assertThat(err).as(c[0]).contains(c[1]).doesNotContain(JEAN, HANS, LUCA,
                    c[0].substring(c[0].indexOf('=') + 1));
        }
        String withoutCountry = t + ".country=";
        List<String> lines = TRADERS.stream().filter(line -> !line.startsWith(withoutCountry)).toList();
        assertThat(report(journals, reporting(lines.toArray(String[]::new)))).isEqualTo(1);
        assertThat(err).contains(t + ".country is missing");
    }

    @Test
    @Rulebook("TR-005")
    void aTradersCodesAreCheckedByTheirSchemes() {
        assertThat(Identifiers.isConcat(JEAN)).isTrue();
        assertThat(Identifiers.isConcat("GB19700101JO###LI###")).as("short names padded").isTrue();
        assertThat(Identifiers.isConcat("GB20000229ALEXAMARTI")).as("a leap day").isTrue();
        assertThat(Identifiers.isConcat("GB19000229ALEXAMARTI")).as("1900 had none").isFalse();
        assertThat(Identifiers.isConcat("GB19800013ALEXAMARTI")).isFalse();
        assertThat(Identifiers.isConcat("GB19800913ALEXAMART")).as("19 characters").isFalse();
        assertThat(Identifiers.isConcat("GB19800913ALEXAMARTIN")).as("21 characters").isFalse();
        assertThat(Identifiers.isConcat("GB19800913#####MARTI")).as("no first name").isFalse();
        assertThat(Identifiers.isConcat("GB19800913AL#XAMARTI")).as("# pads the end only").isFalse();
        assertThat(Identifiers.isConcat("gb19800913ALEXAMARTI")).isFalse();
        assertThat(Identifiers.isConcat("ZZ19800913ALEXAMARTI")).as("not a country").isFalse();
        assertThat(Identifiers.isConcat(null)).isFalse();
        assertThat(Identifiers.isNationalId("A")).isTrue();
        assertThat(Identifiers.isNationalId("A".repeat(35))).isTrue();
        assertThat(Identifiers.isNationalId("A".repeat(36))).isFalse();
        assertThat(Identifiers.isNationalId("")).isFalse();
        assertThat(Identifiers.isNationalId("AB-12")).isFalse();
        assertThat(Identifiers.isNationalId(null)).isFalse();
        assertThat(Identifiers.isAlgo("1")).isTrue();
        assertThat(Identifiers.isAlgo("A".repeat(50))).isTrue();
        assertThat(Identifiers.isAlgo("A".repeat(51))).isFalse();
        assertThat(Identifiers.isAlgo("")).isFalse();
        assertThat(Identifiers.isAlgo("vwap")).isFalse();
        assertThat(Identifiers.isAlgo(null)).isFalse();
        assertThat(Identifiers.isCountry("FR")).isTrue();
        assertThat(Identifiers.isCountry("XX")).isFalse();
        assertThat(Identifiers.isCountry("fr")).isFalse();
        assertThat(Identifiers.isCountry(null)).isFalse();
    }

    @Test
    @Rulebook("TR-005")
    void aTradersDescriptionNeverCarriesItsCode() {
        assertThat(ReportingData.Trader.person(JEAN, "CONCAT", "FR", true)).hasToString("Trader[person, CONCAT, FR]");
        assertThat(ReportingData.Trader.algo(VWAP, false)).hasToString("Trader[algorithm]");
    }
    private Path references(String... lines) throws IOException {
        return Files.write(directory.resolve("references-" + List.of(lines).hashCode() + ".txt"), List.of(lines));
    }

    private int cancel(Path journals, Path reporting, Path references, String... more) {
        List<String> args = new ArrayList<>(List.of("cancellations", journals.toString(), "--tick-size", "0.01",
                "--reporting", reporting.toString(), "--references", references.toString()));
        args.addAll(List.of(more));
        return run(args.toArray(String[]::new));
    }

    private int correct(Path journals, Path reporting, Path references, String... more) {
        List<String> args = new ArrayList<>(List.of("corrections", journals.toString(), "--tick-size", "0.01",
                "--reporting", reporting.toString(), "--references", references.toString()));
        args.addAll(List.of(more));
        return run(args.toArray(String[]::new));
    }

    private static List<String> statuses(Document document) {
        List<String> statuses = new ArrayList<>();
        NodeList txs = document.getDocumentElement().getElementsByTagNameNS(TransactionReports.NAMESPACE, "Tx");
        for (int i = 0; i < txs.getLength(); i++) {
            Element tx = (Element) txs.item(i);
            Element status = (Element) tx.getElementsByTagNameNS(TransactionReports.NAMESPACE, "*").item(0);
            if (status.getLocalName().equals("New") || status.getLocalName().equals("Cxl")) {
                statuses.add(status.getLocalName() + " " + text(status, "TxId") + " " + text(status, "ExctgPty"));
            }
        }
        return statuses;
    }

    @Test
    @Rulebook({"TR-006", "TR-004"})
    void aReportSentIsCancelledByItsReferenceAndExecutingEntityInTheOrderOfTheTrades() throws Exception {
        Path data = reporting();
        Path list = references("# sent on 2026-11-26, wrong price reported", "PTX0000000000000000009B", "",
                "  PTX0000000000000000004S  ");
        assertThat(cancel(directory, data, list)).isZero();
        assertThat(out).isEqualTo("""
                <?xml version="1.0" encoding="UTF-8"?>
                <Document xmlns="urn:iso:std:iso:20022:tech:xsd:auth.016.001.01">
                  <FinInstrmRptgTxRpt>
                    <Tx>
                      <Cxl>
                        <TxId>PTX0000000000000000004S</TxId>
                        <ExctgPty>5299000MEMBER1AAAA33</ExctgPty>
                        <SubmitgPty>5299000VENUE0000LB98</SubmitgPty>
                      </Cxl>
                    </Tx>
                    <Tx>
                      <Cxl>
                        <TxId>PTX0000000000000000009B</TxId>
                        <ExctgPty>5299000MEMBER2BBBB58</ExctgPty>
                        <SubmitgPty>5299000VENUE0000LB98</SubmitgPty>
                      </Cxl>
                    </Tx>
                  </FinInstrmRptgTxRpt>
                </Document>
                """);
        assertThat(parse(out).getDocumentElement().getNamespaceURI()).isEqualTo(TransactionReports.NAMESPACE);
        assertThat(err).isEqualTo("note: 2 report(s) cancelled\n");
        String first = out;
        assertThat(cancel(directory, data, references("PTX0000000000000000004S", "PTX0000000000000000009B")))
                .isZero();
        assertThat(out).as("the order of the trades, not of the list: the same bytes").isEqualTo(first);
        assertThat(cancel(directory, data, list)).isZero();
        assertThat(out).isEqualTo(first);
    }

    @Test
    @Rulebook("TR-006")
    void aByteOrderMarkBeforeTheFirstReferenceIsNotPartOfIt() throws Exception {
        Path list = Files.writeString(directory.resolve("references-bom.txt"),
                "\uFEFFPTX0000000000000000004S\nPTX0000000000000000009B\n", StandardCharsets.UTF_8);
        assertThat(cancel(directory, reporting(), list)).isZero();
        assertThat(statuses(parse(out))).containsExactly("Cxl PTX0000000000000000004S " + MEMBER1,
                "Cxl PTX0000000000000000009B " + MEMBER2);
        Path later = Files.writeString(directory.resolve("references-bom-later.txt"),
                "PTX0000000000000000009B\n\uFEFFPTX0000000000000000004S\n", StandardCharsets.UTF_8);
        assertThat(cancel(directory, reporting(), later)).as("only before the first line").isEqualTo(1);
        assertThat(err).contains("references line 2: this line is not");
    }

    @Test
    @Rulebook("TR-006")
    void aReferenceThatNamesNoReportSentRefusesTheWholeDocument() throws Exception {
        Path data = reporting();
        String[][] cases = {
                {"PTX0000000000000000004B", "references line 2: PTX0000000000000000004B is not the transaction "
                        + "reference number of a report", "member 2 is an investment firm: the venue sent nothing"},
                {"PTX0000000000000000005S", "line 2: PTX0000000000000000005S is not", "no trade 5"},
                {"AAPL0000000000000000004S", "references line 2: this line is not", "another instrument"},
                {"PTX0000000000000000004", "references line 2: this line is not", "a trade, not a side"},
                {"ptx0000000000000000004s", "references line 2: this line is not", "small letters"},
                {"PTX0000000000000000009S", "references line 2: PTX0000000000000000009S is already listed on line 1",
                        "listed twice"}};
        for (String[] c : cases) {
            String head = c[2].equals("listed twice") ? "PTX0000000000000000009S" : "PTX0000000000000000009B";
            assertThat(cancel(directory, data, references(head, c[0]))).as(c[2]).isEqualTo(1);
            assertThat(out).isEmpty();
            assertThat(err).as(c[2]).contains(c[1]);
        }
        assertThat(cancel(directory, data, references("# nothing yet", ""))).isEqualTo(1);
        assertThat(err).contains("the references list no transaction reference number (TR-006)");
        assertThat(cancel(directory, data, directory.resolve("absent.txt"))).isEqualTo(1);
        assertThat(err).contains("error: references:");
        assertThat(cancel(directory, reporting("instrument.symbol=AAPL"), references("PTX0000000000000000004S")))
                .isEqualTo(1);
        assertThat(err).contains("describe AAPL, the journal is PTX's");
    }

    @Test
    @Rulebook({"TR-006", "TR-005"})
    void aListedLineThatIsNotAReferenceIsNeverRepeated() throws Exception {
        Path journals = writeTraders();
        for (String code : List.of(JEAN, HANS, LUCA)) {
            assertThat(cancel(journals, traders(), references(code))).isEqualTo(1);
            assertThat(out).isEmpty();
            assertThat(err).contains("references line 1: this line is not").doesNotContain(code);
        }
        assertThat(cancel(journals, traders(), references("PTX0000000000000000004S"))).isZero();
        assertThat(out).as("a cancellation carries no trader").doesNotContain(JEAN, HANS, LUCA, VWAP, "Prsn");
        assertThat(err).doesNotContain(JEAN, HANS, LUCA);
    }

    @Test
    @Rulebook({"TR-007", "TR-004"})
    void aCorrectedReportIsCancelledAsSentThenReportedAnewUnderTheSameReference() throws Exception {
        Path submitted = reporting();
        Path fixed = reporting("member.1.lei=" + MEMBER1_FIXED);
        Path list = references("PTX0000000000000000009S", "PTX0000000000000000004S");
        assertThat(correct(directory, fixed, list, "--submitted", submitted.toString())).isZero();
        Document document = parse(out);
        assertThat(statuses(document)).containsExactly(
                "Cxl PTX0000000000000000004S " + MEMBER1, "New PTX0000000000000000004S " + MEMBER1_FIXED,
                "Cxl PTX0000000000000000009S " + MEMBER1, "New PTX0000000000000000009S " + MEMBER1_FIXED);
        Element anew = (Element) document.getElementsByTagNameNS(TransactionReports.NAMESPACE, "New").item(0);
        assertThat(text(anew, "Sellr/LEI")).isEqualTo(MEMBER1_FIXED);
        assertThat(text(anew, "TradPlcMtchgId")).isEqualTo("PTX0000000000000000004");
        assertThat(err).contains("note: 2 report(s) cancelled, 2 reported anew from the corrected reference data")
                .contains("trading capacity");
        String first = out;
        assertThat(correct(directory, fixed, list, "--submitted", submitted.toString())).isZero();
        assertThat(out).isEqualTo(first);

        assertThat(correct(directory, fixed, references("PTX0000000000000000004S"))).as("without --submitted, "
                + "the corrected data are taken as sent: the fixed LEI never was").isZero();
        assertThat(statuses(parse(out))).containsExactly("Cxl PTX0000000000000000004S " + MEMBER1_FIXED,
                "New PTX0000000000000000004S " + MEMBER1_FIXED);
        assertThat(correct(directory, fixed, references("PTX0000000000000000004S"), "--submitted",
                reporting("instrument.symbol=AAPL").toString())).isEqualTo(1);
        assertThat(err).contains("describe AAPL, the journal is PTX's");
    }

    @Test
    @Rulebook("TR-007")
    void aMemberNowMarkedAnInvestmentFirmIsOnlyCancelled() throws Exception {
        assertThat(correct(directory, reporting("member.1.investment-firm=true"),
                references("PTX0000000000000000004S"), "--submitted", reporting().toString())).isZero();
        assertThat(statuses(parse(out))).containsExactly("Cxl PTX0000000000000000004S " + MEMBER1);
        assertThat(err).isEqualTo("note: 1 report(s) cancelled, 0 reported anew from the corrected reference data "
                + "(TR-007)\n");
    }

    @Test
    @Rulebook({"TR-007", "TR-005"})
    void correctedTraderDataGiveTheCorrectedReportAndNoCodeInAMessage() throws Exception {
        Path journals = writeTraders();
        List<String> before = TRADERS.stream().filter(line -> !line.startsWith("member.4.trader.1.")).toList();
        List<String> withAlgo = new ArrayList<>(before);
        withAlgo.add("member.4.trader.1.algo=" + VWAP);
        Path submitted = reporting(withAlgo.toArray(String[]::new));
        Path list = references("PTX0000000000000000008B", "PTX0000000000000000004S");
        assertThat(correct(journals, traders(), list, "--submitted", submitted.toString())).isZero();
        assertThat(out).isEqualTo(golden("rts22-corrections.xml"));
        assertThat(err).doesNotContain(JEAN, HANS, LUCA);

        List<String> broken = new ArrayList<>(before);
        broken.add("member.4.trader.1.person=" + HANS);
        assertThat(correct(journals, reporting(broken.toArray(String[]::new)), list, "--submitted",
                submitted.toString())).as("the corrected data are checked as for a new report").isEqualTo(1);
        assertThat(out).isEmpty();
        assertThat(err).contains("member.4.trader.1.scheme is missing").doesNotContain(HANS);
    }

    @Test
    @Rulebook({"TR-007", "TR-003"})
    void whatTheCorrectionsLeaveOutIsOfTheListedReportsOnly() throws Exception {
        Path journals = writeTraders();
        assertThat(correct(journals, traders(), references("PTX0000000000000000004S"))).isZero();
        assertThat(err).as("trader 7 decided and executed: the other sides' traders are not corrected")
                .contains("note: 1 report(s) cancelled, 1 reported anew", "trading capacity")
                .doesNotContain(TransactionReports.NOT_HELD_EXECUTION, TransactionReports.NOT_HELD_DECISION);
        assertThat(correct(journals, traders(), references("PTX0000000000000000004S", "PTX0000000000000000006B")))
                .isZero();
        assertThat(err).as("member 3 entered its order itself, trader 0")
                .contains(TransactionReports.NOT_HELD_EXECUTION, TransactionReports.NOT_HELD_DECISION);
    }

    @Test
    void theCancellingModesTakeOnlyTheirOwnOptions() throws Exception {
        Path data = reporting();
        Path list = references("PTX0000000000000000004S");
        assertThat(run("transactions", directory.toString(), "--tick-size", "0.01", "--reporting", data.toString(),
                "--references", list.toString())).isEqualTo(2);
        assertThat(err).contains("--references is for cancellations and corrections only");
        assertThat(run("cancellations", directory.toString(), "--tick-size", "0.01", "--reporting",
                data.toString())).isEqualTo(2);
        assertThat(err).contains("cancellations needs --references");
        assertThat(run("corrections", directory.toString(), "--tick-size", "0.01", "--references",
                list.toString())).isEqualTo(2);
        assertThat(err).contains("corrections needs --reporting");
        assertThat(cancel(directory, data, list, "--submitted", data.toString())).isEqualTo(2);
        assertThat(err).contains("--submitted is for corrections only");
        assertThat(cancel(directory, data, list, "--fees", "maker=0,taker=0,auction=0")).isEqualTo(2);
        assertThat(err).contains("--fees and --currency-scale are not for cancellations");
        assertThat(correct(directory, data, list, "--submitted", directory.resolve("absent").toString()))
                .isEqualTo(1);
        assertThat(err).contains("error: reporting data:");
    }
}
