package io.github.ahmedberrada.lob.journal;

import static io.github.ahmedberrada.lob.journal.CommandStream.INSTRUMENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.Rulebook;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The standby keeps the primary's snapshots, never ahead of its journals, and a promoted standby starts from them. */
@Rulebook("RS-018")
class SnapshotReplicationTest {

    private static final byte[] SECRET = "a replication secret of 32 bytes or more".getBytes(StandardCharsets.UTF_8);
    private static final List<Command> COMMANDS = CommandStream.generate(18, 60);

    @TempDir
    Path primaryRoot;

    @TempDir
    Path standbyRoot;

    private final ManualClock clock = new ManualClock(1_759_910_400_000_000L);
    private ReplicaServer standby;
    /** Command connections a test opened itself. */
    private final List<ReplicationLink> held = new java.util.ArrayList<>();

    @AfterEach
    void stop() throws IOException {
        for (ReplicationLink link : held) {
            link.close();
        }
        if (standby != null) {
            standby.close();
        }
    }

    private int startStandby() throws IOException {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET);
        return standby.port();
    }

    private void stopStandby() throws IOException {
        standby.close();
        standby = null;
    }

    private static JournalOptions options(FsyncPolicy policy, int interval, int port) {
        return new JournalOptions(policy, interval, null, new ReplicationTarget("127.0.0.1", port, SECRET,
                Duration.ofSeconds(2)));
    }

    private Path primary() {
        return primaryRoot.resolve(INSTRUMENT.symbol());
    }

    private Path replica() {
        return standbyRoot.resolve(INSTRUMENT.symbol());
    }

    private JournaledEngine open(Path directory, JournalOptions options) throws IOException {
        return JournaledEngine.open(directory, INSTRUMENT, options, clock);
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("not within 20 s");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    private static void sent(JournaledEngine engine) {
        await(() -> engine.snapshotReplicator().idle());
    }

    private static List<String> names(List<Path> snapshots) {
        return snapshots.stream().map(p -> p.getFileName().toString()).toList();
    }

    private void promote() throws IOException {
        PrintStream quiet = new PrintStream(new ByteArrayOutputStream());
        assertThat(ReplicaTool.run(new String[] {standbyRoot.toString()}, quiet, quiet)).isZero();
    }

    /** On the standby, no snapshot is ahead of the event journal, nor the event journal ahead of the commands. */
    private void assertNothingAheadOnTheStandby() throws IOException {
        long commands;
        try (JournalReader<JournalEntry> reader = JournalReader.commands(replica().resolve(JournaledEngine
                .COMMANDS_FILE))) {
            while (reader.next() != null) {
                // read to the end
            }
            commands = reader.lastSequence();
        }
        long events;
        try (JournalReader<EventBatch> reader = JournalReader.events(replica().resolve(JournaledEngine.EVENTS_FILE))) {
            while (reader.next() != null) {
                // read to the end
            }
            events = reader.lastSequence();
        }
        assertThat(events).isLessThanOrEqualTo(commands);
        for (Path snapshot : SnapshotStore.newestFirst(replica())) {
            assertThat(SnapshotStore.sequence(snapshot)).isLessThanOrEqualTo(events);
        }
    }

    @Test
    void eachSnapshotReachesTheStandbyByteForByteWithTheSameRetention() throws IOException {
        int port = startStandby();
        try (JournaledEngine engine = open(primary(), options(FsyncPolicy.EVERY_COMMAND, 5, port))) {
            for (int i = 0; i < 30; i++) {
                engine.process(COMMANDS.get(i));
                if (i % 5 == 4) {
                    sent(engine);
                    assertNothingAheadOnTheStandby();
                }
            }
            assertThat(engine.snapshotsReplicated()).isEqualTo(6);
            assertThat(engine.snapshotReplicationFailures()).isZero();
        }
        List<Path> kept = SnapshotStore.newestFirst(primary());
        assertThat(names(SnapshotStore.newestFirst(replica()))).as("the two newest, as on the primary")
                .isEqualTo(names(kept)).containsExactly("snapshot-00000000000000000030.snap",
                        "snapshot-00000000000000000025.snap");
        for (Path snapshot : kept) {
            assertThat(Files.readAllBytes(replica().resolve(snapshot.getFileName())))
                    .isEqualTo(Files.readAllBytes(snapshot));
        }
        byte[] events = Files.readAllBytes(primary().resolve(JournaledEngine.EVENTS_FILE));
        byte[] copied = Files.readAllBytes(replica().resolve(JournaledEngine.EVENTS_FILE));
        assertThat(copied).as("the event journal up to the last snapshot").isEqualTo(Arrays.copyOf(events,
                copied.length));
    }

    @Test
    @Rulebook({"RS-005", "RS-007", "RS-016", "RS-018"})
    void aPromotedStandbyRecoversFromTheNewestSnapshotAndReplaysOnlyTheTail() throws IOException {
        int port = startStandby();
        try (JournaledEngine engine = open(primary(), options(FsyncPolicy.GROUP, 10, port))) {
            for (int i = 0; i < 47; i++) {
                engine.process(COMMANDS.get(i));
                if (i % 4 == 3) {
                    engine.sync();                                  // groups of four
                }
            }
            engine.sync();
            sent(engine);
            assertThat(engine.snapshotsReplicated()).isPositive();
        }
        assertNothingAheadOnTheStandby();
        stopStandby();
        long newest = SnapshotStore.sequence(SnapshotStore.newestFirst(replica()).get(0));
        assertThat(newest).isEqualTo(SnapshotStore.sequence(SnapshotStore.newestFirst(primary()).get(0)));
        promote();

        JournaledEngine original = open(primary(), new JournalOptions(FsyncPolicy.OS, 0));
        JournaledEngine promoted = open(replica(), new JournalOptions(FsyncPolicy.OS, 0));
        try (original; promoted) {
            RecoveryReport report = promoted.recovery();
            assertThat(report.snapshotSequence()).as("started from the replicated snapshot").isEqualTo(newest);
            assertThat(report.commandsReplayed()).as("only the tail").isEqualTo(47 - newest);
            assertThat(report.lastCommandSequence()).isEqualTo(47);
            assertThat(promoted.state()).as("the same venue").isEqualTo(original.state());
        }
        assertThat(Files.readAllBytes(replica().resolve(JournaledEngine.EVENTS_FILE)))
                .as("its event journal completed to the primary's, byte for byte (RS-007, RS-009)")
                .isEqualTo(Files.readAllBytes(primary().resolve(JournaledEngine.EVENTS_FILE)));
    }

    @Test
    @Rulebook({"RS-005", "RS-018"})
    void aCorruptReplicatedSnapshotIsIgnoredOnPromotionForAnOlderOne() throws IOException {
        int port = startStandby();
        try (JournaledEngine engine = open(primary(), options(FsyncPolicy.EVERY_COMMAND, 10, port))) {
            for (int i = 0; i < 25; i++) {
                engine.process(COMMANDS.get(i));
                if (i % 10 == 9) {
                    sent(engine);
                }
            }
        }
        stopStandby();
        Path newest = SnapshotStore.file(replica(), 20);
        byte[] damaged = Files.readAllBytes(newest);
        damaged[damaged.length / 2] ^= 0x10;
        Files.write(newest, damaged);
        promote();
        JournaledEngine original = open(primary(), new JournalOptions(FsyncPolicy.OS, 0));
        JournaledEngine promoted = open(replica(), new JournalOptions(FsyncPolicy.OS, 0));
        try (original; promoted) {
            assertThat(promoted.recovery().snapshotSequence()).as("the older snapshot").isEqualTo(10);
            assertThat(promoted.recovery().commandsReplayed()).isEqualTo(15);
            assertThat(promoted.state()).isEqualTo(original.state());
        }
    }

    @Test
    void aStandbyThatConnectsGetsTheSnapshotRecoveryStartedFromAndAForeignEventJournalIsReset() throws IOException {
        try (JournaledEngine alone = open(primary(), new JournalOptions(FsyncPolicy.EVERY_COMMAND, 10))) {
            for (int i = 0; i < 25; i++) {
                alone.process(COMMANDS.get(i));                     // before there was a standby
            }
        }
        Files.createDirectories(replica());
        Files.write(replica().resolve(JournaledEngine.EVENTS_FILE), new byte[] {1, 2, 3});   // not the primary's
        int port = startStandby();
        try (JournaledEngine engine = open(primary(), options(FsyncPolicy.EVERY_COMMAND, 10, port))) {
            sent(engine);
            assertThat(engine.snapshotsReplicated()).isEqualTo(1);
        }
        assertThat(names(SnapshotStore.newestFirst(replica()))).containsExactly("snapshot-00000000000000000020.snap");
        assertThat(Files.readAllBytes(SnapshotStore.file(replica(), 20)))
                .isEqualTo(Files.readAllBytes(SnapshotStore.file(primary(), 20)));
        assertThat(Files.readAllBytes(replica().resolve(JournaledEngine.EVENTS_FILE)))
                .isEqualTo(Files.readAllBytes(primary().resolve(JournaledEngine.EVENTS_FILE)));
        assertNothingAheadOnTheStandby();
        try (JournaledEngine again = open(primary(), options(FsyncPolicy.EVERY_COMMAND, 10, port))) {
            sent(again);
            assertThat(again.snapshotsReplicated()).as("it holds it already").isZero();
        }
    }

    @Test
    @Rulebook({"RS-014", "RS-018"})
    void aSnapshotThatCannotBeSentNeitherHaltsNorDelaysThePrimary() throws Exception {
        int port = startStandby();
        try (FaultyProxy proxy = new FaultyProxy(port)) {
            JournaledEngine engine = open(primary(), options(FsyncPolicy.GROUP, 5, proxy.port()));
            proxy.stallNewConnections();                            // the snapshot connection, opened later, hangs
            for (int i = 0; i < 20; i++) {
                long start = System.nanoTime();
                engine.process(COMMANDS.get(i));
                engine.sync();
                assertThat(Duration.ofNanos(System.nanoTime() - start)).as("acknowledged at once")
                        .isLessThan(Duration.ofSeconds(1));
            }
            assertThat(engine.isStopped()).isFalse();
            assertThat(engine.snapshotReplicator().idle()).as("still trying to connect").isFalse();
            assertThat(Files.readAllBytes(replica().resolve(JournaledEngine.COMMANDS_FILE)))
                    .isEqualTo(Files.readAllBytes(primary().resolve(JournaledEngine.COMMANDS_FILE)));
            SnapshotReplicator replicator = engine.snapshotReplicator();
            assertThat(replicator.transferring()).as("connecting").isTrue();
            Assertions.assertTimeoutPreemptively(Duration.ofSeconds(5), engine::close);
            assertThat(replicator.transferring()).as("stopped before the directory lock was released").isFalse();
            DirectoryLock.acquire(primary()).close();
        }
        assertThat(SnapshotStore.newestFirst(replica())).isEmpty();
    }

    @Test
    void aSnapshotTheStandbyCannotStoreIsCountedAndTheNextOneGetsThrough() throws IOException {
        int port = startStandby();
        try (JournaledEngine engine = open(primary(), options(FsyncPolicy.EVERY_COMMAND, 5, port))) {
            Path blocked = Files.createDirectories(SnapshotStore.temporary(replica(), 5));
            Files.write(blocked.resolve("in-the-way"), new byte[1]);    // nothing can be written or deleted there
            for (int i = 0; i < 5; i++) {
                engine.process(COMMANDS.get(i));
            }
            sent(engine);
            assertThat(engine.snapshotReplicationFailures()).isEqualTo(1);
            assertThat(engine.snapshotsReplicated()).isZero();
            assertThat(engine.isStopped()).as("an optimisation, not a promise").isFalse();
            Files.delete(blocked.resolve("in-the-way"));
            Files.delete(blocked);
            for (int i = 5; i < 10; i++) {
                engine.process(COMMANDS.get(i));
            }
            sent(engine);
            assertThat(engine.snapshotsReplicated()).as("it reconnected").isEqualTo(1);
        }
        assertThat(names(SnapshotStore.newestFirst(replica()))).containsExactly("snapshot-00000000000000000010.snap");
    }

    @Test
    void aSnapshotDeletedBeforeItIsSentIsSkipped() throws IOException {
        int port = startStandby();
        try (JournaledEngine engine = open(primary(), options(FsyncPolicy.EVERY_COMMAND, 0, port))) {
            engine.process(COMMANDS.get(0));
            SnapshotReplicator replicator = engine.snapshotReplicator();
            replicator.offer(new SnapshotReplicator.Offer(1, 0, 0));    // no such file
            await(replicator::idle);
            assertThat(engine.snapshotReplicationFailures()).isZero();
            assertThat(engine.snapshotsReplicated()).isZero();
        }
        try (JournaledEngine alone = open(primary(), new JournalOptions(FsyncPolicy.OS, 0))) {
            assertThat(alone.snapshotsReplicated()).as("no standby").isZero();
            assertThat(alone.snapshotReplicationFailures()).isZero();
            assertThat(alone.snapshotReplicator()).isNull();
        }
    }

    // The protocol, spoken to the standby directly, as an attacker or a broken primary would.

    /**
     * A command connection that leaves {@code bytes} of commands confirmed on the standby, and stays open, as a
     * primary's does: snapshots are accepted only beside it (ADR-0028 §6).
     */
    private ReplicationLink commands(String symbol, long term, byte[] bytes) throws IOException {
        ReplicationLink link = ReplicationLink.asPrimary(new Socket("127.0.0.1", standby.port()), SECRET, symbol, term);
        held.add(link);
        assertThat(link.receive().type()).isEqualTo(Replication.WELCOME);
        link.send(Replication.DATA, ReplicationLink.body(out -> {
            out.writeByte(0);
            out.writeLong(Replication.size(standbyRoot.resolve(symbol).resolve(JournaledEngine.COMMANDS_FILE)));
            out.write(bytes);
        }));
        link.send(Replication.SYNC, ReplicationLink.body(out -> out.writeLong(1)));
        link.flush();
        assertThat(link.receive().type()).isEqualTo(Replication.ACK);
        return link;
    }

    private ReplicationLink snapshots(String symbol, long term) throws IOException {
        ReplicationLink link = ReplicationLink.asPrimary(new Socket("127.0.0.1", standby.port()), SECRET,
                Replication.SNAPSHOTS, symbol, term);
        assertThat(link.receive().type()).isEqualTo(Replication.WELCOME);
        return link;
    }

    private String refusal(String symbol, long term) {
        try (ReplicationLink link = snapshots(symbol, term)) {
            throw new AssertionError("welcomed");
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    private static ReplicationLink.Message offer(ReplicationLink link, long sequence, long commandsLength,
            long eventsLength, byte[] snapshot) throws IOException {
        link.send(Replication.OFFER, ReplicationLink.body(out -> {
            out.writeLong(sequence);
            out.writeLong(commandsLength);
            out.writeLong(eventsLength);
            out.writeLong(snapshot.length);
            out.write(Replication.sha256(snapshot));
        }));
        link.flush();
        return link.receive();
    }

    private static String refusalOf(ReplicationLink link, ReplicationLink.IoWriter... messages) {
        try (link) {
            for (ReplicationLink.IoWriter message : messages) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                java.io.DataOutputStream out = new java.io.DataOutputStream(bytes);
                message.write(out);
                byte[] all = bytes.toByteArray();
                link.send(all[0], Arrays.copyOfRange(all, 1, all.length));
            }
            link.flush();
            while (true) {
                link.receive();
            }
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    @Test
    @Rulebook({"RS-016", "RS-018"})
    void aSnapshotIsNeverAheadOfTheCommandsTheStandbyHoldsNorFromAnotherTerm() throws Exception {
        startStandby();
        assertThat(refusal("AAPL", 1)).as("before any command connection")
                .isEqualTo("the standby refused: no command journal of AAPL here: its commands connect first");
        commands("AAPL", 1, new byte[] {1, 2, 3});
        assertThat(refusal("AAPL", 2)).isEqualTo("the standby refused: snapshots at term 2 before the commands: its "
                + "commands connect first");
        Replication.writeTerm(standbyRoot, 3);
        assertThat(refusal("AAPL", 1)).isEqualTo("the standby refused: fenced: the standby is at term 3, the primary"
                + " at 1 (RS-016)");
        Replication.writeTerm(standbyRoot, 1);

        byte[] snapshot = {9, 8, 7, 6};
        try (ReplicationLink link = snapshots("AAPL", 1)) {
            ReplicationLink.Message ahead = offer(link, 5, 10, 0, snapshot);
            assertThat(ahead.type()).isEqualTo(Replication.DECLINE);
            assertThat(ahead.reader().readUTF()).isEqualTo("snapshot 5 needs 10 bytes of commands.journal, 3 are "
                    + "confirmed here");
            ReplicationLink.Message accepted = offer(link, 5, 3, 2, snapshot);
            assertThat(accepted.type()).isEqualTo(Replication.ACCEPT);
            assertThat(accepted.reader().readLong()).as("events held").isZero();
            link.send(Replication.EVENTS, ReplicationLink.body(out -> {
                out.writeLong(0);
                out.write(new byte[] {4, 5});
            }));
            link.send(Replication.SNAPSHOT, ReplicationLink.body(out -> {
                out.writeLong(0);
                out.write(snapshot, 0, 3);
            }));
            link.send(Replication.SNAPSHOT, ReplicationLink.body(out -> {
                out.writeLong(3);
                out.write(snapshot, 3, 1);
            }));
            link.flush();
            ReplicationLink.Message stored = link.receive();
            assertThat(stored.type()).isEqualTo(Replication.STORED);
            assertThat(stored.reader().readLong()).isEqualTo(5);
            ReplicationLink.Message held = offer(link, 5, 3, 2, snapshot);
            assertThat(held.reader().readUTF()).isEqualTo("it holds snapshot 5");
        }
        Path directory = standbyRoot.resolve("AAPL");
        assertThat(Files.readAllBytes(SnapshotStore.file(directory, 5))).isEqualTo(snapshot);
        assertThat(Files.readAllBytes(directory.resolve(JournaledEngine.EVENTS_FILE))).containsExactly(4, 5);

        try (ReplicationLink link = snapshots("AAPL", 1)) {
            link.send(Replication.RESET, new byte[0]);                  // the primary's events changed under these
            assertThat(offer(link, 6, 3, 0, snapshot).type()).isEqualTo(Replication.ACCEPT);
        }
        assertThat(SnapshotStore.newestFirst(directory)).as("reset: they needed the old events").isEmpty();
        assertThat(Replication.size(directory.resolve(JournaledEngine.EVENTS_FILE))).isZero();
    }

    @Test
    @Rulebook({"RS-016", "RS-018"})
    void snapshotsAreAcceptedOnlyBesideTheCommandConnectionAtTheirTerm() throws Exception {
        Path directory = Files.createDirectories(standbyRoot.resolve("AAPL"));
        Files.write(directory.resolve(JournaledEngine.COMMANDS_FILE), new byte[3]);  // held, from an earlier primary
        startStandby();
        assertThat(refusal("AAPL", 1)).as("no command connection").isEqualTo("the standby refused: no command "
                + "connection of AAPL at term 1: its commands connect first");

        ReplicationLink commands = commands("AAPL", 1, new byte[] {1, 2, 3});
        ReplicationLink link = snapshots("AAPL", 1);
        assertThat(offer(link, 5, 100, 0, new byte[] {1}).type()).as("beside it").isEqualTo(Replication.DECLINE);
        commands.close();                                               // its primary stopped, or lost the link
        String refused = null;
        for (long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos(); refused == null; ) {
            assertThat(System.nanoTime()).as("refused within 20 s").isLessThan(deadline);
            try {
                assertThat(offer(link, 5, 100, 0, new byte[] {1}).type()).isEqualTo(Replication.DECLINE);
            } catch (IOException e) {
                refused = e.getMessage();
            }
        }
        link.close();
        assertThat(refused).as("each offer checks it again").isEqualTo("the standby refused: no command connection "
                + "of AAPL at term 1: its commands connect first");
    }

    @Test
    void anOfferThatBreaksTheProtocolIsRefusedAndNothingIsStored() throws Exception {
        startStandby();
        commands("AAPL", 1, new byte[] {1, 2, 3});
        Path directory = standbyRoot.resolve("AAPL");
        byte[] snapshot = {9, 8, 7, 6};
        byte[] hash = Replication.sha256(snapshot);
        ReplicationLink.IoWriter good = out -> {
            out.writeByte(Replication.OFFER);
            out.writeLong(5);
            out.writeLong(3);
            out.writeLong(2);
            out.writeLong(4);
            out.write(hash);
        };
        assertThat(refusalOf(snapshots("AAPL", 1), out -> {
            out.writeByte(Replication.OFFER);
            out.writeLong(0);
        })).isEqualTo("the standby refused: bad snapshot offer");
        assertThat(refusalOf(snapshots("AAPL", 1), out -> {
            out.writeByte(Replication.OFFER);
            out.writeLong(5);
            out.writeLong(3);
            out.writeLong(2);
            out.writeLong(0);                                           // empty: no snapshot is
            out.write(hash);
        })).isEqualTo("the standby refused: bad snapshot offer");
        assertThat(refusalOf(snapshots("AAPL", 1), out -> {
            out.writeByte(Replication.OFFER);
            out.writeLong(5);
            out.writeLong(3);
            out.writeLong(2);
            out.writeLong(FrameReader.HEADER_BYTES + FrameReader.MAX_PAYLOAD_BYTES + 1);  // more than one frame
            out.write(hash);
        })).isEqualTo("the standby refused: bad snapshot offer");
        assertThat(refusalOf(snapshots("AAPL", 1), out -> out.writeByte(Replication.SYNC)))
                .isEqualTo("the standby refused: unexpected message 7");
        assertThat(refusalOf(snapshots("AAPL", 1), good, out -> {
            out.writeByte(Replication.EVENTS);
            out.writeLong(1);                                           // it holds none
            out.write(new byte[1]);
        })).isEqualTo("the standby refused: events out of place for snapshot 5");
        assertThat(refusalOf(snapshots("AAPL", 1), good, out -> {
            out.writeByte(Replication.EVENTS);
            out.writeLong(0);
            out.write(new byte[3]);                                     // two were offered
        })).isEqualTo("the standby refused: events beyond snapshot 5");
        ReplicationLink.IoWriter events = out -> {
            out.writeByte(Replication.EVENTS);
            out.writeLong(Replication.size(directory.resolve(JournaledEngine.EVENTS_FILE)));
            out.write(new byte[2]);
        };
        Files.deleteIfExists(directory.resolve(JournaledEngine.EVENTS_FILE));
        assertThat(refusalOf(snapshots("AAPL", 1), good, events, out -> {
            out.writeByte(Replication.SNAPSHOT);
            out.writeLong(2);
            out.write(snapshot);
        })).isEqualTo("the standby refused: snapshot 5 out of place");
        Files.deleteIfExists(directory.resolve(JournaledEngine.EVENTS_FILE));
        assertThat(refusalOf(snapshots("AAPL", 1), good, events, out -> {
            out.writeByte(Replication.SNAPSHOT);
            out.writeLong(0);
            out.write(new byte[5]);
        })).isEqualTo("the standby refused: snapshot 5 longer than offered");
        Files.deleteIfExists(directory.resolve(JournaledEngine.EVENTS_FILE));
        assertThat(refusalOf(snapshots("AAPL", 1), good, events, out -> {
            out.writeByte(Replication.SNAPSHOT);
            out.writeLong(0);
            out.write(new byte[] {9, 8, 7, 0});                         // changed after it was hashed
        })).isEqualTo("the standby refused: snapshot 5 does not match its SHA-256");
        assertThat(SnapshotStore.newestFirst(directory)).isEmpty();
        assertThat(Files.exists(SnapshotStore.temporary(directory, 5))).isFalse();
        try (Socket socket = new Socket("127.0.0.1", standby.port())) {
            ReplicationLink link = ReplicationLink.asPrimary(socket, SECRET, (byte) 7, "AAPL", 1);
            assertThatThrownBy(link::receive).hasMessage("the standby refused: no such channel: 7");
        }
    }

    @Test
    void aLongCatchUpIsPacedOnThePrimaryAndForcedAsItGoesOnTheStandby() throws Exception {
        startStandby();
        commands("AAPL", 1, new byte[] {1, 2, 3});
        Path directory = Files.createDirectories(primaryRoot.resolve("AAPL"));
        byte[] events = new byte[(int) ReplicaSnapshots.FORCE_EVERY_BYTES + Replication.MAX_DATA_BYTES + 5];
        new java.util.Random(7).nextBytes(events);                     // the standby interprets none of it
        Files.write(directory.resolve(JournaledEngine.EVENTS_FILE), events);
        Files.write(SnapshotStore.file(directory, 1), new byte[] {1, 2});
        long rate = 24L << 20;
        long started = System.nanoTime();
        try (SnapshotReplicator replicator = new SnapshotReplicator(directory, "AAPL", new ReplicationTarget(
                "127.0.0.1", standby.port(), SECRET, Duration.ofSeconds(5)), rate)) {
            replicator.offer(new SnapshotReplicator.Offer(1, 3, events.length));
            await(replicator::idle);
            assertThat(replicator.failures()).isZero();
            assertThat(replicator.replicated()).isEqualTo(1);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - started)).as("no faster than the rate")
                .isGreaterThanOrEqualTo(Duration.ofMillis(events.length * 1_000L / rate));
        assertThat(Files.readAllBytes(standbyRoot.resolve("AAPL").resolve(JournaledEngine.EVENTS_FILE)))
                .isEqualTo(events);
        assertThat(Files.readAllBytes(SnapshotStore.file(standbyRoot.resolve("AAPL"), 1))).containsExactly(1, 2);
    }

    @Test
    void aNewSnapshotConnectionReplacesTheOneHeld() throws Exception {
        startStandby();
        commands("AAPL", 1, new byte[] {1, 2, 3});
        ReplicationLink stale = snapshots("AAPL", 1);
        ReplicationLink restarted = snapshots("AAPL", 1);
        assertThatThrownBy(stale::receive).isInstanceOf(IOException.class);
        stale.close();
        assertThat(offer(restarted, 1, 3, 0, new byte[] {1}).type()).isEqualTo(Replication.ACCEPT);
        restarted.close();
    }

    @Test
    void snapshotConnectionsHaveALimitOfTheirOwnAndNeverTakeACommandConnectionsPlace() throws Exception {
        standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, SECRET, null, 2, 1);
        commands("AAPL", 1, new byte[] {1, 2, 3});
        ReplicationLink held = snapshots("AAPL", 1);
        commands("MSFT", 1, new byte[] {1});                           // with every snapshot place taken
        assertThat(refusal("MSFT", 1)).isEqualTo("the standby refused: more than 1 snapshot connections at once");
        ReplicationLink replacement = snapshots("AAPL", 1);             // takes the place of the one it replaces
        assertThatThrownBy(held::receive).isInstanceOf(IOException.class);
        held.close();
        assertThat(offer(replacement, 1, 3, 0, new byte[] {1}).type()).isEqualTo(Replication.ACCEPT);
        replacement.close();
        try (ReplicationLink third = ReplicationLink.asPrimary(new Socket("127.0.0.1", standby.port()), SECRET, "IBM",
                1)) {
            assertThatThrownBy(third::receive).hasMessage("the standby refused: more than 2 instruments replicated at "
                    + "once");
        }
    }

    /** A standby that knows the secret and answers a snapshot offer as scripted. */
    @FunctionalInterface
    private interface Script {
        void run(ReplicationLink link) throws IOException;
    }

    private long failuresAgainst(Script script) throws Exception {
        try (ServerSocket fake = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon(true).start(() -> {
                try (Socket socket = fake.accept()) {
                    ReplicationLink link = ReplicationLink.asStandby(socket);
                    link.authenticate(SECRET, link.readHello());
                    script.run(link);
                    link.flush();
                    socket.getInputStream().readAllBytes();
                } catch (IOException e) {
                    // the primary hung up
                }
            });
            Path directory = Files.createDirectories(primaryRoot.resolve("fake").resolve("AAPL"));
            Files.write(SnapshotStore.file(directory, 1), new byte[] {1, 2});
            try (SnapshotReplicator replicator = new SnapshotReplicator(directory, "AAPL", new ReplicationTarget(
                    "127.0.0.1", fake.getLocalPort(), SECRET, Duration.ofSeconds(5)))) {
                replicator.offer(new SnapshotReplicator.Offer(1, 0, 0));
                await(replicator::idle);
                return replicator.failures();
            }
        }
    }

    private static void welcome(ReplicationLink link) throws IOException {
        link.send(Replication.WELCOME, ReplicationLink.body(out -> {
            out.writeLong(1);
            out.writeLong(0);
            out.write(Replication.sha256(Path.of("none"), 0));
            out.writeLong(0);
        }));
        link.flush();
        link.receive();                                                 // the offer
    }

    @Test
    void aDeclinedOfferIsCountedAndTheNextGoesOnTheSameConnection() throws Exception {
        try (ServerSocket fake = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon(true).start(() -> {
                try (Socket socket = fake.accept()) {
                    fake.close();                                       // a second connection is refused
                    ReplicationLink link = ReplicationLink.asStandby(socket);
                    link.authenticate(SECRET, link.readHello());
                    welcome(link);
                    link.send(Replication.DECLINE, ReplicationLink.body(out -> out.writeUTF("not yet")));
                    link.flush();
                    link.receive();                                     // the next offer
                    link.send(Replication.ACCEPT, ReplicationLink.body(out -> out.writeLong(0)));
                    link.flush();
                    link.receive();                                     // the snapshot
                    link.send(Replication.STORED, ReplicationLink.body(out -> out.writeLong(2)));
                    link.flush();
                    socket.getInputStream().readAllBytes();
                } catch (IOException e) {
                    // the primary hung up
                }
            });
            Path directory = Files.createDirectories(primaryRoot.resolve("fake").resolve("AAPL"));
            Files.write(SnapshotStore.file(directory, 1), new byte[] {1, 2});
            Files.write(SnapshotStore.file(directory, 2), new byte[] {3, 4});
            try (SnapshotReplicator replicator = new SnapshotReplicator(directory, "AAPL", new ReplicationTarget(
                    "127.0.0.1", fake.getLocalPort(), SECRET, Duration.ofSeconds(5)))) {
                replicator.offer(new SnapshotReplicator.Offer(1, 0, 0));
                await(replicator::idle);
                assertThat(replicator.failures()).isEqualTo(1);
                assertThat(replicator.lastFailure()).hasMessage("snapshot 1 of AAPL did not reach the standby: "
                        + "java.io.IOException: the standby declined it: not yet");
                replicator.offer(new SnapshotReplicator.Offer(2, 0, 0));
                await(replicator::idle);
                assertThat(replicator.failures()).as("not reconnected: that would be refused").isEqualTo(1);
                assertThat(replicator.replicated()).isEqualTo(1);
            }
        }
    }

    @Test
    void thePrimaryCountsAStandbyThatBreaksTheSnapshotProtocolAsAFailure() throws Exception {
        assertThat(failuresAgainst(link -> link.send(Replication.ACK, new byte[0]))).as("no welcome").isEqualTo(1);
        assertThat(failuresAgainst(link -> {
            welcome(link);
            link.send(Replication.DECLINE, ReplicationLink.body(out -> out.writeUTF("no")));
        })).isEqualTo(1);
        assertThat(failuresAgainst(link -> {
            welcome(link);
            link.send(Replication.STORED, new byte[0]);
        })).as("not an acceptance").isEqualTo(1);
        assertThat(failuresAgainst(link -> {
            welcome(link);
            link.send(Replication.ACCEPT, ReplicationLink.body(out -> out.writeLong(0)));
            link.flush();
            link.receive();
            link.send(Replication.STORED, ReplicationLink.body(out -> out.writeLong(2)));
        })).as("another snapshot stored").isEqualTo(1);
        assertThat(failuresAgainst(link -> {
            welcome(link);
            link.send(Replication.ACCEPT, ReplicationLink.body(out -> out.writeLong(0)));
            link.flush();
            link.receive();
            link.send(Replication.ACK, ReplicationLink.body(out -> out.writeLong(1)));
        })).as("not a confirmation").isEqualTo(1);
        assertThat(failuresAgainst(link -> {
            welcome(link);
            link.send(Replication.ACCEPT, ReplicationLink.body(out -> out.writeLong(0)));
            link.flush();
            link.receive();
            link.send(Replication.STORED, ReplicationLink.body(out -> out.writeLong(1)));
        })).as("stored").isZero();
    }
}
