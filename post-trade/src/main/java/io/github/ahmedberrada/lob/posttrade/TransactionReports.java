package io.github.ahmedberrada.lob.posttrade;

import io.github.ahmedberrada.lob.core.Side;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Transaction reports (MiFIR art. 26, RTS 22) of the venue's trades, for its members that are not investment firms
 * and so do not report themselves (art. 26(5)): one report per side of a trade (TR-001), as an ISO 20022
 * {@code auth.016.001.01} document.
 *
 * <p>The venue fills only what it knows (TR-003): who executed (the member's LEI, also as buyer or seller: dealing
 * for its own account, the usual case of a member that is not an investment firm), who submits (the venue), the
 * counterparty of an anonymous order book (the CCP's LEI if trades are cleared, else the venue's MIC), the date and
 * time to the microsecond, the quantity, the price and its currency, the venue, its trade ID and the ISIN. What it
 * does not hold, it leaves out rather than guesses: the member's client and decision makers, its trading capacity,
 * the short-selling indicator, waivers and the other fields a member supplies. Some of these are mandatory in ESMA's
 * schema: a document is a draft that becomes a valid report once the member's data is added.
 */
final class TransactionReports {

    static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:auth.016.001.01";

    /**
     * The RTS 22 fields the venue cannot fill from what it holds: the member must supply them (TR-003). Some are
     * mandatory in ESMA's schema, so a report becomes valid only once they are added.
     */
    static final List<String> NOT_HELD = List.of(
            "the member's client, where it acts for one: the buyer or seller is then the client, not the member "
                    + "(fields 7 to 11, 16 to 20)",
            "buyer and seller decision makers (fields 12 to 15, 21 to 24)",
            "transmission of order indicator and transmitting firms (fields 25 to 27, mandatory)",
            "trading capacity (field 29, mandatory)",
            "country of the branch membership (field 37)",
            "investment decision and execution within the firm (fields 57 to 60)",
            "waiver, short selling, OTC post-trade and commodity derivative indicators (fields 61 to 64)",
            "securities financing transaction indicator (field 65, mandatory)");

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private TransactionReports() {
    }

    /**
     * The report document of these records, in their order: deterministic, the same records give the same bytes
     * (TR-004).
     *
     * @throws IllegalArgumentException if a member that traded has no reference data (TR-002)
     */
    static String document(List<TradeRecord> records, ReportingData data) {
        int reports = 0;
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<Document xmlns=\"").append(NAMESPACE).append("\">\n  <FinInstrmRptgTxRpt>\n");
        for (TradeRecord record : records) {
            ReportingData.Member member = data.members().get(record.memberId());
            if (member == null) {
                throw new IllegalArgumentException("member " + record.memberId() + " traded but has no LEI in the "
                        + "reporting data (TR-002)");
            }
            if (member.investmentFirm()) {
                continue;                                         // it reports its own transactions (TR-001)
            }
            String self = party(member.lei(), null);
            String other = data.ccpLei().map(lei -> party(lei, null)).orElse(party(null, data.mic()));
            boolean buys = record.side() == Side.BUY;
            String trade = tradeCode(record);
            reports++;
            xml.append("    <Tx>\n      <New>\n")
                    .append("        <TxId>").append(trade).append(buys ? "B" : "S").append("</TxId>\n")
                    .append("        <ExctgPty>").append(member.lei()).append("</ExctgPty>\n")
                    .append("        <InvstmtPtyInd>false</InvstmtPtyInd>\n")
                    .append("        <SubmitgPty>").append(data.venueLei()).append("</SubmitgPty>\n")
                    .append("        <Buyr>").append(buys ? self : other).append("</Buyr>\n")
                    .append("        <Sellr>").append(buys ? other : self).append("</Sellr>\n")
                    .append("        <Tx>\n")
                    .append("          <TradDt>").append(TIME.format(record.timestamp())).append("</TradDt>\n")
                    .append("          <Qty><Unit>").append(record.quantity()).append("</Unit></Qty>\n")
                    .append("          <Pric><Pric><MntryVal><Amt Ccy=\"").append(data.currency()).append("\">")
                    .append(record.price().toPlainString()).append("</Amt></MntryVal></Pric></Pric>\n")
                    .append("          <TradVn>").append(data.mic()).append("</TradVn>\n")
                    .append("          <TradPlcMtchgId>").append(trade).append("</TradPlcMtchgId>\n")
                    .append("        </Tx>\n")
                    .append("        <FinInstrm><Id>").append(data.isin()).append("</Id></FinInstrm>\n")
                    .append("      </New>\n    </Tx>\n");
        }
        if (reports == 0) {
            return "";                                           // nothing to report: no document, not an empty one
        }
        return xml.append("  </FinInstrmRptgTxRpt>\n</Document>\n").toString();
    }

    /**
     * A trade's code in fields 2 and 3, which allow only capital letters and digits: the symbol, then the event
     * sequence in 19 digits, so that no two trades share a code whatever their symbols (TR-001).
     *
     * @throws IllegalArgumentException for a symbol that is not letters and digits only (TR-002)
     */
    static String tradeCode(TradeRecord record) {
        if (!record.instrument().matches("[A-Z0-9]{1,16}")) {
            throw new IllegalArgumentException("the symbol " + record.instrument() + " is not capital letters and "
                    + "digits only, as transaction reference numbers must be (TR-002)");
        }
        String sequence = record.tradeId().substring(record.tradeId().lastIndexOf('-') + 1);
        return record.instrument() + "0".repeat(Math.max(0, 19 - sequence.length())) + sequence;
    }

    private static String party(String lei, String mic) {
        return lei != null ? "<AcctOwnr><Id><LEI>" + lei + "</LEI></Id></AcctOwnr>"
                : "<AcctOwnr><Id><MIC>" + mic + "</MIC></Id></AcctOwnr>";
    }
}
