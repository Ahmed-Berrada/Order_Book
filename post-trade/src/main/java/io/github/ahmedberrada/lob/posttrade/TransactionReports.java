package io.github.ahmedberrada.lob.posttrade;

import io.github.ahmedberrada.lob.core.Side;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Transaction reports (MiFIR art. 26, RTS 22) of the venue's trades, for its members that are not investment firms
 * and so do not report themselves (art. 26(5)): one report per side of a trade (TR-001), as an ISO 20022
 * {@code auth.016.001.01} document.
 *
 * <p>The venue fills only what it knows (TR-003): who executed (the member's LEI, also as buyer or seller: dealing
 * for its own account, the usual case of a member that is not an investment firm), who submits (the venue), the
 * counterparty of an anonymous order book (the CCP's LEI if trades are cleared, else the venue's MIC), the date and
 * time to the microsecond, the quantity, the price and its currency, the venue, its trade ID and the ISIN; and, for a
 * side entered by a trader other than 0, who executed it within the firm and, if the trader's reference data say so,
 * who decided it (TR-005). What it does not hold, it leaves out rather than guesses: the member's client and decision
 * makers, its trading capacity, the short-selling indicator, waivers and the other fields a member supplies. Some of
 * these are mandatory in ESMA's schema: a document is a draft that becomes a valid report once the member's data is
 * added.
 *
 * <p>A report sent is cancelled by its transaction reference number, which the journal alone forms (TR-001), so the
 * same journals always give the same one; it is corrected by its cancellation and a new report from corrected
 * reference data (TR-006, TR-007).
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
            "waiver, short selling, OTC post-trade and commodity derivative indicators (fields 61 to 64)",
            "securities financing transaction indicator (field 65, mandatory)");

    /** Left out of the sides of trader 0, the member itself, which has no trader data (TR-005). */
    static final String NOT_HELD_EXECUTION = "execution within the firm of the sides entered by the member itself, "
            + "trader 0 (fields 59, 60)";

    /** Left out of the sides whose trader's reference data do not mark it as the decision maker (TR-005). */
    static final String NOT_HELD_DECISION = "investment decision within the firm of the sides of trader 0 or of a "
            + "trader not marked investment-decision=true (fields 57, 58)";

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private TransactionReports() {
    }

    /**
     * The report document of these records, in their order: deterministic, the same records give the same bytes
     * (TR-004).
     *
     * @throws IllegalArgumentException if a member that traded has no reference data (TR-002), or one of its traders
     *                                  other than 0 has none (TR-005)
     */
    static String document(List<TradeRecord> records, ReportingData data) {
        return wrap(reports(records, data).values().stream().map(Report::xml).toList());
    }

    /**
     * The cancellation of the reports these references name (TR-006), as the journals and the reference data as
     * submitted gave them; with corrected reference data, each cancellation followed by the report anew (TR-007). In
     * the order of the trades, whatever the order of the list (TR-004).
     *
     * @param references the lines of the list: one transaction reference number per line, blank lines and lines
     *                   starting with {@code #} ignored, as is a byte order mark before the first
     * @param corrected  the corrected reference data, or null for cancellations only
     * @throws IllegalArgumentException if a line names no report of the submitted data, a reference is listed twice,
     *                                  or the list names none; never repeating a line that is not a reference
     */
    static String cancellations(List<TradeRecord> records, ReportingData submitted, ReportingData corrected,
            List<String> references) {
        Map<String, Report> sent = reports(records, submitted);
        Map<String, Integer> listed = new HashMap<>();
        String form = Pattern.quote(submitted.symbol()) + "[0-9]{19}[BS]";
        for (int i = 0; i < references.size(); i++) {
            String reference = entry(references, i);
            if (reference.isEmpty()) {
                continue;
            }
            int line = i + 1;
            if (!sent.containsKey(reference)) {
                throw new IllegalArgumentException("references line " + line + ": "
                        + (reference.matches(form) ? reference : "this line") + " is not the transaction reference "
                        + "number of a report of these journals and reporting data (TR-006)");
            }
            Integer first = listed.putIfAbsent(reference, line);
            if (first != null) {
                throw new IllegalArgumentException("references line " + line + ": " + reference + " is already "
                        + "listed on line " + first + " (TR-006)");
            }
        }
        if (listed.isEmpty()) {
            throw new IllegalArgumentException("the references list no transaction reference number (TR-006)");
        }
        Map<String, Report> anew = corrected == null ? Map.of() : reports(records, corrected);
        List<String> blocks = new ArrayList<>();
        for (Report report : sent.values()) {
            if (listed.containsKey(report.reference())) {
                blocks.add(cancellation(report));
                Report again = anew.get(report.reference());
                if (again != null) {                     // none if the member is now marked an investment firm
                    blocks.add(again.xml());
                }
            }
        }
        return wrap(blocks);
    }

    /**
     * The records whose reports these references name, in their order: those a cancellation or correction is about,
     * whatever else the journals hold (TR-006, TR-007).
     */
    static List<TradeRecord> listed(List<TradeRecord> records, List<String> references) {
        Set<String> listed = new HashSet<>();
        for (int i = 0; i < references.size(); i++) {
            listed.add(entry(references, i));
        }
        return records.stream()
                .filter(r -> listed.contains(tradeCode(r) + (r.side() == Side.BUY ? "B" : "S")))
                .toList();
    }

    /**
     * Line {@code i} of a references list, stripped: empty if blank or a comment. A byte order mark before the first
     * line, which some editors write in UTF-8, is not part of it.
     */
    private static String entry(List<String> references, int i) {
        String line = references.get(i);
        if (i == 0 && line.startsWith("\uFEFF")) {
            line = line.substring(1);
        }
        line = line.strip();
        return line.startsWith("#") ? "" : line;
    }

    /** A report as written: its reference, executing and submitting entities (TR-006), and its XML. */
    private record Report(String reference, String executingEntity, String submittingEntity, String xml) {
    }

    /** RTS 22 field 1 {@code CANC}: the reference, executing and submitting entities of the report sent (TR-006). */
    private static String cancellation(Report report) {
        return "    <Tx>\n      <Cxl>\n"
                + "        <TxId>" + report.reference() + "</TxId>\n"
                + "        <ExctgPty>" + report.executingEntity() + "</ExctgPty>\n"
                + "        <SubmitgPty>" + report.submittingEntity() + "</SubmitgPty>\n"
                + "      </Cxl>\n    </Tx>\n";
    }

    /** The document of these transactions; none, not an empty one, without any (TR-003). */
    private static String wrap(List<String> blocks) {
        if (blocks.isEmpty()) {
            return "";
        }
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<Document xmlns=\"").append(NAMESPACE).append("\">\n  <FinInstrmRptgTxRpt>\n");
        blocks.forEach(xml::append);
        return xml.append("  </FinInstrmRptgTxRpt>\n</Document>\n").toString();
    }

    /** The new reports of these records by reference, in their order (TR-001, TR-003, TR-005). */
    private static Map<String, Report> reports(List<TradeRecord> records, ReportingData data) {
        Map<String, Report> reports = new LinkedHashMap<>();
        for (TradeRecord record : records) {
            ReportingData.Member member = data.members().get(record.memberId());
            if (member == null) {
                throw new IllegalArgumentException("member " + record.memberId() + " traded but has no LEI in the "
                        + "reporting data (TR-002)");
            }
            if (member.investmentFirm()) {
                continue;                                         // it reports its own transactions (TR-001)
            }
            ReportingData.Trader trader = trader(record, member);
            String self = party(member.lei(), null);
            String other = data.ccpLei().map(lei -> party(lei, null)).orElse(party(null, data.mic()));
            boolean buys = record.side() == Side.BUY;
            String trade = tradeCode(record);
            String reference = trade + (buys ? "B" : "S");
            StringBuilder xml = new StringBuilder("    <Tx>\n      <New>\n")
                    .append("        <TxId>").append(reference).append("</TxId>\n")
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
                    .append("        <FinInstrm><Id>").append(data.isin()).append("</Id></FinInstrm>\n");
            if (trader != null && trader.investmentDecision()) {
                xml.append("        <InvstmtDcsnPrsn>").append(withinFirm(trader)).append("</InvstmtDcsnPrsn>\n");
            }
            if (trader != null) {
                xml.append("        <ExctgPrsn>").append(withinFirm(trader)).append("</ExctgPrsn>\n");
            }
            xml.append("      </New>\n    </Tx>\n");
            reports.put(reference, new Report(reference, member.lei(), data.venueLei(), xml.toString()));
        }
        return reports;
    }

    /**
     * The fields the venue left out of the reports of these records: {@link #NOT_HELD}, and fields 57 to 60 where a
     * reported side's trader did not fill them (TR-003, TR-005). Never a trader's code.
     */
    static List<String> leftOut(List<TradeRecord> records, ReportingData data) {
        boolean execution = false;
        boolean decision = false;
        for (TradeRecord record : records) {
            ReportingData.Member member = data.members().get(record.memberId());
            if (member == null || member.investmentFirm()) {
                continue;
            }
            ReportingData.Trader trader = member.traders().get(record.traderId());
            execution |= trader == null;
            decision |= trader == null || !trader.investmentDecision();
        }
        int indicators = NOT_HELD.size() - 2;                  // fields 61 to 65 follow 57 to 60: in field order
        List<String> fields = new ArrayList<>(NOT_HELD.subList(0, indicators));
        if (decision) {
            fields.add(NOT_HELD_DECISION);
        }
        if (execution) {
            fields.add(NOT_HELD_EXECUTION);
        }
        fields.addAll(NOT_HELD.subList(indicators, NOT_HELD.size()));
        return fields;
    }

    /**
     * The trader of a reported side: null for trader 0, the member itself (TR-005).
     *
     * @throws IllegalArgumentException for another trader with no reference data; named by its IDs only
     */
    private static ReportingData.Trader trader(TradeRecord record, ReportingData.Member member) {
        if (record.traderId() == 0) {
            return null;
        }
        ReportingData.Trader trader = member.traders().get(record.traderId());
        if (trader == null) {
            throw new IllegalArgumentException("trader " + record.traderId() + " of member " + record.memberId()
                    + " traded but has no reference data: a person or an algo (TR-005)");
        }
        return trader;
    }

    /** RTS 22 fields 57 and 58, or 59 and 60: a person with the country of its branch, or an algorithm (TR-005). */
    private static String withinFirm(ReportingData.Trader trader) {
        if (trader.isAlgo()) {
            return "<Algo>" + trader.code() + "</Algo>";
        }
        String scheme = trader.scheme().equals("CONCAT") ? "<Prtry>CONCAT</Prtry>" : "<Cd>" + trader.scheme() + "</Cd>";
        return "<Prsn><CtryOfBrnch>" + trader.country() + "</CtryOfBrnch><Othr><Id>" + trader.code() + "</Id><SchmeNm>"
                + scheme + "</SchmeNm></Othr></Prsn>";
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
