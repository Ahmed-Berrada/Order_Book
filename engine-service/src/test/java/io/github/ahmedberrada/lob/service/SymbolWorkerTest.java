package io.github.ahmedberrada.lob.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ahmedberrada.lob.core.Instrument;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MatchingEngine;
import io.github.ahmedberrada.lob.core.OrderBook;
import io.github.ahmedberrada.lob.core.Rulebook;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.journal.EventBatch;
import io.github.ahmedberrada.lob.journal.FsyncPolicy;
import io.github.ahmedberrada.lob.journal.JournalOptions;
import io.github.ahmedberrada.lob.journal.JournaledEngine;
import io.github.ahmedberrada.lob.journal.ReplicaServer;
import io.github.ahmedberrada.lob.journal.ReplicationTarget;
import io.github.ahmedberrada.lob.service.RequestRefusedException.Reason;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SymbolWorkerTest {

    private static final Instrument INSTRUMENT = new Instrument("WRK", 1_000, 10_000);
    private static final JournalOptions NO_SNAPSHOTS = new JournalOptions(FsyncPolicy.OS, 0);

    @TempDir
    Path directory;

    private final BlockingClock clock = new BlockingClock();
    private final List<LogRecord> log = new CopyOnWriteArrayList<>();
    private final Logger logger = Logger.getLogger(SymbolWorker.class.getName());
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            log.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private SymbolWorker worker;

    @BeforeEach
    void captureLog() {
        logger.addHandler(capture);
    }

    /** The halt is logged once, at ERROR, with the symbol: the runbook starts from that line. */
    private void assertHaltLoggedOnce() {
        assertThat(log).filteredOn(r -> r.getMessage().contains("halted")).singleElement()
                .satisfies(r -> assertThat(r.getLevel()).isEqualTo(Level.SEVERE))
                .satisfies(r -> assertThat(r.getMessage()).startsWith("Instrument WRK halted"));
    }

    private SymbolWorker start(JournalOptions options, int capacity) throws IOException {
        worker = new SymbolWorker(JournaledEngine.open(directory, INSTRUMENT, options, clock), capacity);
        return worker;
    }

    @AfterEach
    void stop() throws IOException {
        logger.removeHandler(capture);
        clock.open();
        if (worker != null) {
            worker.close();
        }
    }

    private static LimitOrder buy(long price, long quantity) {
        return new LimitOrder(Side.BUY, price, quantity);
    }

    private static void assertRefused(CompletableFuture<?> future, Reason reason) {
        assertThatThrownBy(future::join).isInstanceOf(CompletionException.class)
                .cause().isInstanceOfSatisfying(RequestRefusedException.class, e -> assertThat(e.reason()).isEqualTo(reason));
    }

    @Test
    @Rulebook({"OE-003", "OE-004"})
    void processesCommandsOneAtATimeInQueueOrder() throws IOException {
        start(NO_SNAPSHOTS, 1_000);
        List<LimitOrder> commands = new ArrayList<>();
        List<CompletableFuture<EventBatch>> futures = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            LimitOrder order = new LimitOrder(i % 2 == 0 ? Side.BUY : Side.SELL, 95 + i % 11, 1 + i % 7);
            commands.add(order);
            futures.add(worker.submit(order));
        }

        MatchingEngine sequential = new MatchingEngine(INSTRUMENT);
        for (int i = 0; i < commands.size(); i++) {
            EventBatch batch = futures.get(i).join();
            assertThat(batch.commandSequence()).isEqualTo(i + 1);
            assertThat(batch.events()).isEqualTo(sequential.process(commands.get(i)));
        }
    }

    @Test
    @Rulebook("RS-018")
    void aSnapshotThatDoesNotReachTheStandbyIsLoggedAndTheInstrumentGoesOn(@TempDir Path standbyRoot) throws Exception {
        byte[] secret = "a replication secret of 32 bytes or more".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (ReplicaServer standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, secret)) {
            Path blocked = Files.createDirectories(standbyRoot.resolve("WRK")
                    .resolve("snapshot-00000000000000000001.snap.tmp"));
            Files.write(blocked.resolve("in-the-way"), new byte[1]);         // the standby cannot store a snapshot
            start(new JournalOptions(FsyncPolicy.EVERY_COMMAND, 1, null, new ReplicationTarget("127.0.0.1",
                    standby.port(), secret, java.time.Duration.ofSeconds(2))), 10);
            worker.submit(buy(100, 1)).join();
            for (int wait = 0; worker.snapshotReplicationFailures() == 0 && wait < 2_000; wait++) {
                Thread.sleep(10);
            }
            worker.submit(buy(99, 1)).join();
            assertThat(worker.isHalted()).isFalse();
            assertThat(worker.snapshotsReplicated()).isZero();
            assertThat(log).anySatisfy(r -> {
                assertThat(r.getLevel()).isEqualTo(Level.WARNING);
                assertThat(r.getMessage()).isEqualTo("Instrument WRK: a snapshot did not reach the standby, which "
                        + "keeps an older one (RS-018)");
                assertThat(r.getThrown()).hasMessageStartingWith("snapshot 1 of WRK did not reach the standby");
            });
            worker.close();
            worker = null;
        }
    }

    @Test
    @Rulebook("RS-018")
    void aCatchUpSnapshotThatFailsIsLoggedWhileTheInstrumentIsQuiet(@TempDir Path standbyRoot) throws Exception {
        try (JournaledEngine alone = JournaledEngine.open(directory, INSTRUMENT, new JournalOptions(
                FsyncPolicy.EVERY_COMMAND, 1), clock)) {
            alone.process(buy(100, 1));                                   // snapshot 1, before there was a standby
        }
        byte[] secret = "a replication secret of 32 bytes or more".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (ReplicaServer standby = ReplicaServer.start(standbyRoot, "127.0.0.1", 0, secret)) {
            Path blocked = Files.createDirectories(standbyRoot.resolve("WRK")
                    .resolve("snapshot-00000000000000000001.snap.tmp"));
            Files.write(blocked.resolve("in-the-way"), new byte[1]);         // the standby cannot store it
            start(new JournalOptions(FsyncPolicy.EVERY_COMMAND, 1, null, new ReplicationTarget("127.0.0.1",
                    standby.port(), secret, java.time.Duration.ofSeconds(2))), 10);
            for (int wait = 0; log.isEmpty() && wait < 2_000; wait++) {     // no command: nothing is flushed
                Thread.sleep(10);
            }
            assertThat(log).singleElement().satisfies(r -> {
                assertThat(r.getLevel()).isEqualTo(Level.WARNING);
                assertThat(r.getMessage()).isEqualTo("Instrument WRK: a snapshot did not reach the standby, which "
                        + "keeps an older one (RS-018)");
                assertThat(r.getThrown()).hasMessageStartingWith("snapshot 1 of WRK did not reach the standby");
            });
            assertThat(worker.isHalted()).isFalse();
            worker.close();
            worker = null;
        }
    }

    @Test
    void booksAreCopiedOnTheInstrumentThread() throws IOException {
        start(NO_SNAPSHOTS, 10);
        worker.submit(buy(100, 5));
        worker.submit(buy(99, 3));
        worker.submit(buy(98, 1));
        worker.submit(new LimitOrder(Side.SELL, 101, 2));

        BookSnapshot book = worker.book(2).join();

        assertThat(book.lastCommandSequence()).isEqualTo(4);
        assertThat(book.bids()).containsExactly(new OrderBook.Level(100, 5, 1), new OrderBook.Level(99, 3, 1));
        assertThat(book.asks()).containsExactly(new OrderBook.Level(101, 2, 1));
        assertThat(worker.restingQuantity(1).join()).isEqualTo(5);
        assertThat(worker.restingQuantity(42).join()).isZero();
    }

    @Test
    @Rulebook("OE-005")
    void fullQueueRefusesAtOnceWithoutJournaling() throws Exception {
        start(NO_SNAPSHOTS, 2);
        clock.close();
        CompletableFuture<EventBatch> inProgress = worker.submit(buy(100, 1));
        clock.awaitBlocked();
        CompletableFuture<EventBatch> queued1 = worker.submit(buy(100, 1));
        CompletableFuture<EventBatch> queued2 = worker.submit(buy(100, 1));

        CompletableFuture<EventBatch> refused = worker.submit(buy(100, 1));

        assertRefused(refused, Reason.OVERLOADED);
        clock.open();
        assertThat(Stream.of(inProgress, queued1, queued2).map(f -> f.join().commandSequence()))
                .containsExactly(1L, 2L, 3L);
        assertThat(worker.book(1).join().lastCommandSequence()).isEqualTo(3);
    }

    @Test
    @Rulebook("OE-006")
    void journalFailureHaltsCommandsButNotReads() throws Exception {
        start(new JournalOptions(FsyncPolicy.OS, 1), 10);
        clock.close();
        CompletableFuture<EventBatch> first = worker.submit(buy(100, 5));
        clock.awaitBlocked();
        CompletableFuture<EventBatch> queued = worker.submit(buy(100, 1));
        deleteDirectory();               // the snapshot after the first command will fail
        clock.open();

        assertThat(first.join().commandSequence()).isEqualTo(1);   // journaled: acknowledged
        assertRefused(queued, Reason.HALTED);
        assertThat(worker.isHalted()).isTrue();
        assertRefused(worker.submit(buy(100, 1)), Reason.HALTED);
        assertThat(worker.book(1).join().bids()).containsExactly(new OrderBook.Level(100, 5, 1));
        assertHaltLoggedOnce();
    }

    @Test
    @Rulebook("OE-006")
    void failedCommandWriteLeavesTheOutcomeUnknownAndHalts() throws Exception {
        start(NO_SNAPSHOTS, 10);
        worker.submit(buy(99, 1)).join();
        clock.close();
        CompletableFuture<EventBatch> unknown = worker.submit(buy(100, 5));
        clock.awaitBlocked();
        // Interrupting a thread closes the file channel it writes to: the next journal write fails.
        workerThread().interrupt();
        clock.open();

        assertThatThrownBy(unknown::join).cause().isInstanceOf(UncheckedIOException.class);
        assertThat(worker.isHalted()).isTrue();
        assertRefused(worker.submit(buy(100, 1)), Reason.HALTED);
        // The journal may hold the command the memory lacks: the book is not the venue's until recovery.
        assertRefused(worker.book(5), Reason.HALTED);
        assertHaltLoggedOnce();
        assertThat(log.get(0).getThrown()).isInstanceOf(UncheckedIOException.class);    // with its cause
    }

    @Test
    void interruptedCloseCanBeRetried() throws Exception {
        start(NO_SNAPSHOTS, 10);
        clock.close();
        CompletableFuture<EventBatch> inProgress = worker.submit(buy(100, 1));
        clock.awaitBlocked();

        Thread.currentThread().interrupt();
        assertThatThrownBy(worker::close).isInstanceOf(IOException.class).hasMessageContaining("interrupted");
        assertThat(Thread.interrupted()).isTrue();

        clock.open();
        worker.close();
        assertThat(inProgress.join().commandSequence()).isEqualTo(1);
        worker = null;
    }

    @Test
    @Rulebook("OE-007")
    void shutdownProcessesWhatIsQueuedThenRefuses() throws Exception {
        start(NO_SNAPSHOTS, 10);
        clock.close();
        List<CompletableFuture<EventBatch>> accepted = new ArrayList<>();
        accepted.add(worker.submit(buy(100, 1)));
        clock.awaitBlocked();
        accepted.add(worker.submit(buy(100, 2)));
        accepted.add(worker.submit(buy(100, 3)));

        Thread closer = Thread.ofPlatform().start(() -> {
            try {
                worker.close();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
        while (worker.isAccepting()) {
            Thread.onSpinWait();                        // until close() has started
        }
        CompletableFuture<EventBatch> late = worker.submit(buy(100, 4));
        clock.open();
        closer.join();

        assertRefused(late, Reason.STOPPED);
        assertThat(accepted).allSatisfy(f -> assertThat(f.join().events()).hasSize(2));
        try (JournaledEngine reopened = JournaledEngine.open(directory, INSTRUMENT, NO_SNAPSHOTS, clock)) {
            assertThat(reopened.lastCommandSequence()).isEqualTo(3);
        }
        worker = null;
    }

    private static Thread workerThread() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("lob-" + INSTRUMENT.symbol())).findFirst().orElseThrow();
    }

    private void deleteDirectory() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
        }
        Files.delete(directory);
    }
}
