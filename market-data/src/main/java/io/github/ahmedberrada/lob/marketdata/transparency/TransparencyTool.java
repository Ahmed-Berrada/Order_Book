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

/**
 * Writes the post-trade publications of one instrument from its journals, for audit (TT-009): every trade as the
 * venue made or makes it public, with its publication time and flags. Read-only and repeatable: the same journals
 * and arguments give byte-identical output, whatever the day it runs.
 *
 * <pre>
 * lob-transparency publications &lt;instrument-directory&gt; --tick-size &lt;value&gt; --mic &lt;MIC&gt;
 *     [--currency &lt;ISO 4217&gt;] [--isin &lt;ISIN&gt;] [--large-in-scale &lt;minimum&gt;:&lt;deferral&gt;,...]
 *     [--time-zone &lt;zone&gt;] [--trading-day-end &lt;HH:mm&gt;] [--date &lt;yyyy-MM-dd&gt;]
 * </pre>
 *
 * Prints CSV on standard output, in the order the trades became public; {@code --date} keeps those made public on
 * that date in the venue's time zone. Exit codes: 0 success; 1 unreadable journal; 2 usage error.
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
            + "[--date <yyyy-MM-dd>]";

    private TransparencyTool() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** The options; {@code instrument} describes the journal's instrument, whatever its symbol. */
    private record Arguments(Path directory, BigDecimal tickSize, String mic, TradingCalendar calendar,
            InstrumentTransparency instrument, LocalDate date) {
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
        try (EventJournal journal = EventJournal.open(arguments.directory())) {
            String symbol = journal.instrument() == null ? "" : journal.instrument().symbol();
            InstrumentTransparency given = arguments.instrument();
            TransparencyPolicy policy = TransparencyPolicy.of(arguments.mic(), arguments.calendar(), List.of(
                    new InstrumentTransparency(symbol, given.isin(), given.currency(), given.largeInScale())));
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
        ZoneId zone = arguments.calendar().zone();
        for (TradePublication p : publications) {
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
        LargeInScale largeInScale = LargeInScale.NONE;
        ZoneId zone = ZoneOffset.UTC;
        LocalTime dayEnd = LocalTime.of(16, 30);
        LocalDate date = null;
        for (int i = 2; i < args.length; i += 2) {
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("missing value for " + args[i]);
            }
            String value = args[i + 1];
            switch (args[i]) {
                case "--tick-size" -> tickSize = decimal(value);
                case "--mic" -> mic = value;
                case "--currency" -> currency = value;
                case "--isin" -> isin = value;
                case "--large-in-scale" -> largeInScale = LargeInScale.parse(value);
                case "--time-zone" -> zone = ZoneId.of(value);
                case "--trading-day-end" -> dayEnd = LocalTime.parse(value);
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
        TradingCalendar calendar = new TradingCalendar(zone, dayEnd);
        // checked now, so that a wrong option is a usage error: the symbol is the journal's, once it is read
        TransparencyPolicy.of(mic, calendar, List.of());
        return new Arguments(directory, tickSize, mic, calendar,
                new InstrumentTransparency("-", isin, currency, largeInScale), date);
    }

    private static BigDecimal decimal(String value) {
        try {
            return new BigDecimal(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + value, e);
        }
    }
}
