package io.github.ahmedberrada.lob.journal;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The standby's side of one instrument's snapshot channel (RS-018, ADR-0028): appends the primary's event journal up
 * to each snapshot it offers, then stores the snapshot, keeping the {@link SnapshotStore#RETAINED} newest as the
 * primary does. It never interprets either: recovery checks them on promotion, as on any venue (RS-005).
 *
 * <p>On the device, a snapshot is never ahead of the event journal, nor the event journal ahead of the command journal:
 * an offer is declined unless the commands up to it are confirmed here (RS-014); the events are forced before the
 * snapshot is written, and the snapshot is written to a temporary file, forced, checked against its SHA-256, and only
 * then renamed, so a crash leaves the whole snapshot or none of it.
 */
final class ReplicaSnapshots implements Closeable {

    /** Larger offers are refused: a snapshot is one frame, its header and a payload of at most 1 MiB. */
    static final long MAX_SNAPSHOT_BYTES = FrameReader.HEADER_BYTES + FrameReader.MAX_PAYLOAD_BYTES;

    /**
     * The event journal is forced at least this often while a catch-up appends it: forced once at the end, gigabytes of
     * dirty pages would be written in one flush, which the command journal's flushes on the same device wait behind.
     */
    static final long FORCE_EVERY_BYTES = 8L << 20;

    private final Path directory;
    private final Path events;
    private final LongSupplier confirmedCommands;
    private final Supplier<String> fence;
    private FileChannel eventChannel;
    private long eventsLength;

    /**
     * @param confirmedCommands the length of the command journal on this standby's device
     * @param fence             why the primary is no longer the instrument's, or null while it is (RS-016)
     */
    ReplicaSnapshots(Path directory, LongSupplier confirmedCommands, Supplier<String> fence) throws IOException {
        this.directory = directory;
        this.events = directory.resolve(JournaledEngine.EVENTS_FILE);
        this.confirmedCommands = confirmedCommands;
        this.fence = fence;
        this.eventsLength = Replication.size(events);
    }

    /** Sends the welcome: the term, the event journal's length and SHA-256, and the newest snapshot held. */
    void welcome(ReplicationLink link, long term) throws IOException {
        long newest = newest();
        link.send(Replication.WELCOME, ReplicationLink.body(out -> {
            out.writeLong(term);
            out.writeLong(eventsLength);
            out.write(Replication.sha256(events, eventsLength));
            out.writeLong(newest);
        }));
        link.flush();
    }

    /** Serves offers until the connection ends or the primary breaks the protocol, which is refused. */
    void serve(ReplicationLink link) throws IOException {
        while (true) {
            ReplicationLink.Message message = link.receive();
            if (message.type() == Replication.RESET) {
                reset();
            } else if (message.type() != Replication.OFFER) {
                link.refuse("unexpected message " + message.type());
                return;
            } else if (!offer(link, message.reader())) {
                return;
            }
        }
    }

    /** The primary's event journal changed under what this standby holds: drop it, and the snapshots that need it. */
    private void reset() throws IOException {
        for (Path snapshot : SnapshotStore.newestFirst(directory)) {
            Files.deleteIfExists(snapshot);
        }
        events().truncate(0);
        eventChannel.force(true);
        eventsLength = 0;
        Replication.forceDirectory(directory);
    }

    /** Handles one offer; false once it has refused, which ends the connection. */
    private boolean offer(ReplicationLink link, DataInputStream in) throws IOException {
        ByteBuffer fields = ByteBuffer.wrap(in.readAllBytes());
        if (fields.remaining() != 64) {
            link.refuse("bad snapshot offer");
            return false;
        }
        long sequence = fields.getLong();
        long commandsLength = fields.getLong();
        long eventsTarget = fields.getLong();
        long size = fields.getLong();
        byte[] hash = new byte[32];
        fields.get(hash);
        if (sequence < 1 || commandsLength < 0 || eventsTarget < 0 || size < 1 || size > MAX_SNAPSHOT_BYTES) {
            link.refuse("bad snapshot offer");
            return false;
        }
        String fenced = fence.get();
        if (fenced != null) {
            link.refuse(fenced);
            return false;
        }
        long confirmed = confirmedCommands.getAsLong();
        long newest = newest();
        String decline = commandsLength > confirmed
                ? "snapshot " + sequence + " needs " + commandsLength + " bytes of " + JournaledEngine.COMMANDS_FILE
                        + ", " + confirmed + " are confirmed here"
                : sequence <= newest ? "it holds snapshot " + newest : null;
        if (decline != null) {
            link.send(Replication.DECLINE, ReplicationLink.body(out -> out.writeUTF(decline)));
            link.flush();
            return true;
        }
        link.send(Replication.ACCEPT, ReplicationLink.body(out -> out.writeLong(eventsLength)));
        link.flush();
        long unforced = 0;
        while (eventsLength < eventsTarget) {
            ReplicationLink.Message message = link.receive();
            DataInputStream data = message.reader();
            if (message.type() != Replication.EVENTS || data.readLong() != eventsLength) {
                link.refuse("events out of place for snapshot " + sequence);
                return false;
            }
            byte[] bytes = data.readAllBytes();
            if (bytes.length == 0 || eventsLength + bytes.length > eventsTarget) {
                link.refuse("events beyond snapshot " + sequence);
                return false;
            }
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                eventsLength += events().write(buffer, eventsLength);
            }
            unforced += bytes.length;
            if (unforced >= FORCE_EVERY_BYTES) {
                eventChannel.force(false);          // a little at a time: the command journal shares the device
                unforced = 0;
            }
        }
        if (unforced > 0) {
            eventChannel.force(false);              // before the snapshot that needs them
        }
        Path temporary = SnapshotStore.temporary(directory, sequence);
        MessageDigest digest = digest();
        try (FileChannel file = FileChannel.open(temporary, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            for (long received = 0; received < size; ) {
                ReplicationLink.Message message = link.receive();
                DataInputStream data = message.reader();
                if (message.type() != Replication.SNAPSHOT || data.readLong() != received) {
                    link.refuse("snapshot " + sequence + " out of place");
                    return false;
                }
                byte[] bytes = data.readAllBytes();
                if (bytes.length == 0 || received + bytes.length > size) {
                    link.refuse("snapshot " + sequence + " longer than offered");
                    return false;
                }
                digest.update(bytes);
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    received += file.write(buffer, received);
                }
            }
            file.force(true);
        }
        if (!MessageDigest.isEqual(digest.digest(), hash)) {
            Files.deleteIfExists(temporary);
            link.refuse("snapshot " + sequence + " does not match its SHA-256");
            return false;
        }
        SnapshotStore.install(directory, temporary, SnapshotStore.file(directory, sequence));
        link.send(Replication.STORED, ReplicationLink.body(out -> out.writeLong(sequence)));
        link.flush();
        return true;
    }

    private long newest() throws IOException {
        List<Path> snapshots = SnapshotStore.newestFirst(directory);
        return snapshots.isEmpty() ? 0 : SnapshotStore.sequence(snapshots.get(0));
    }

    /** The event journal, opened on first use; a new file's entry is made durable before anything depends on it. */
    private FileChannel events() throws IOException {
        if (eventChannel == null) {
            boolean created = !Files.exists(events);
            eventChannel = FileChannel.open(events, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            if (created) {
                Replication.forceDirectory(directory);
            }
        }
        return eventChannel;
    }

    private static MessageDigest digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException e) {
            throw new IOException("SHA-256 is required of every JVM", e);
        }
    }

    @Override
    public void close() throws IOException {
        if (eventChannel != null) {
            eventChannel.close();
        }
    }
}
