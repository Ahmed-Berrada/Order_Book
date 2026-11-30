package io.github.ahmedberrada.lob.journal;

import static io.github.ahmedberrada.lob.journal.CommandStream.INSTRUMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.CancelOrder;
import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.EngineSnapshot;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MassCancel;
import io.github.ahmedberrada.lob.core.MassCancelled;
import io.github.ahmedberrada.lob.core.MatchingEngine;
import io.github.ahmedberrada.lob.core.MemberLimits;
import io.github.ahmedberrada.lob.core.MemberState;
import io.github.ahmedberrada.lob.core.ParkedStop;
import io.github.ahmedberrada.lob.core.RestingOrder;
import io.github.ahmedberrada.lob.core.ResumeTrader;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.SelfTradeInstruction;
import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.core.SetMemberLimits;
import io.github.ahmedberrada.lob.core.SetTraderLimits;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.StopOrder;
import io.github.ahmedberrada.lob.core.SuspendTrader;
import io.github.ahmedberrada.lob.core.TradeExecuted;
import io.github.ahmedberrada.lob.core.TraderState;
import io.github.ahmedberrada.lob.core.TradingPhase;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Format version 10: the trader of every command record and event batch, the traders of trades and mass cancels,
 * and traders in snapshots. Version 8 and 9 records, which have none, read as trader 0 in the files of those
 * versions, and are corruption in a version 10 file.
 */
class TraderJournalTest {

    private static final MemberLimits LIMITS = new MemberLimits(10, 20, 30, 40, 50);
    private static final short V8 = 8;
    private static final short V9 = 9;

    @TempDir
    Path directory;

    private final ManualClock clock = new ManualClock(1_759_910_400_000_000L);

    @FunctionalInterface
    private interface Body {
        void write(DataOutputStream out) throws IOException;
    }

    private static byte[] bytes(Body body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            body.write(out);
        }
        return bytes.toByteArray();
    }

    /** A cancel of order 42 by member 3, as version 9 wrote it: no trader at the end. */
    private static byte[] versionNineCancel() throws IOException {
        return bytes(out -> {
            out.writeLong(5);
            out.writeLong(1_000);
            out.writeLong(3);
            out.writeByte(3);
            out.writeLong(42);
        });
    }

    /** A batch of member 3 with a trade (code 3) and a mass cancel (code 20), as version 9 wrote them. */
    private static byte[] versionNineBatch() throws IOException {
        return bytes(out -> {
            out.writeLong(5);
            out.writeLong(1_000);
            out.writeLong(3);
            out.writeInt(2);
            out.writeByte(3);
            out.writeLong(11);
            out.writeLong(2);
            out.writeLong(1);
            out.writeByte(1);
            out.writeLong(100);
            out.writeLong(5);
            out.writeLong(0);
            out.writeLong(1);
            out.writeLong(3);
            out.writeLong(4);
            out.writeByte(20);
            out.writeLong(12);
            out.writeLong(3);
            out.writeByte(0);
            out.writeLong(2);
        });
    }

    private static byte[] append(byte[] payload, int extra) {
        return Arrays.copyOf(payload, payload.length + extra);
    }

    private static byte[] withLong(byte[] payload, int offset, long value) {
        byte[] copy = payload.clone();
        ByteBuffer.wrap(copy).putLong(offset, value);
        return copy;
    }

    @Test
    @Rulebook("MB-005")
    void versionNineRecordsReadAsTraderZero() throws IOException {
        for (short version : new short[] {V8, V9}) {
            assertThat(Codec.decodeEntry(versionNineCancel(), version))
                    .isEqualTo(new JournalEntry(5, 1_000, new CancelOrder(42), 3));
            assertThat(Codec.decodeBatch(versionNineBatch(), version)).isEqualTo(new EventBatch(5, 1_000, List.of(
                    new TradeExecuted(11, 2, 1, Side.BUY, 100, 5, 0, 1, 3, 4),
                    new MassCancelled(12, 3, null, 2)), 3));
            assertThat(Codec.decodeEntry(versionNineCancel(), version).traderId()).isZero();
        }
    }

    @Test
    @Rulebook({"RS-004", "MB-005"})
    void aFileOfVersionTenRequiresTheTraderAndRefusesTheCodesWithoutTraders() throws IOException {
        assertThatThrownBy(() -> Codec.decodeEntry(versionNineCancel()))
                .as("a command record without its trader").isInstanceOf(JournalCorruptedException.class)
                .hasMessageContaining("shorter");
        assertThatThrownBy(() -> Codec.decodeBatch(Arrays.copyOf(Codec.encodeBatch(new EventBatch(1, 2, List.of(), 3, 7)),
                28))).as("an event batch without its trader").isInstanceOf(JournalCorruptedException.class)
                .hasMessageContaining("shorter");
        assertThatThrownBy(() -> Codec.decodeBatch(append(versionNineBatch(), 8)))
                .as("a trade without traders, even with the batch's trader")
                .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("event type 3");
        byte[] massCancel = bytes(out -> {
            out.writeLong(5);
            out.writeLong(1_000);
            out.writeLong(3);
            out.writeInt(1);
            out.writeByte(20);
            out.writeLong(12);
            out.writeLong(3);
            out.writeByte(0);
            out.writeLong(2);
            out.writeLong(0);
        });
        assertThatThrownBy(() -> Codec.decodeBatch(massCancel)).as("a mass cancel without its trader")
                .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("event type 20");
        assertThat(Codec.decodeBatch(massCancel, V9)).as("read in a version 9 file").isEqualTo(
                new EventBatch(5, 1_000, List.of(new MassCancelled(12, 3, null, 2)), 3));

        // a version 10 record appended to a version 8 or 9 file reads as in a version 10 file
        JournalEntry entry = new JournalEntry(1, 2, new CancelOrder(9), 3, 7);
        EventBatch batch = new EventBatch(1, 2, List.of(new TradeExecuted(4, 2, 1, Side.SELL, 100, 5, 0, 0, 3, 4, 7, 8),
                new MassCancelled(5, 3, Side.BUY, 1, 7)), 3, 7);
        for (short version : new short[] {V8, V9, Codec.FORMAT_VERSION}) {
            assertThat(Codec.decodeEntry(Codec.encodeEntry(entry), version)).isEqualTo(entry);
            assertThat(Codec.decodeBatch(Codec.encodeBatch(batch), version)).isEqualTo(batch);
        }
    }

    @Test
    @Rulebook({"RS-004", "MB-005"})
    void aVersionTenJournalWithARecordWithoutTraderIsCorrupt() throws IOException {
        Files.createDirectories(directory);
        try (FrameWriter commands = new FrameWriter(directory.resolve(JournaledEngine.COMMANDS_FILE), 0)) {
            commands.append(Codec.encodeHeader(new Codec.Header(Codec.Kind.COMMANDS, INSTRUMENT)));
            commands.append(Codec.encodeEntry(new JournalEntry(1, 1_000, new CancelOrder(41), 3, 7)));
            commands.append(withLong(versionNineCancel(), 0, 2));
        }
        try (JournalReader<JournalEntry> reader = JournalReader.commands(directory.resolve(JournaledEngine.COMMANDS_FILE))) {
            assertThat(reader.next()).isEqualTo(new JournalEntry(1, 1_000, new CancelOrder(41), 3, 7));
            assertThatThrownBy(reader::next).isInstanceOf(JournalCorruptedException.class)
                    .hasMessageContaining("shorter");
        }
        try (FrameWriter events = new FrameWriter(directory.resolve(JournaledEngine.EVENTS_FILE), 0)) {
            events.append(versionNineHeader(Codec.Kind.EVENTS));
            events.append(withLong(versionNineBatch(), 0, 1));
        }
        try (JournalReader<EventBatch> reader = JournalReader.events(directory.resolve(JournaledEngine.EVENTS_FILE))) {
            assertThat(reader.next().events()).as("the same batch in a version 9 file").hasSize(2);
        }
    }

    @Test
    @Rulebook({"MB-005", "MB-006"})
    void tradersRoundTripThroughEntriesAndBatches() throws IOException {
        for (Command command : List.<Command>of(new CancelOrder(9), new LimitOrder(Side.BUY, 100, 5),
                new SetTraderLimits(3, 7, LIMITS), new SuspendTrader(3, 7), new ResumeTrader(3, 7),
                MassCancel.all())) {
            JournalEntry entry = new JournalEntry(1, 2, command, 3, 7);
            assertThat(Codec.decodeEntry(Codec.encodeEntry(entry))).isEqualTo(entry);
        }
        EventBatch batch = new EventBatch(1, 2, List.of(new TradeExecuted(4, 2, 1, Side.SELL, 100, 5, 0, 0, 3, 4, 7, 8),
                new MassCancelled(5, 3, Side.BUY, 1, 7), new MassCancelled(6, 3, null, 0)), 3, 7);
        assertThat(Codec.decodeBatch(Codec.encodeBatch(batch))).isEqualTo(batch);
        // the version 9 layouts plus the trader: 16 bytes more per trade, 8 per mass cancel and per batch
        assertThat(Codec.encodeBatch(new EventBatch(1, 2, List.of(
                new TradeExecuted(11, 2, 1, Side.BUY, 100, 5, 0, 1, 3, 4), new MassCancelled(12, 3, null, 2)), 3)))
                .hasSize(versionNineBatch().length + 16 + 8 + 8);
        assertThat(Codec.encodeEntry(new JournalEntry(5, 1_000, new CancelOrder(42), 3)))
                .isEqualTo(append(versionNineCancel(), 8));
        assertThatIllegalArgumentException().isThrownBy(() -> new JournalEntry(1, 2, new CancelOrder(1), 3, -1));
        assertThatIllegalArgumentException().isThrownBy(() -> new JournalEntry(1, 2, new CancelOrder(1), 0, 1));
        assertThat(new EventBatch(1, 2, List.of(), 3).traderId()).isZero();
    }

    @Test
    @Rulebook("RS-004")
    void aRemainderThatIsNotATraderIsCorruption() throws IOException {
        byte[] entry = Codec.encodeEntry(new JournalEntry(1, 2, new CancelOrder(9), 3, 7));
        byte[] batch = Codec.encodeBatch(new EventBatch(1, 2, List.of(), 3, 7));
        for (int extra : new int[] {1, 7, 9}) {
            assertThatThrownBy(() -> Codec.decodeEntry(append(versionNineCancel(), extra), V9))
                    .as("a version 9 record and %d bytes", extra)
                    .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("trailing");
            assertThatThrownBy(() -> Codec.decodeBatch(append(versionNineBatch(), extra), V9))
                    .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("trailing");
            assertThatThrownBy(() -> Codec.decodeEntry(append(entry, extra)))
                    .as("a version 10 record and %d bytes", extra)
                    .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("trailing");
            assertThatThrownBy(() -> Codec.decodeBatch(append(batch, extra)))
                    .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("trailing");
        }
        assertThat(Codec.decodeEntry(append(versionNineCancel(), 8), V9).traderId()).as("8 zero bytes: trader 0")
                .isZero();
    }

    @Test
    @Rulebook({"RS-004", "MB-005"})
    void aNegativeTraderOrATraderOfMemberZeroIsCorruption() throws IOException {
        byte[] entry = Codec.encodeEntry(new JournalEntry(1, 2, new CancelOrder(9), 3, 7));
        byte[] batch = Codec.encodeBatch(new EventBatch(1, 2, List.of(), 3, 7));
        assertThatThrownBy(() -> Codec.decodeEntry(withLong(entry, entry.length - 8, -1)))
                .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("invalid trader -1");
        assertThatThrownBy(() -> Codec.decodeEntry(withLong(entry, 16, 0)))
                .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("invalid trader 7 of member 0");
        assertThatThrownBy(() -> Codec.decodeBatch(withLong(batch, batch.length - 8, -1)))
                .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("invalid trader -1");
        assertThatThrownBy(() -> Codec.decodeBatch(withLong(batch, 16, 0)))
                .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("invalid trader 7 of member 0");
    }

    @Test
    @Rulebook({"MB-008", "RS-010"})
    void snapshotsCarryTradersAndVersionNineSnapshotsReadWithout() throws IOException {
        SelfTradeInstruction stp = new SelfTradeInstruction(2, SelfTradeMode.CANCEL_OLDEST);
        EngineSnapshot state = new EngineSnapshot(INSTRUMENT, 5, 9,
                List.of(new RestingOrder(1, Side.BUY, 100, 5, false, 0, 5, stp, true, 4, 7)), 100,
                List.of(new ParkedStop(2, Side.SELL, 90, 89, 4, stp, 6, 2)), TradingPhase.CALL, 100,
                List.of(new MemberState(4, LIMITS, true, -12)),
                List.of(new TraderState(4, 7, LIMITS, true, -3), new TraderState(6, 2, MemberLimits.NONE, false, 3)));
        Codec.StoredSnapshot snapshot = new Codec.StoredSnapshot(4, state);
        assertThat(Codec.decodeSnapshot(Codec.encodeSnapshot(snapshot))).isEqualTo(snapshot);

        byte[] header = Codec.encodeHeader(new Codec.Header(Codec.Kind.SNAPSHOT, INSTRUMENT));
        header[5] = 9;                                                       // the low byte of the version
        byte[] versionNine = bytes(out -> {
            out.write(header);
            out.writeLong(4);
            out.writeLong(5);
            out.writeLong(9);
            out.writeInt(1);
            out.writeLong(1);
            out.writeByte(1);
            out.writeLong(100);
            out.writeLong(5);
            out.writeBoolean(false);
            out.writeLong(0);
            out.writeLong(5);
            out.writeLong(2);
            out.writeByte(2);
            out.writeBoolean(true);
            out.writeLong(4);
            out.writeLong(100);
            out.writeInt(1);
            out.writeLong(2);
            out.writeByte(2);
            out.writeLong(90);
            out.writeLong(89);
            out.writeLong(4);
            out.writeLong(2);
            out.writeByte(2);
            out.writeLong(6);
            out.writeByte(2);
            out.writeLong(100);
            out.writeInt(1);
            out.writeLong(4);
            for (int i = 1; i <= 5; i++) {
                out.writeLong(i * 10);
            }
            out.writeBoolean(true);
            out.writeLong(-12);
        });
        EngineSnapshot withoutTraders = new EngineSnapshot(INSTRUMENT, 5, 9,
                List.of(new RestingOrder(1, Side.BUY, 100, 5, false, 0, 5, stp, true, 4)), 100,
                List.of(new ParkedStop(2, Side.SELL, 90, 89, 4, stp, 6)), TradingPhase.CALL, 100,
                List.of(new MemberState(4, LIMITS, true, -12)));
        assertThat(Codec.decodeSnapshot(versionNine)).isEqualTo(new Codec.StoredSnapshot(4, withoutTraders));
        assertThatThrownBy(() -> Codec.decodeSnapshot(append(versionNine, 4)))
                .as("a version 9 snapshot has no trader count").isInstanceOf(JournalCorruptedException.class)
                .hasMessageContaining("trailing");
        byte[] encoded = Codec.encodeSnapshot(new Codec.StoredSnapshot(4, withoutTraders));
        assertThat(encoded).as("version 10: a trader per order and stop, and the trader count")
                .hasSize(versionNine.length + 8 + 8 + 4);
        assertThatThrownBy(() -> Codec.decodeSnapshot(Arrays.copyOf(encoded, encoded.length - 4)))
                .isInstanceOf(JournalCorruptedException.class).hasMessageContaining("shorter");
    }

    /** Commands of members and traders: trades between traders, a stop, limits, a kill switch, a mass cancel. */
    private static final Object[][] TRADER_SCRIPT = {
        {new SetTraderLimits(1, 7, new MemberLimits(0, 0, 0, 3, 0)), 0L, 0L},
        {new LimitOrder(Side.SELL, 101, 5), 1L, 7L},
        {new LimitOrder(Side.BUY, 101, 2), 2L, 3L},
        {new StopOrder(Side.BUY, 102, 103, 1), 2L, 3L},
        {new LimitOrder(Side.SELL, 104, 1), 1L, 8L},
        {new LimitOrder(Side.BUY, 104, 1), 1L, 7L},
        {new SuspendTrader(2, 3), 0L, 0L},
        {new LimitOrder(Side.BUY, 99, 1), 2L, 3L},
        {new LimitOrder(Side.SELL, 105, 2), 1L, 7L},
        {MassCancel.all(), 1L, 7L},
        {new LimitOrder(Side.SELL, 106, 2), 1L, 0L},
    };

    /** Writes a version 9 journal pair: records with no trader, under version 9 headers. */
    private void writeVersionNine(List<JournalEntry> entries, List<EventBatch> batches) throws IOException {
        Files.createDirectories(directory);
        try (FrameWriter commands = new FrameWriter(directory.resolve(JournaledEngine.COMMANDS_FILE), 0);
                FrameWriter events = new FrameWriter(directory.resolve(JournaledEngine.EVENTS_FILE), 0)) {
            commands.append(versionNineHeader(Codec.Kind.COMMANDS));
            events.append(versionNineHeader(Codec.Kind.EVENTS));
            for (JournalEntry entry : entries) {
                byte[] payload = Codec.encodeEntry(entry);
                commands.append(Arrays.copyOf(payload, payload.length - 8));
            }
            for (EventBatch batch : batches) {
                assertThat(batch.events()).as("no code that changed in version 10")
                        .noneMatch(e -> e instanceof TradeExecuted || e instanceof MassCancelled);
                byte[] payload = Codec.encodeBatch(batch);
                events.append(Arrays.copyOf(payload, payload.length - 8));
            }
        }
    }

    private static byte[] versionNineHeader(Codec.Kind kind) {
        byte[] header = Codec.encodeHeader(new Codec.Header(kind, INSTRUMENT));
        header[5] = 9;
        return header;
    }

    @Test
    @Rulebook({"RS-002", "RS-007", "MB-005", "MB-008"})
    void aVersionNineJournalAppendedWithVersionTenRecordsRecoversIdentically() throws IOException {
        MatchingEngine expected = new MatchingEngine(INSTRUMENT);
        List<JournalEntry> oldEntries = new ArrayList<>();
        List<EventBatch> oldBatches = new ArrayList<>();
        Object[][] before = {
            {new SetMemberLimits(1, new MemberLimits(0, 0, 0, 5, 0)), 0L},
            {new LimitOrder(Side.BUY, 95, 3), 1L},
            {new LimitOrder(Side.SELL, 110, 4), 2L},
            {new StopOrder(Side.SELL, 90, 1), 2L},
            {new CancelOrder(1), 1L},
        };
        long sequence = 0;
        for (Object[] step : before) {
            Command command = (Command) step[0];
            long member = (Long) step[1];
            long time = 1_759_910_400_000_000L + ++sequence;
            oldEntries.add(new JournalEntry(sequence, time, command, member));
            oldBatches.add(new EventBatch(sequence, time, expected.process(command, member), member));
        }
        writeVersionNine(oldEntries, oldBatches.subList(0, 4));             // the last batch is lost: RS-007

        List<EventBatch> newBatches = new ArrayList<>();
        clock.set(1_759_910_500_000_000L);
        try (JournaledEngine engine = JournaledEngine.open(directory, INSTRUMENT,
                new JournalOptions(FsyncPolicy.EVERY_COMMAND, 4), clock)) {
            assertThat(engine.state()).isEqualTo(expected.snapshot());
            for (Object[] step : TRADER_SCRIPT) {
                Command command = (Command) step[0];
                long member = (Long) step[1];
                long trader = (Long) step[2];
                EventBatch batch = engine.process(command, member, trader);
                assertThat(batch.events()).isEqualTo(expected.process(command, member, trader));
                assertThat(batch.traderId()).isEqualTo(trader);
                newBatches.add(batch);
            }
            assertThatIllegalArgumentException().isThrownBy(() -> engine.process(new CancelOrder(1), 0, 1));
            assertThatIllegalArgumentException().isThrownBy(() -> engine.process(new CancelOrder(1), 1, -1));
            assertThat(engine.recovery().lastCommandSequence()).isEqualTo(5);
        }
        assertThat(expected.snapshot().traders()).isNotEmpty();
        assertThat(newBatches).anySatisfy(b -> assertThat(b.events()).anySatisfy(e ->
                assertThat(e).isInstanceOfSatisfying(TradeExecuted.class, t -> assertThat(t.takerTraderId()).isEqualTo(3))));
        byte[] commandsFile = Files.readAllBytes(directory.resolve(JournaledEngine.COMMANDS_FILE));
        assertThat(commandsFile[8 + 5]).as("the file keeps its version 9 header").isEqualTo((byte) 9);

        for (JournalOptions options : List.of(new JournalOptions(FsyncPolicy.OS, 0),
                new JournalOptions(FsyncPolicy.OS, 4))) {
            try (JournaledEngine reopened = JournaledEngine.open(directory, INSTRUMENT, options, clock)) {
                assertThat(reopened.state()).isEqualTo(expected.snapshot());
            }
        }
        List<EventBatch> recorded = new ArrayList<>();
        try (JournalReader<EventBatch> events = JournalReader.events(directory.resolve(JournaledEngine.EVENTS_FILE))) {
            for (EventBatch batch = events.next(); batch != null; batch = events.next()) {
                recorded.add(batch);
            }
        }
        List<EventBatch> all = new ArrayList<>(oldBatches);
        all.addAll(newBatches);
        assertThat(recorded).isEqualTo(all);
        List<JournalEntry> entries = new ArrayList<>();
        try (JournalReader<JournalEntry> commands = JournalReader.commands(directory.resolve(JournaledEngine.COMMANDS_FILE))) {
            for (JournalEntry entry = commands.next(); entry != null; entry = commands.next()) {
                entries.add(entry);
            }
        }
        assertThat(entries.subList(0, 5)).isEqualTo(oldEntries);
        assertThat(entries).extracting(JournalEntry::traderId).containsExactly(0L, 0L, 0L, 0L, 0L,
                0L, 7L, 3L, 3L, 8L, 7L, 0L, 3L, 7L, 7L, 0L);

        assertThat(ReplayTool.run(new String[] {directory.toString(), "--verify"},
                new java.io.PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new java.io.PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)))
                .as("the replay tool regenerates every batch, traders included").isEqualTo(ReplayTool.OK);
    }

    private static final byte[] SECRET = "a replication secret of 32 bytes or more".getBytes(StandardCharsets.UTF_8);

    @Test
    @Rulebook({"RS-013", "RS-014", "MB-005"})
    void traderRecordsAreSealedAndReplicatedLikeAnyOther(@TempDir Path standbyRoot) throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        JournalSealing sealing = new JournalSealing(keys.getPrivate(), keys.getPublic(), Duration.ofHours(1));
        Path primary = directory.resolve(INSTRUMENT.symbol());
        Path replica = standbyRoot.resolve(INSTRUMENT.symbol());
        try (ReplicaServer standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET)) {
            try (JournaledEngine engine = JournaledEngine.open(primary, INSTRUMENT, new JournalOptions(
                    FsyncPolicy.GROUP, 0, sealing, new ReplicationTarget("127.0.0.1", standby.port(), SECRET,
                            Duration.ofSeconds(2))), clock)) {
                for (Object[] step : TRADER_SCRIPT) {
                    engine.process((Command) step[0], (Long) step[1], (Long) step[2]);
                    engine.sync();
                }
            }
        }
        for (String file : List.of(JournaledEngine.COMMANDS_FILE, JournalSealer.FILE)) {
            assertThat(Files.readAllBytes(replica.resolve(file))).as(file)
                    .isEqualTo(Files.readAllBytes(primary.resolve(file)));
        }
        assertThat(JournalSealer.verify(primary.resolve(JournaledEngine.COMMANDS_FILE), primary.resolve(JournalSealer.FILE),
                INSTRUMENT.symbol(), keys.getPublic()).seals()).last()
                .extracting(JournalSealer.Seal::lastSequence).isEqualTo((long) TRADER_SCRIPT.length);
        JournaledEngine original = JournaledEngine.open(primary, INSTRUMENT, new JournalOptions(FsyncPolicy.OS, 0, sealing),
                clock);
        JournaledEngine promoted = JournaledEngine.open(replica, INSTRUMENT, new JournalOptions(FsyncPolicy.OS, 0, sealing),
                clock);
        try (original; promoted) {
            assertThat(promoted.state()).isEqualTo(original.state());
            assertThat(promoted.state().traders()).isNotEmpty();
        }
    }

    @Test
    @Rulebook({"RS-001", "MB-006", "RK-013"})
    void recordsNameTheTradersOfTradesAndTraderEvents() throws IOException {
        try (JournaledEngine engine = JournaledEngine.open(directory, INSTRUMENT,
                new JournalOptions(FsyncPolicy.OS, 0), new ManualClock(1_759_910_400_000_000L))) {
            for (Object[] step : TRADER_SCRIPT) {
                engine.process((Command) step[0], (Long) step[1], (Long) step[2]);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(RecordsExport.run(new String[] {directory.toString()},
                new java.io.PrintStream(out, true, StandardCharsets.UTF_8),
                new java.io.PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8))).isZero();
        List<String> lines = out.toString(StandardCharsets.UTF_8).lines().toList();
        assertThat(lines.getFirst()).endsWith(",detail,trader_id,counterparty_trader_id");
        assertThat(lines).contains(
                "2025-10-08T08:00:00Z,JRNL,1,1,1,,TRADER_LIMITS_CHANGED,,,,,,,,\"MemberLimits[maxOrderQuantity=0,"
                        + " maxOrderNotional=0, priceCollarBps=0, maxOpenOrders=3, maxNetPosition=0]\",7,",
                "2025-10-08T08:00:00.000001Z,JRNL,2,2,1,1,NEW_ORDER,SELL,LIMIT,GTC,101,5,,,,7,",
                "2025-10-08T08:00:00.000002Z,JRNL,3,5,2,2,TRADE,BUY,,,101,2,1,1,,3,7");
        assertThat(lines).anyMatch(l -> l.contains(",2,,TRADER_SUSPENDED,,,,,1,,,,3,"))
                .anyMatch(l -> l.contains(",1,,MASS_CANCELLED,BOTH,,,,") && l.endsWith(",,,,7,"))
                .anyMatch(l -> l.contains(",NEW_ORDER,SELL,LIMIT,GTC,106,2,,,,0,"));
    }
}
