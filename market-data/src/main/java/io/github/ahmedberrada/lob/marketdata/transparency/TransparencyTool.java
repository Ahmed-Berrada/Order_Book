package io.github.ahmedberrada.lob.marketdata.transparency;

import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.EventJournal;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Writes the post-trade publications of one instrument from its journals, for audit (TT-009): every trade as the
 * venue made or makes it public, with its publication time and flags. Read-only and repeatable: the same journals
 * and arguments give byte-identical output, whatever the day it runs.
 *
 * <pre>
 * lob-transparency publications &lt;instrument-directory&gt; --tick-size &lt;value&gt; --mic &lt;MIC&gt;
 *     [--currency &lt;ISO 4217&gt;] [--isin &lt;ISIN&gt;] [--large-in-scale &lt;minimum&gt;:&lt;deferral&gt;,...]
 *     [--time-zone &lt;zone&gt;] [--trading-day-end &lt;HH:mm&gt;] [--date &lt;yyyy-MM-dd&gt;]
 *     [--from &lt;yyyy-MM-dd&gt; [--large-in-scale ...] [--time-zone ...] [--trading-day-end ...]]...
 * </pre>
 *
 * Each {@code --from} starts the settings in force from that date, as the venue's dated changes do (TT-007): the
 * {@code --large-in-scale}, {@code --time-zone} and {@code --trading-day-end} after it apply from then, the others
 * stay as before it. Prints CSV on standard output, in the order the trades became public; {@code --date} keeps
 * those made public on that date in the venue's time zone. Exit codes: 0 success; 1 unreadable journal; 2 usage
 * error.
 */
public final class TransparencyTool {

    static final int OK = 0;
    static final int FAILED = 1;
    static final int USAGE = 2;

    /** Columns of the file. */
    public static final String HEADER = "publication_time_utc,trade_time_utc,transaction_id,instrument_id_type,"
            + "instrument_id,price,currency,quantity,venue,flags";

    /** Always six fractional digits: the journal's microseconds (RTS 25), in a fixed width a parser can rely on. */
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private static final String USAGE_TEXT = "usage: lob-transparency publications <instrument-directory> "
            + "--tick-size <value> --mic <MIC> [--currency <code>] [--isin <ISIN>] "
            + "[--large-in-scale <minimum>:<deferral>,...] [--time-zone <zone>] [--trading-day-end <HH:mm>] "
            + "[--date <yyyy-MM-dd>] [--from <yyyy-MM-dd> [--large-in-scale ...] [--time-zone ...] "
            + "[--trading-day-end ...]]...";

    /** The options that hold for every date, so given before any {@code --from}. */
    private static final Set<String> UNDATED = Set.of("--tick-size", "--mic", "--currency", "--isin", "--date");

    private TransparencyTool() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /**
     * The settings from a date: the first, from none, in force since forever.
     *
     * @param largeInScale {@code null} in a change that keeps the thresholds before it
     */
    private record Settings(LocalDate from, TradingCalendar calendar, LargeInScale largeInScale) {
    }

    /** The options; {@code isin} and {@code currency} are the journal's instrument's, whatever its symbol. */
    private record Arguments(Path directory, BigDecimal tickSize, String mic, String isin, String currency,
            List<Settings> settings, LocalDate date) {

        /** The policy of the options for the instrument {@code symbol}. */
        TransparencyPolicy policy(String symbol) {
            Settings first = settings.getFirst();
            TransparencyPolicy policy = TransparencyPolicy.of(mic, first.calendar(), List.of(
                    new InstrumentTransparency(symbol, isin, currency, first.largeInScale())));
            for (Settings change : settings.subList(1, settings.size())) {
                policy = policy.changedFrom(change.from(), change.calendar(),
                        change.largeInScale() == null ? Map.of() : Map.of(symbol, change.largeInScale()));
            }
            return policy;
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        Arguments arguments;
        try {
            arguments = parse(args);
        } catch (IllegalArgumentException | DateTimeException e) {
            err.println("error: " + e.getMessage());
            err.println(USAGE_TEXT);
            return USAGE;
        }
        List<TradePublication> publications = new ArrayList<>();
        TransparencyPolicy policy;
        try (EventJournal journal = EventJournal.open(arguments.directory())) {
            String symbol = journal.instrument() == null ? "" : journal.instrument().symbol();
            policy = arguments.policy(symbol);
            for (EventBatch batch = journal.next(); batch != null; batch = journal.next()) {
                publications.addAll(TradePublications.of(policy, symbol, arguments.tickSize(), batch));
            }
        } catch (IOException e) {
            err.println("error: " + e.getMessage());
            return FAILED;
        }
        publications.sort(Comparator.comparingLong(TradePublication::publicationTimeMicros)
                .thenComparingLong(TradePublication::eventSequence));
        StringBuilder file = new StringBuilder(HEADER).append('\n');
        for (TradePublication p : publications) {
            ZoneId zone = policy.version(p.publicationTimeMicros()).calendar().zone();
            if (arguments.date() != null && !TradingCalendar.instant(p.publicationTimeMicros()).atZone(zone)
                    .toLocalDate().equals(arguments.date())) {
                continue;
            }
            file.append(TIMESTAMP.format(TradingCalendar.instant(p.publicationTimeMicros()))).append(',')
                    .append(TIMESTAMP.format(TradingCalendar.instant(p.tradeTimeMicros()))).append(',')
                    .append(p.transactionId()).append(',').append(p.instrumentIdType()).append(',')
                    .append(p.instrumentId()).append(',').append(p.price().toPlainString()).append(',')
                    .append(p.currency()).append(',').append(p.quantity()).append(',').append(p.venue()).append(',')
                    .append(String.join(" ", p.flags())).append('\n');
        }
        out.print(file);
        return OK;
    }

    private static Arguments parse(String[] args) {
        if (args.length < 2 || !args[0].equals("publications")) {
            throw new IllegalArgumentException("expected: publications <instrument-directory>");
        }
        Path directory = Path.of(args[1]);
        BigDecimal tickSize = null;
        String mic = null;
        String currency = InstrumentTransparency.DEFAULT_CURRENCY;
        String isin = null;
        LocalDate date = null;
        List<LocalDate> froms = new ArrayList<>();
        froms.add(null);
        List<ZoneId> zones = new ArrayList<>(List.of(ZoneOffset.UTC));
        List<LocalTime> dayEnds = new ArrayList<>(List.of(LocalTime.of(16, 30)));
        List<LargeInScale> thresholds = new ArrayList<>(List.of(LargeInScale.NONE));
        for (int i = 2; i < args.length; i += 2) {
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("missing value for " + args[i]);
            }
            String value = args[i + 1];
            int last = froms.size() - 1;
            if (last > 0 && UNDATED.contains(args[i])) {
                throw new IllegalArgumentException(args[i] + " applies to every date: give it before --from");
            }
            switch (args[i]) {
                case "--from" -> {
                    froms.add(LocalDate.parse(value));
                    zones.add(zones.getLast());
                    dayEnds.add(dayEnds.getLast());
                    thresholds.add(null);
                }
                case "--large-in-scale" -> thresholds.set(last, LargeInScale.parse(value));
                case "--time-zone" -> zones.set(last, ZoneId.of(value));
                case "--trading-day-end" -> dayEnds.set(last, LocalTime.parse(value));
                case "--tick-size" -> tickSize = decimal(value);
                case "--mic" -> mic = value;
                case "--currency" -> currency = value;
                case "--isin" -> isin = value;
                case "--date" -> date = LocalDate.parse(value);
                default -> throw new IllegalArgumentException("unknown option " + args[i]);
            }
        }
        if (tickSize == null || tickSize.signum() <= 0) {
            throw new IllegalArgumentException("--tick-size must be given and positive");
        }
        if (mic == null) {
            throw new IllegalArgumentException("--mic must be given");
        }
        List<Settings> settings = new ArrayList<>();
        for (int i = 0; i < froms.size(); i++) {
            settings.add(new Settings(froms.get(i), new TradingCalendar(zones.get(i), dayEnds.get(i)),
                    thresholds.get(i)));
        }
        Arguments arguments = new Arguments(directory, tickSize, mic, isin, currency, settings, date);
        // checked now, so that a wrong option is a usage error: the symbol is the journal's, once it is read
        arguments.policy("-");
        return arguments;
    }

    private static BigDecimal decimal(String value) {
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + value, e);
        }
    }
}
