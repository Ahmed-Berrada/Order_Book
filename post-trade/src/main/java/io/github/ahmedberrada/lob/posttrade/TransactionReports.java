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
 * <p>The venue fills only what it knows (TR-003): who executed (the member's LEI), who submits (the venue), the
 * counterparty of an anonymous order book (the CCP's LEI if trades are cleared, else the venue's MIC), the date and
 * time to the microsecond, the quantity, the price and its currency, the venue, its trade ID and the ISIN. What it
 * does not hold, it leaves out rather than guesses: the member's client and decision makers, its trading capacity,
 * the short-selling indicator, waivers and the other fields a member supplies.
 */
final class TransactionReports {

    static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:auth.016.001.01";

    /** The RTS 22 fields the venue cannot fill from what it holds: the member must supply them (TR-003). */
    static final List<String> NOT_HELD = List.of(
            "buyer and seller decision makers (fields 12 to 15, 21 to 24)",
            "the member's client, where it acts for one (fields 7 to 11, 16 to 20)",
            "trading capacity (field 29)",
            "investment decision and execution within the firm (fields 57 to 60)",
            "short selling indicator (field 62)",
            "waiver, OTC post-trade and commodity derivative indicators (fields 61, 63 to 65)");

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
            xml.append("    <Tx>\n      <New>\n")
                    .append("        <TxId>").append(record.tradeId()).append(buys ? "-B" : "-S").append("</TxId>\n")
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
                    .append("          <TradPlcMtchgId>").append(record.tradeId()).append("</TradPlcMtchgId>\n")
                    .append("        </Tx>\n")
                    .append("        <FinInstrm><Id>").append(data.isin()).append("</Id></FinInstrm>\n")
                    .append("      </New>\n    </Tx>\n");
        }
        return xml.append("  </FinInstrmRptgTxRpt>\n</Document>\n").toString();
    }

    private static String party(String lei, String mic) {
        return lei != null ? "<AcctOwnr><Id><LEI>" + lei + "</LEI></Id></AcctOwnr>"
                : "<AcctOwnr><Id><MIC>" + mic + "</MIC></Id></AcctOwnr>";
    }
}
