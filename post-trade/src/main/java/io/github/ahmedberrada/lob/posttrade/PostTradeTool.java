package io.github.ahmedberrada.lob.posttrade;

import io.github.ahmedberrada.lob.journal.EventJournal;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Produces the clearing trade file or the members' statements of one instrument from its journals
 * ({@code docs/interfaces/trade-file.md}). Read-only (PT-010).
 *
 * <pre>
 * lob-post-trade trades|statement &lt;instrument-directory&gt; --tick-size &lt;value&gt;
 *     --fees maker=&lt;bps&gt;,taker=&lt;bps&gt;,auction=&lt;bps&gt; [--currency-scale &lt;digits&gt;]
 * lob-post-trade transactions &lt;instrument-directory&gt; --tick-size &lt;value&gt; --reporting &lt;file&gt;
 * </pre>
 *
 * Prints CSV, or with {@code transactions} the RTS 22 reports as XML (TR-001 to TR-005), on standard output, only
 * once every record has been computed and the trades balance (PT-008).
 * Exit codes: 0 success, 1 unreadable or unbalanced journal, 2 usage error.
 */
public final class PostTradeTool {

    static final int OK = 0;
    static final int FAILED = 1;
    static final int USAGE = 2;

    /** Columns of the trade file. */
    public static final String TRADES_HEADER = "trade_id,trade_date,timestamp_utc,instrument,member_id,order_id,side,"
            + "liquidity,price_ticks,price,quantity,notional,fee_rate_bps,fee";

    /** Columns of the statement. */
    public static final String STATEMENT_HEADER = "trade_date,instrument,member_id,records,bought_quantity,"
            + "bought_notional,sold_quantity,sold_notional,fees";

    /** Always six fractional digits: the journal's microseconds, in a fixed width a parser can rely on. */
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    private static final String USAGE_TEXT = "usage: lob-post-trade trades|statement <instrument-directory> "
            + "--tick-size <value> --fees maker=<bps>,taker=<bps>,auction=<bps> [--currency-scale <digits>]\n"
            + "       lob-post-trade transactions <instrument-directory> --tick-size <value> --reporting <file>";

    private PostTradeTool() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    private record Arguments(String mode, Path directory, BigDecimal tickSize, FeeSchedule fees, Path reporting) {
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        Arguments arguments;
        try {
            arguments = parse(args);
        } catch (IllegalArgumentException e) {
            err.println("error: " + e.getMessage());
            err.println(USAGE_TEXT);
            return USAGE;
        }
        ReportingData reporting = null;
        if (arguments.reporting() != null) {
            try {
                reporting = ReportingData.load(arguments.reporting());
            } catch (IOException | IllegalArgumentException e) {
                err.println("error: reporting data: " + e.getMessage() + " (TR-002)");
                return FAILED;
            }
        }
        List<TradeRecord> records;
        String symbol;
        try (EventJournal journal = EventJournal.open(arguments.directory())) {
            symbol = journal.instrument() == null ? "" : journal.instrument().symbol();
            records = new TradeRecords(symbol, arguments.tickSize(), arguments.fees()).read(journal);
        } catch (IOException e) {
            err.println("error: " + e.getMessage());
            return FAILED;
        }
        if (arguments.mode().equals("transactions")) {
            if (!reporting.symbol().equals(symbol)) {
                err.println("error: the reporting data describe " + reporting.symbol() + ", the journal is "
                        + symbol + "'s (TR-002)");
                return FAILED;
            }
            return report(records, reporting, out, err);
        }
        return write(records, arguments.mode().equals("statement"), arguments.fees(), out, err);
    }

    /**
     * Prints the transaction reports, or nothing if the trades do not balance, a member has no LEI or one of its
     * traders no reference data.
     */
    static int report(List<TradeRecord> records, ReportingData reporting, PrintStream out, PrintStream err) {
        Optional<String> imbalance = Balance.check(records);
        if (imbalance.isPresent()) {
            err.println("error: the trades do not balance on " + imbalance.get() + " (PT-008)");
            return FAILED;
        }
        String document;
        try {
            document = TransactionReports.document(records, reporting);
        } catch (IllegalArgumentException e) {
            err.println("error: " + e.getMessage());
            return FAILED;
        }
        if (document.isEmpty()) {
            err.println("note: no trade to report: every member that traded reports for itself, or none traded");
            return OK;
        }
        out.print(document);
        err.println("note: the venue does not hold, and these reports leave out (TR-003): "
                + String.join("; ", TransactionReports.leftOut(records, reporting)));
        return OK;
    }

    /** Prints the file, or nothing if the records do not balance (PT-008). */
    static int write(List<TradeRecord> records, boolean statement, FeeSchedule fees, PrintStream out,
            PrintStream err) {
        Optional<String> imbalance = Balance.check(records);
        if (imbalance.isPresent()) {
            err.println("error: the trades do not balance on " + imbalance.get() + " (PT-008)");
            return FAILED;
        }
        if (statement) {
            out.println(STATEMENT_HEADER);
            for (Statement line : Statement.of(records)) {
                out.println(String.join(",", line.tradeDate().toString(), line.instrument(),
                        Long.toString(line.memberId()), Long.toString(line.records()),
                        Long.toString(line.boughtQuantity()), line.boughtNotional().toPlainString(),
                        Long.toString(line.soldQuantity()), line.soldNotional().toPlainString(),
                        line.fees().setScale(fees.currencyScale()).toPlainString()));
            }
        } else {
            out.println(TRADES_HEADER);
            for (TradeRecord r : records) {
                out.println(String.join(",", r.tradeId(), r.tradeDate().toString(), TIMESTAMP.format(r.timestamp()),
                        r.instrument(), Long.toString(r.memberId()), Long.toString(r.orderId()), r.side().name(),
                        r.liquidity().name(), Long.toString(r.priceTicks()), r.price().toPlainString(),
                        Long.toString(r.quantity()), r.notional().toPlainString(),
                        fees.rate(r.liquidity()).toPlainString(), r.fee().toPlainString()));
            }
        }
        return OK;
    }

    private static Arguments parse(String[] args) {
        List<String> positional = new ArrayList<>();
        String tickSize = null;
        String fees = null;
        String scale = null;
        String reporting = null;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                positional.add(arg);
                continue;
            }
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException(arg + " needs a value");
            }
            String value = args[++i];
            switch (arg) {
                case "--tick-size" -> tickSize = value;
                case "--fees" -> fees = value;
                case "--currency-scale" -> scale = value;
                case "--reporting" -> reporting = value;
                default -> throw new IllegalArgumentException("unknown option " + arg);
            }
        }
        if (positional.size() != 2 || !List.of("trades", "statement", "transactions").contains(positional.get(0))) {
            throw new IllegalArgumentException("expected trades, statement or transactions, then one instrument "
                    + "directory");
        }
        boolean transactions = positional.get(0).equals("transactions");
        if (transactions != (reporting != null)) {
            throw new IllegalArgumentException(transactions ? "transactions needs --reporting"
                    : "--reporting is for transactions only");
        }
        if (transactions && (fees != null || scale != null)) {
            throw new IllegalArgumentException("--fees and --currency-scale are not for transactions");
        }
        if (transactions && tickSize == null) {
            throw new IllegalArgumentException("transactions needs --tick-size");
        }
        if (!transactions && (tickSize == null || fees == null)) {
            throw new IllegalArgumentException("--tick-size and --fees are required");
        }
        if (transactions && fees == null) {
            fees = "maker=0,taker=0,auction=0";                     // fees are not reported
        }
        BigDecimal tick;
        int digits;
        try {
            tick = new BigDecimal(tickSize);
            digits = Integer.parseInt(scale == null ? "2" : scale);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("not a number: " + e.getMessage(), e);
        }
        if (tick.signum() <= 0) {
            throw new IllegalArgumentException("tick size must be positive: " + tickSize);
        }
        return new Arguments(positional.get(0), Path.of(positional.get(1)), tick, FeeSchedule.parse(fees, digits),
                reporting == null ? null : Path.of(reporting));
    }
}
