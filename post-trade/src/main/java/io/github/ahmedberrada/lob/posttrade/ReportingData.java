package io.github.ahmedberrada.lob.posttrade;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What transaction reports need that the journals do not hold (TR-002, TR-005): the venue's and its members' legal
 * entity identifiers, the venue's MIC, the instrument's ISIN and currency, which members report for themselves, and
 * who each trader of a member is. It is reference data the venue keeps, given to the tool as a properties file:
 *
 * <pre>
 * venue.lei=…            the venue's LEI: the submitting entity
 * venue.mic=…            the venue's MIC (ISO 10383)
 * venue.ccp-lei=…        optional: the central counterparty's LEI, if trades are cleared
 * instrument.symbol=…    the symbol of the instrument these data describe: its journal must be that instrument's
 * instrument.isin=…      the instrument's ISIN (ISO 6166)
 * instrument.currency=…  the currency of its prices (ISO 4217)
 * member.&lt;id&gt;.lei=…     each member's LEI
 * member.&lt;id&gt;.investment-firm=true|false   true: the member reports its own transactions (MiFIR art. 26(5))
 * member.&lt;id&gt;.trader.&lt;t&gt;.person=…    trader t (not 0) is a person, under this code (RTS 22 field 59)
 * member.&lt;id&gt;.trader.&lt;t&gt;.scheme=CONCAT|NIDN|CCPT   the code's scheme
 * member.&lt;id&gt;.trader.&lt;t&gt;.country=…   the country of the person's branch (ISO 3166-1 alpha-2, field 60)
 * member.&lt;id&gt;.trader.&lt;t&gt;.algo=…      or: trader t is an algorithm, under this code
 * member.&lt;id&gt;.trader.&lt;t&gt;.investment-decision=true|false   true: it also decides (fields 57, 58)
 * </pre>
 *
 * A person's code is personal data: no message names it, only the member's and trader's IDs (TR-005).
 */
record ReportingData(String venueLei, String mic, Optional<String> ccpLei, String symbol, String isin,
        String currency, Map<Long, Member> members) {

    /** A member's reference data, with its traders by ID (TR-005); trader 0 is the member itself and has none. */
    record Member(String lei, boolean investmentFirm, Map<Long, Trader> traders) {

        Member {
            traders = Map.copyOf(traders);
        }

        /** A member without trader data. */
        Member(String lei, boolean investmentFirm) {
            this(lei, investmentFirm, Map.of());
        }
    }

    /**
     * Who a trader is (TR-005): a person, under a code of a scheme ({@code CONCAT}, {@code NIDN} or {@code CCPT}),
     * with the country of its branch; or an algorithm, under its code, with no scheme or country.
     *
     * @param investmentDecision whether it also takes the investment decision (RTS 22 fields 57, 58)
     */
    record Trader(String code, String scheme, String country, boolean investmentDecision) {

        static final Set<String> SCHEMES = Set.of("CONCAT", "NIDN", "CCPT");

        static Trader person(String code, String scheme, String country, boolean investmentDecision) {
            return new Trader(code, scheme, country, investmentDecision);
        }

        static Trader algo(String code, boolean investmentDecision) {
            return new Trader(code, null, null, investmentDecision);
        }

        boolean isAlgo() {
            return scheme == null;
        }

        /** Never the code: a person's is personal data. */
        @Override
        public String toString() {
            return isAlgo() ? "Trader[algorithm]" : "Trader[person, " + scheme + ", " + country + "]";
        }
    }

    ReportingData {
        require(Identifiers.isLei(venueLei), "venue.lei is not an LEI: " + venueLei);
        require(Identifiers.isMic(mic), "venue.mic is not a MIC: " + mic);
        require(ccpLei.isEmpty() || Identifiers.isLei(ccpLei.get()), "venue.ccp-lei is not an LEI: " + ccpLei);
        require(symbol != null && !symbol.isBlank(), "instrument.symbol is missing");
        require(Identifiers.isIsin(isin), "instrument.isin is not an ISIN: " + isin);
        require(Identifiers.isCurrency(currency), "instrument.currency is not a currency: " + currency);
        members = Map.copyOf(members);
        members.forEach((id, member) -> {
            require(Identifiers.isLei(member.lei()), "member." + id + ".lei is not an LEI: " + member.lei());
            member.traders().forEach((t, trader) -> check("member." + id + ".trader." + t, t, trader));
        });
    }

    /** A trader's codes against their standards, named by its key only: never by the code (TR-005). */
    private static void check(String prefix, long id, Trader trader) {
        require(id > 0, prefix + ": trader 0 is the member itself and has no trader data");
        if (trader.isAlgo()) {
            require(Identifiers.isAlgo(trader.code()), prefix + ".algo is not 1 to 50 capital letters and digits");
            return;
        }
        require(Trader.SCHEMES.contains(trader.scheme()), prefix + ".scheme must be CONCAT, NIDN or CCPT");
        require(trader.scheme().equals("CONCAT") ? Identifiers.isConcat(trader.code())
                : Identifiers.isNationalId(trader.code()), prefix + ".person is not a valid " + trader.scheme()
                        + " code" + (trader.scheme().equals("CONCAT") ? " (nationality, birth date YYYYMMDD, first "
                                + "name and surname in 5 capital letters each, padded with #)"
                                : " (1 to 35 capital letters and digits)"));
        require(Identifiers.isCountry(trader.country()), prefix + ".country is not an ISO 3166 country code");
    }

    static ReportingData load(Path file) throws IOException {
        Properties properties = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(in);
        }
        Map<Long, Member> members = new TreeMap<>();
        Set<String> traders = new TreeSet<>();
        String id = "(0|[1-9]\\d{0,17})";                    // no leading zeros: one spelling per member
        for (String key : properties.stringPropertyNames()) {
            if (key.matches("member\\." + id + "\\.lei")) {
                String prefix = key.substring(0, key.length() - ".lei".length());
                String firm = properties.getProperty(prefix + ".investment-firm", "false").strip();
                require(firm.equals("true") || firm.equals("false"),
                        prefix + ".investment-firm must be true or false: " + firm);
                members.put(Long.parseLong(prefix.substring("member.".length())),
                        new Member(properties.getProperty(key).strip(), Boolean.parseBoolean(firm)));
            } else if (key.matches("member\\." + id + "\\.investment-firm")) {
                require(properties.getProperty(key.replace(".investment-firm", ".lei")) != null,
                        key + " is given for a member with no LEI");
            } else if (key.matches("member\\." + id + "\\.trader\\." + id
                    + "\\.(person|scheme|country|algo|investment-decision)")) {
                String prefix = key.substring(0, key.lastIndexOf('.'));
                require(properties.getProperty(prefix.substring(0, prefix.indexOf(".trader.")) + ".lei") != null,
                        prefix + " is given for a member with no LEI");
                traders.add(prefix);
            } else if (!key.matches("venue\\.(lei|mic|ccp-lei)|instrument\\.(symbol|isin|currency)")) {
                throw new IllegalArgumentException("unknown reporting data: " + key);
            }
        }
        Map<Long, Map<Long, Trader>> byMember = new HashMap<>();
        for (String prefix : traders) {
            String[] parts = prefix.split("\\.");                 // member, m, trader, t
            byMember.computeIfAbsent(Long.parseLong(parts[1]), m -> new TreeMap<>())
                    .put(Long.parseLong(parts[3]), trader(properties, prefix));
        }
        byMember.forEach((m, its) -> members.computeIfPresent(m,
                (k, member) -> new Member(member.lei(), member.investmentFirm(), its)));
        return new ReportingData(get(properties, "venue.lei"), get(properties, "venue.mic"),
                Optional.ofNullable(properties.getProperty("venue.ccp-lei")).map(String::strip),
                get(properties, "instrument.symbol"), get(properties, "instrument.isin"),
                get(properties, "instrument.currency"), members);
    }

    /** A trader's keys: a person or an algorithm, exactly one (TR-005). */
    private static Trader trader(Properties properties, String prefix) {
        String person = optional(properties, prefix + ".person");
        String algo = optional(properties, prefix + ".algo");
        String scheme = optional(properties, prefix + ".scheme");
        String country = optional(properties, prefix + ".country");
        String decision = properties.getProperty(prefix + ".investment-decision", "false").strip();
        require(decision.equals("true") || decision.equals("false"),
                prefix + ".investment-decision must be true or false");
        require((person == null) != (algo == null), prefix + " needs either a person or an algo, exactly one");
        if (algo != null) {
            require(scheme == null && country == null, prefix + ".scheme and .country are for a person, not an algo");
            return Trader.algo(algo, Boolean.parseBoolean(decision));
        }
        require(scheme != null, prefix + ".scheme is missing");
        require(country != null, prefix + ".country is missing");
        return Trader.person(person, scheme, country, Boolean.parseBoolean(decision));
    }

    private static String optional(Properties properties, String key) {
        String value = properties.getProperty(key);
        return value == null ? null : value.strip();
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
