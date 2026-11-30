package io.github.ahmedberrada.lob.journal;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The primary's side of snapshot replication (RS-018, ADR-0028): sends the standby each new snapshot of an instrument,
 * with the event journal up to it, so that a promoted standby recovers from the snapshot and replays only the commands
 * after it.
 *
 * <p>Off the instrument's thread, which only hands it an {@link Offer}, and on a connection of its own: a transfer can
 * neither delay nor break the synchronous replication of the command journal (RS-014). It is best effort. A failed
 * transfer is counted and kept for the caller to report, the connection dropped, and the next offer reconnects,
 * comparing the event journals again; an offer the standby declines is counted too, but the connection stays up for
 * the next. The instrument goes on. Only the newest offer waits: one that a newer snapshot overtakes is dropped.
 */
final class SnapshotReplicator implements AutoCloseable {

    /** How long connecting, comparing the event journals, or one transfer may take before the connection is closed. */
    static final Duration DEADLINE = ReplicationClient.CATCH_UP;

    /**
     * The fastest the event journal is sent, in bytes per second: a catch-up of gigabytes after a reset or a late join
     * then fills neither the network nor the standby's device, which the command link shares, at once. A transfer's
     * deadline grows by the time its events take at this rate.
     */
    static final long EVENTS_BYTES_PER_SECOND = 64L << 20;

    /** How long closing waits for a transfer it ended to stop. */
    static final Duration CLOSING = Duration.ofSeconds(2);

    /** Shared by every instrument; each sends one transfer at a time. */
    private static final ExecutorService SENDERS = Executors.newFixedThreadPool(2, r -> {
        Thread thread = new Thread(r, "lob-snapshot-replication");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * A snapshot to send, and the lengths of the journals once every command up to it was recorded: whole records,
     * the command journal's already confirmed by the standby, the event journal's covering the snapshot.
     */
    record Offer(long sequence, long commandsLength, long eventsLength) {
    }

    private final Path directory;
    private final String symbol;
    private final ReplicationTarget target;
    private final long term;
    private final long eventsBytesPerSecond;
    private final AtomicReference<Offer> pending = new AtomicReference<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final AtomicLong replicated = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    /** Held while a transfer runs: closing waits for it to end, so nothing reads the journals after the close. */
    private final ReentrantLock sending = new ReentrantLock();
    private volatile IOException lastFailure;
    private volatile boolean closed;
    private volatile Socket connecting;
    private volatile ReplicationLink link;
    private long standbyEvents;                         // the sending thread's, one transfer at a time
    private long standbyNewest;

    SnapshotReplicator(Path directory, String symbol, ReplicationTarget target) throws IOException {
        this(directory, symbol, target, EVENTS_BYTES_PER_SECOND);
    }

    /** @param eventsBytesPerSecond the fastest the event journal is sent (for tests) */
    SnapshotReplicator(Path directory, String symbol, ReplicationTarget target, long eventsBytesPerSecond)
            throws IOException {
        this.eventsBytesPerSecond = eventsBytesPerSecond;
        this.directory = directory;
        this.symbol = symbol;
        this.target = target;
        this.term = Replication.primaryTerm(directory);
    }

    /** Sends this snapshot when the sender is free, instead of any offer still waiting. Never blocks. */
    void offer(Offer offer) {
        if (closed) {
            return;
        }
        pending.set(offer);
        if (scheduled.compareAndSet(false, true)) {
            SENDERS.execute(this::drain);
        }
    }

    /** Snapshots the standby has stored. */
    long replicated() {
        return replicated.get();
    }

    /** Transfers that failed: the standby keeps an older snapshot, or none, and recovers from it. */
    long failures() {
        return failures.get();
    }

    /** Why the latest failed transfer failed, or null. */
    IOException lastFailure() {
        return lastFailure;
    }

    /** Whether a transfer is under way. */
    boolean transferring() {
        return sending.isLocked();
    }

    /** Whether no offer is waiting or being sent. */
    boolean idle() {
        return pending.get() == null && !scheduled.get();
    }

    private void drain() {
        while (true) {
            Offer offer = pending.getAndSet(null);
            if (offer == null) {
                scheduled.set(false);
                if (pending.get() == null || !scheduled.compareAndSet(false, true)) {
                    return;                         // or another thread took the offer that just arrived
                }
                continue;
            }
            sending.lock();
            try {
                if (!closed) {
                    within(deadline(offer), () -> send(offer));
                }
            } catch (IOException | RuntimeException e) {
                failed(offer, e);
            } finally {
                sending.unlock();
            }
        }
    }

    /** Counts a snapshot that did not reach the standby, and keeps why for the caller to report. */
    private void failed(Offer offer, Exception cause) {
        if (!closed) {
            lastFailure = new IOException("snapshot " + offer.sequence() + " of " + symbol
                    + " did not reach the standby: " + cause, cause);
            failures.incrementAndGet();
        }
    }

    @FunctionalInterface
    private interface Exchange {
        void run() throws IOException;
    }

    /** {@link #DEADLINE}, and the time the whole event journal up to the offer takes at the paced rate. */
    private Duration deadline(Offer offer) {
        return DEADLINE.plusSeconds(offer.eventsLength() / eventsBytesPerSecond);
    }

    /** Runs an exchange under a deadline, closing the connection if it outlasts it, or fails. */
    private void within(Duration deadline, Exchange exchange) throws IOException {
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> watchdog = ReplicationClient.WATCHDOG.schedule(() -> {
            expired.set(true);
            disconnect();
        }, deadline.toMillis(), TimeUnit.MILLISECONDS);
        try {
            exchange.run();
        } catch (IOException | RuntimeException e) {
            disconnect();
            if (expired.get()) {
                throw new IOException("the transfer took longer than " + deadline, e);
            }
            throw e;
        } finally {
            watchdog.cancel(false);
        }
    }

    private void send(Offer offer) throws IOException {
        if (link == null) {
            open();
        }
        if (offer.sequence() <= standbyNewest) {
            return;                                 // it holds this snapshot, or a newer one
        }
        byte[] snapshot;
        try {
            snapshot = Files.readAllBytes(SnapshotStore.file(directory, offer.sequence()));
        } catch (NoSuchFileException e) {
            return;                                 // deleted since: newer snapshots were taken, and offered
        }
        ReplicationLink current = current();
        current.send(Replication.OFFER, ReplicationLink.body(out -> {
            out.writeLong(offer.sequence());
            out.writeLong(offer.commandsLength());
            out.writeLong(offer.eventsLength());
            out.writeLong(snapshot.length);
            out.write(Replication.sha256(snapshot));
        }));
        current.flush();
        ReplicationLink.Message answer = current.receive();
        if (answer.type() == Replication.DECLINE) {
            // The exchange is complete and the connection sound: the next offer goes on it, without comparing the
            // event journals again.
            failed(offer, new IOException("the standby declined it: " + answer.reader().readUTF()));
            return;
        }
        if (answer.type() != Replication.ACCEPT) {
            throw new IOException("replication protocol: expected an acceptance, got " + answer.type());
        }
        standbyEvents = answer.reader().readLong();
        if (standbyEvents < offer.eventsLength()) {
            sendEvents(current, standbyEvents, offer.eventsLength());
        }
        for (int offset = 0; offset < snapshot.length; offset += Replication.MAX_DATA_BYTES) {
            int from = offset;
            int to = Math.min(snapshot.length, offset + Replication.MAX_DATA_BYTES);
            current.send(Replication.SNAPSHOT, ReplicationLink.body(out -> {
                out.writeLong(from);
                out.write(snapshot, from, to - from);
            }));
        }
        current.flush();
        ReplicationLink.Message stored = current.receive();
        if (stored.type() != Replication.STORED || stored.reader().readLong() != offer.sequence()) {
            throw new IOException("replication protocol: expected snapshot " + offer.sequence() + " stored, got "
                    + stored.type());
        }
        standbyEvents = Math.max(standbyEvents, offer.eventsLength());
        standbyNewest = offer.sequence();
        replicated.incrementAndGet();
    }

    private void sendEvents(ReplicationLink current, long from, long to) throws IOException {
        Path file = directory.resolve(JournaledEngine.EVENTS_FILE);
        long started = System.nanoTime();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            for (long offset = from; offset < to; ) {
                ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(Replication.MAX_DATA_BYTES, to - offset));
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, offset + buffer.position()) < 0) {
                        throw new IOException(file + " ended before " + to);
                    }
                }
                long at = offset;
                current.send(Replication.EVENTS, ReplicationLink.body(out -> {
                    out.writeLong(at);
                    out.write(buffer.array());
                }));
                offset += buffer.capacity();
                pace(current, started, offset - from);
            }
        }
    }

    /** Waits until {@code sent} bytes are no faster than {@link #eventsBytesPerSecond} since {@code started}. */
    private void pace(ReplicationLink current, long started, long sent) throws IOException {
        long due = started + (long) (sent * 1e9 / eventsBytesPerSecond);
        long wait = due - System.nanoTime();
        if (wait <= 0) {
            return;
        }
        current.flush();                            // what is due goes now, not after the wait
        try {
            Thread.sleep(Duration.ofNanos(wait));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        if (closed) {
            throw new IOException("closed");
        }
    }

    /**
     * Connects on the snapshot channel and compares the event journals: one that is not a prefix of this primary's (its
     * tail was lost here and written again) is reset, with the standby's snapshots, and sent again whole.
     */
    private void open() throws IOException {
        Socket socket = ReplicationClient.dial(target, s -> {
            connecting = s;
            if (closed) {
                disconnect();                       // closed meanwhile: connecting fails at once
            }
        });
        ReplicationLink opened = ReplicationLink.asPrimary(socket, target.secret(), Replication.SNAPSHOTS, symbol,
                term);
        link = opened;
        ReplicationLink.Message welcome = opened.receive();
        if (welcome.type() != Replication.WELCOME) {
            throw new IOException("replication protocol: expected a welcome, got " + welcome.type());
        }
        DataInputStream in = welcome.reader();
        in.readLong();                              // the term: this primary's, or it would have been refused
        long events = in.readLong();
        byte[] hash = in.readNBytes(32);
        long newest = in.readLong();
        Path file = directory.resolve(JournaledEngine.EVENTS_FILE);
        if (events > Replication.size(file) || !MessageDigest.isEqual(hash, Replication.sha256(file, events))) {
            opened.send(Replication.RESET, new byte[0]);
            events = 0;
            newest = 0;
        }
        standbyEvents = events;
        standbyNewest = newest;
    }

    private ReplicationLink current() throws IOException {
        ReplicationLink current = link;
        if (current == null) {
            throw new IOException("the connection to the standby was closed");
        }
        return current;
    }

    private synchronized void disconnect() {
        Socket socket = connecting;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                // closing a broken connection
            }
        }
        if (link != null) {
            try {
                link.close();
            } catch (IOException e) {
                // closing a broken connection
            }
        }
        link = null;
    }

    /**
     * Drops what waits and ends a transfer under way, waiting a moment for it to stop: the standby keeps what it has
     * stored.
     */
    @Override
    public void close() {
        closed = true;
        pending.set(null);
        disconnect();
        try {
            if (sending.tryLock(CLOSING.toMillis(), TimeUnit.MILLISECONDS)) {
                sending.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
