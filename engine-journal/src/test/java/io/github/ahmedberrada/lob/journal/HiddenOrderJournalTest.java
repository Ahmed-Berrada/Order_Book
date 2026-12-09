package io.github.ahmedberrada.lob.journal;

import static io.github.ahmedberrada.lob.journal.CommandStream.INSTRUMENT;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MarketOrder;
import io.github.ahmedberrada.lob.core.MatchingEngine;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.RestingOrder;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SelfTradeInstruction;
import io.github.ahmedberrada.lob.core.SetPhase;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.TimeInForce;
import io.github.ahmedberrada.lob.core.TradingPhase;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Format version 11: a hidden limit order of the large-in-scale waiver is command type 14, with the fields of type 1
 * (PW-001). Nothing else changes: a hidden order rests with a displayed quantity of 0, in events and snapshots alike,
 * so a version 10 journal goes on with hidden orders and recovers as before.
 */
class HiddenOrderJournalTest {

    @TempDir
    Path directory;

    private final ManualClock clock = new ManualClock(1_759_910_400_000_000L);

    @Test
    @Rulebook("PW-001")
    void aHiddenOrderIsCommandTypeFourteenWithTheFieldsOfALimitOrder() throws IOException {
        LimitOrder hidden = new LimitOrder(Side.SELL, 100, 40, TimeInForce.DAY, true, 0, SelfTradeInstruction.NONE,
                true);
        JournalEntry entry = new JournalEntry(3, 4, hidden, 5, 6);
        byte[] encoded = Codec.encodeEntry(entry);
        byte[] visible = Codec.encodeEntry(new JournalEntry(3, 4, new LimitOrder(Side.SELL, 100, 40, TimeInForce.DAY,
                true, 0, SelfTradeInstruction.NONE), 5, 6));
        assertThat(encoded[24]).isEqualTo((byte) 14);
        assertThat(visible[24]).isEqualTo((byte) 1);
        assertThat(encoded).hasSameSizeAs(visible);
        for (short version : new short[] {8, 9, 10, Codec.FORMAT_VERSION}) {
            assertThat(Codec.decodeEntry(encoded, version)).isEqualTo(entry);
        }
    }

    @Test
    @Rulebook({"PW-001", "RS-002", "RS-007"})
    void aVersionTenJournalGoesOnWithHiddenOrdersAndRecoversIdentically() throws IOException {
        MatchingEngine expected = new MatchingEngine(INSTRUMENT);
        List<Command> before = List.of(new LimitOrder(Side.BUY, 95, 3), new LimitOrder(Side.SELL, 110, 4));
        Files.createDirectories(directory);
        try (FrameWriter commands = new FrameWriter(directory.resolve(JournaledEngine.COMMANDS_FILE), 0);
                FrameWriter events = new FrameWriter(directory.resolve(JournaledEngine.EVENTS_FILE), 0)) {
            commands.append(versionTenHeader(Codec.Kind.COMMANDS));
            events.append(versionTenHeader(Codec.Kind.EVENTS));
            long sequence = 0;
            for (Command command : before) {
                long time = clock.nowMicros() + ++sequence;
                commands.append(Codec.encodeEntry(new JournalEntry(sequence, time, command, 1)));
                events.append(Codec.encodeBatch(new EventBatch(sequence, time, expected.process(command, 1), 1)));
            }
        }

        List<Command> after = List.of(
                LimitOrder.hidden(Side.SELL, 105, 50, TimeInForce.GTC),                     // order 3
                new LimitOrder(Side.SELL, 105, 5),                                           // order 4
                new MarketOrder(Side.BUY, 20),                                               // 5 then 15 from 3
                new ReplaceOrder(3, 106, 30),
                new SetPhase(TradingPhase.CALL),
                LimitOrder.hidden(Side.BUY, 107, 10, TimeInForce.GTC));                     // order 6, in a call
        clock.set(1_759_910_500_000_000L);
        try (JournaledEngine engine = JournaledEngine.open(directory, INSTRUMENT,
                new JournalOptions(FsyncPolicy.EVERY_COMMAND, 3), clock)) {
            assertThat(engine.state()).isEqualTo(expected.snapshot());
            for (Command command : after) {
                assertThat(engine.process(command, 2).events()).isEqualTo(expected.process(command, 2));
            }
        }
        assertThat(expected.snapshot().restingOrders()).filteredOn(RestingOrder::hidden)
                .extracting(RestingOrder::orderId).containsExactly(6L, 3L);   // bids first
        byte[] commandsFile = Files.readAllBytes(directory.resolve(JournaledEngine.COMMANDS_FILE));
        assertThat(commandsFile[8 + 5]).as("the file keeps its version 10 header").isEqualTo((byte) 10);
        assertThat(Files.list(directory).filter(p -> p.toString().endsWith(".snap")).count())
                .as("snapshots were taken with hidden orders resting").isPositive();

        for (JournalOptions options : List.of(new JournalOptions(FsyncPolicy.OS, 0),
                new JournalOptions(FsyncPolicy.OS, 3))) {
            try (JournaledEngine reopened = JournaledEngine.open(directory, INSTRUMENT, options, clock)) {
                assertThat(reopened.state()).isEqualTo(expected.snapshot());
                assertThat(reopened.book().isHidden(3)).isTrue();
                assertThat(reopened.book().displayedDepth(Side.SELL))
                        .containsExactly(new io.github.ahmedberrada.lob.core.OrderBook.Level(110, 4, 1));
            }
        }
        List<JournalEntry> entries = new ArrayList<>();
        try (JournalReader<JournalEntry> commands = JournalReader.commands(directory.resolve(JournaledEngine.COMMANDS_FILE))) {
            for (JournalEntry entry = commands.next(); entry != null; entry = commands.next()) {
                entries.add(entry);
            }
        }
        assertThat(entries).extracting(JournalEntry::command).containsSubsequence(after);
        assertThat(ReplayTool.run(new String[] {directory.toString(), "--verify"},
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)))
                .isEqualTo(ReplayTool.OK);
        ByteArrayOutputStream records = new ByteArrayOutputStream();
        assertThat(RecordsExport.run(new String[] {directory.toString()},
                new PrintStream(records, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8))).isEqualTo(ReplayTool.OK);
        assertThat(records.toString(StandardCharsets.UTF_8)).contains("large in scale, hidden");
    }

    private static byte[] versionTenHeader(Codec.Kind kind) {
        byte[] header = Codec.encodeHeader(new Codec.Header(kind, INSTRUMENT));
        header[5] = 10;
        return header;
    }
}
