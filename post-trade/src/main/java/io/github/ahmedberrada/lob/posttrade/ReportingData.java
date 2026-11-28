package io.github.ahmedberrada.lob.posttrade;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;

/**
 * What transaction reports need that the journals do not hold (TR-002): the venue's and its members' legal entity
 * identifiers, the venue's MIC, the instrument's ISIN and currency, and which members report for themselves. It is
 * reference data the venue keeps, given to the tool as a properties file:
 *
 * <pre>
 * venue.lei=…            the venue's LEI: the submitting entity
 * venue.mic=…            the venue's MIC (ISO 10383)
 * venue.ccp-lei=…        optional: the central counterparty's LEI, if trades are cleared
 * instrument.isin=…      the instrument's ISIN (ISO 6166)
 * instrument.currency=…  the currency of its prices (ISO 4217)
 * member.&lt;id&gt;.lei=…     each member's LEI
 * member.&lt;id&gt;.investment-firm=true|false   true: the member reports its own transactions (MiFIR art. 26(5))
 * </pre>
 */
record ReportingData(String venueLei, String mic, Optional<String> ccpLei, String isin, String currency,
        Map<Long, Member> members) {

    /** A member's reference data. */
    record Member(String lei, boolean investmentFirm) {
    }

    ReportingData {
        require(Identifiers.isLei(venueLei), "venue.lei is not an LEI: " + venueLei);
        require(Identifiers.isMic(mic), "venue.mic is not a MIC: " + mic);
        require(ccpLei.isEmpty() || Identifiers.isLei(ccpLei.get()), "venue.ccp-lei is not an LEI: " + ccpLei);
        require(Identifiers.isIsin(isin), "instrument.isin is not an ISIN: " + isin);
        require(Identifiers.isCurrency(currency), "instrument.currency is not a currency: " + currency);
        members = Map.copyOf(members);
        members.forEach((id, member) -> require(Identifiers.isLei(member.lei()),
                "member." + id + ".lei is not an LEI: " + member.lei()));
    }

    static ReportingData load(Path file) throws IOException {
        Properties properties = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(in);
        }
        Map<Long, Member> members = new TreeMap<>();
        for (String key : properties.stringPropertyNames()) {
            if (key.matches("member\\.\\d{1,18}\\.lei")) {
                long id = Long.parseLong(key.substring("member.".length(), key.length() - ".lei".length()));
                String firm = properties.getProperty("member." + id + ".investment-firm", "false").strip();
                require(firm.equals("true") || firm.equals("false"),
                        "member." + id + ".investment-firm must be true or false: " + firm);
                members.put(id, new Member(properties.getProperty(key).strip(), Boolean.parseBoolean(firm)));
            } else if (!key.matches("venue\\.(lei|mic|ccp-lei)|instrument\\.(isin|currency)"
                    + "|member\\.\\d{1,18}\\.investment-firm")) {
                throw new IllegalArgumentException("unknown reporting data: " + key);
            }
        }
        return new ReportingData(get(properties, "venue.lei"), get(properties, "venue.mic"),
                Optional.ofNullable(properties.getProperty("venue.ccp-lei")).map(String::strip),
                get(properties, "instrument.isin"), get(properties, "instrument.currency"), members);
    }

    private static String get(Properties properties, String key) {
        String value = properties.getProperty(key);
        require(value != null, key + " is missing");
        return value.strip();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
