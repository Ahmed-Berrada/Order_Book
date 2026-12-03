package io.github.ahmedberrada.lob.marketdata.transparency;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.service.InstrumentConfig;
import io.github.ahmedberrada.lob.service.MatchingService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TransparencyToolTest {

    private static final InstrumentConfig AAPL =
            new InstrumentConfig("AAPL", new BigDecimal("0.01"), 1_000_000, new BigDecimal("1000.00"));

    @TempDir
    Path directory;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    /** Wednesday 15:00 UTC: a small trade, then a large one of 1,500,000.00, end of day but late: Thursday noon. */
    @BeforeEach
    void trade() throws Exception {
        AtomicLong clock = new AtomicLong(TransparencyPolicyTest.TEN_AM + 5 * 3_600_000_000L);
        try (MatchingService service = MatchingService.start(directory, List.of(AAPL),
                new JournalOptions(FsyncPolicy.OS, 0), clock::get, 100)) {
            service.submit("AAPL", new LimitOrder(Side.SELL, 10_000, 20_000)).join();
            service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 10)).join();
            clock.addAndGet(1);
            service.submit("AAPL", new LimitOrder(Side.BUY, 10_000, 15_000)).join();
        }
    }

    private int run(String... args) {
        out.reset();
        err.reset();
        return TransparencyTool.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String[] arguments(String... extra) {
        List<String> args = new java.util.ArrayList<>(List.of("publications", directory.resolve("AAPL").toString(),
                "--tick-size", "0.01", "--mic", "XLOB", "--isin", "US0378331005", "--currency", "EUR",
                "--large-in-scale", "400000:MINUTES_60,800000:MINUTES_120,1500000:END_OF_DAY",
                "--time-zone", "UTC", "--trading-day-end", "16:30"));
        args.addAll(List.of(extra));
        return args.toArray(String[]::new);
    }

    @Test
    @Rulebook({"TT-009", "TT-005", "TT-002"})
    void writesEveryPublicationInTheOrderTheyBecamePublic() {
        assertThat(run(arguments())).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("""
                publication_time_utc,trade_time_utc,transaction_id,instrument_id_type,instrument_id,price,currency,quantity,venue,flags
                2026-12-02T15:00:00.000007Z,2026-12-02T15:00:00.000007Z,AAPL0000000000000000004,ISIN,US0378331005,100.00,EUR,10,XLOB,
                2026-12-03T12:00:00.000000Z,2026-12-02T15:00:00.000008Z,AAPL0000000000000000006,ISIN,US0378331005,100.00,EUR,15000,XLOB,LRGS
                """);
    }

    @Test
    @Rulebook("TT-009")
    void theSameJournalsGiveTheSameBytesAndTheDateKeepsThatDaysPublications() {
        assertThat(run(arguments())).isZero();
        String first = out.toString(StandardCharsets.UTF_8);
        assertThat(run(arguments())).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(first);

        assertThat(run(arguments("--date", "2026-12-03"))).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).lines()).hasSize(2).last().asString().endsWith("LRGS");
        assertThat(run(arguments("--date", "2026-12-02"))).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).lines()).hasSize(2).last().asString().endsWith("XLOB,");
    }

    @Test
    @Rulebook({"TT-009", "TT-007"})
    void aDatedChangeAppliesToTheTradesFromItsDateOnly() {
        assertThat(run(arguments())).isZero();
        String asPublished = out.toString(StandardCharsets.UTF_8);
        assertThat(run(arguments("--from", "2026-12-03", "--large-in-scale", "2000000:MINUTES_60",
                "--time-zone", "Europe/Paris", "--trading-day-end", "17:30"))).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo(asPublished);

        // in force from the day of the trades: 1,500,000.00 is no longer large in scale
        assertThat(run(arguments("--from", "2026-12-02", "--large-in-scale", "2000000:MINUTES_60"))).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).lines().skip(1))
                .containsExactly(
                        "2026-12-02T15:00:00.000007Z,2026-12-02T15:00:00.000007Z,AAPL0000000000000000004,"
                                + "ISIN,US0378331005,100.00,EUR,10,XLOB,",
                        "2026-12-02T15:00:00.000008Z,2026-12-02T15:00:00.000008Z,AAPL0000000000000000006,"
                                + "ISIN,US0378331005,100.00,EUR,15000,XLOB,");
    }

    @Test
    void withDefaultsEveryTradeIsPublishedAtOnceUnderItsSymbol() {
        assertThat(run("publications", directory.resolve("AAPL").toString(), "--tick-size", "0.01", "--mic", "XLOB"))
                .isZero();
        assertThat(out.toString(StandardCharsets.UTF_8).lines().skip(1))
                .allMatch(line -> line.contains(",SYMBOL,AAPL,") && line.endsWith(",EUR,10,XLOB,")
                        || line.endsWith(",EUR,15000,XLOB,"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "trades x", "publications x --tick-size", "publications x --mic XLOB",
            "publications x --tick-size 0 --mic XLOB", "publications x --tick-size abc --mic XLOB",
            "publications x --tick-size 0.01", "publications x --tick-size 0.01 --mic XL",
            "publications x --tick-size 0.01 --mic XLOB --isin US0378331006",
            "publications x --tick-size 0.01 --mic XLOB --time-zone Mars/Olympus",
            "publications x --tick-size 0.01 --mic XLOB --trading-day-end 1am",
            "publications x --tick-size 0.01 --mic XLOB --large-in-scale 10:MINUTES_90",
            "publications x --tick-size 0.01 --mic XLOB --colour blue",
            "publications x --tick-size 0.01 --mic XLOB --from 2027-04-01 --from 2027-04-01",
            "publications x --tick-size 0.01 --mic XLOB --from 2027-04-01 --from 2027-03-01",
            "publications x --tick-size 0.01 --mic XLOB --from 2027-04-01 --isin US0378331005",
            "publications x --tick-size 0.01 --mic XLOB --from April"})
    @Rulebook("TT-010")
    void aWrongCommandLineIsAUsageError(String line) {
        assertThat(run(line.isEmpty() ? new String[0] : line.split(" "))).isEqualTo(TransparencyTool.USAGE);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("usage:");
        assertThat(out.size()).isZero();
    }

    @Test
    void aMissingJournalProducesNothing() {
        assertThat(run("publications", directory.resolve("MSFT").toString(), "--tick-size", "0.01", "--mic", "XLOB"))
                .isEqualTo(TransparencyTool.FAILED);
        assertThat(out.size()).isZero();
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("no command journal");
    }
}
