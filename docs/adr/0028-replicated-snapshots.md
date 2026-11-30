# ADR-0028: Replicated snapshots, best effort, beside the synchronous journal

- Status: accepted
- Date: 2026-11-30

## Context

The standby holds the command journal and its seals only (ADR-0025 §1). Promoted, it rebuilds every instrument from
the first command: the outage after a failover grows with the journal, while a restarted primary starts from its
newest snapshot (RS-005). Shipping the snapshots is not enough by itself. Recovery uses a snapshot only if the event
journal reaches it, since the event batches before a snapshot cannot be regenerated from it (RS-007, ADR-0003 §6),
and the standby has no event journal: a snapshot there would always be ignored. Rule: RS-018.

## Decisions

### 1. Send each snapshot with the event journal up to it

A snapshot travels with the bytes of the event journal the standby lacks, up to the end of the batches it covers. The
event journal is deterministic from the command journal (RS-009), so the primary's is the one any recovery would
write, and the standby's copy is a prefix of it. On promotion, recovery finds a usable snapshot, reads the event
journal to it, replays the commands after it and writes their events (RS-007): the promoted event journal ends
byte for byte as the primary's. The standby still interprets nothing; a snapshot is checked where it is used, by
recovery, as on any venue (RS-005).

Rejected: interpreting the commands on the standby (a second engine to keep in step, ADR-0025 §1); relaxing recovery
to use a snapshot without the events before it (the standby would lose the record of every command before it); and
replicating the event journal synchronously with the commands (more bytes in every acknowledgement's round trip, for
derived data).

### 2. A second connection, off the instrument's thread

The command link is synchronous, single-threaded and fail-closed: any error on it halts the instrument (RS-015). A
snapshot sent on it, even chunked between commands, would delay acknowledgements by its bytes, and a failure in the
middle would break the link and halt the instrument for the sake of an optimisation. So snapshots go on a connection of
their own, per instrument, named in the `HELLO` as the snapshot channel, authenticated as the command link is (the
channel is bound into the proofs), over the same TLS (RS-017). A shared pool of two threads sends them. The
instrument's thread only hands over an offer, which never blocks; only the newest offer waits, so a sender behind
skips to the latest snapshot. A failed transfer closes that connection, is counted
(`lob_replication_snapshot_failures_total`) and logged by the service, which checks for one every few milliseconds,
not only after a command: a failed catch-up on a quiet instrument is logged at once. The next offer reconnects. An
offer the standby declines (§3) is counted and logged as well, but the exchange is complete and the connection
sound: it stays up for the next offer, so neither end hashes its event journal again (§4) for what is only a wait.
Every exchange on it has a deadline of 10 minutes, the catch-up's, longer by the time its event journal takes at the
paced rate below: it is in no one's way. The event journal is sent at no more than 64 MiB/s, a fixed cap
(`SnapshotReplicator.EVENTS_BYTES_PER_SECOND`), so that a catch-up of gigabytes does not take the whole link at once.

### 3. Never ahead of the journals, on the standby's device

The instrument offers a snapshot only once every command up to it is confirmed by the standby and its events are
written here: with the lengths of the command and event journals at that point. The standby declines a snapshot whose
command journal length it does not hold on its device, forces the events it appends before writing the snapshot (and
every 8 MiB while it appends them: a catch-up forced once at its end wrote gigabytes in one flush, which the command
journal's flushes on the same device waited behind), and
writes the snapshot to a temporary file, forces it, checks it against the SHA-256 sent with it, and only then renames
it and forces the directory. Whatever a crash keeps, no snapshot is ahead of the standby's event journal, and no event
batch ahead of its command journal, which recovery would refuse (RS-004). It keeps the 2 newest, as the primary does.

### 4. An event journal that is not a prefix is reset

When the snapshot channel connects, the standby gives the length and SHA-256 of its event journal. If the primary's
does not begin with it (the primary lost an unflushed tail in a power cut and wrote it again, perhaps with a newer
release), the primary tells the standby to drop its event journal and its snapshots, and sends the event journal
whole with the next snapshot. The snapshots go too: without their events they would never be used.

### 5. Catch-up when an instrument opens

After the command journal is brought up to date (RS-014), the snapshot its recovery started from is offered; the
standby's welcome names its newest snapshot, and a snapshot no newer is not sent. A standby that joins late
therefore has a snapshot as soon as the primary opens, not after the next interval.

### 6. Fencing, integrity, and the protocol version

The snapshot channel is accepted only for a primary at the term the instrument's command connection took up, after
it and while that connection is held at the same term: it never raises a term, and a deposed primary is refused there
as on the command link (RS-016). Each offer checks both again. Snapshots are not sealed (RS-013): they are derived data, recovery checks their frame, CRC and
instrument and ignores a doubtful one, and the link's MACs already stop anyone but the primary writing them. The
SHA-256 catches a snapshot changed between the primary's file and the standby's.

The `HELLO` now names the protocol version (2) and the channel. A standby refuses version 1, whose `HELLO` named
none, and any other, giving both versions; a primary whose standby hangs up on the new `HELLO` says the versions may
differ. Primary and standby are upgraded together: an old primary is refused by a new standby, and a new primary by
an old one, and the instrument does not open (RS-015).

## Consequences

- ➕ A promoted standby recovers from its newest snapshot: the outage after a failover no longer grows with the
  journal, only with the commands since the last snapshot to reach it.
- ➕ The command link is unchanged: RPO 0, the same round trips, the same halts. A snapshot that cannot be sent
  halts nothing and delays no acknowledgement.
- ➖ Snapshot traffic never waits on, nor fails, an acknowledgement on the primary, but it shares the standby's
  network and device with the command link, and can lengthen the standby's flushes, so the round trip of every
  acknowledgement. Measured: a 1.5 GiB catch-up forced once at its end raised the p99 of concurrent command flushes
  from about 4 ms to about 245 ms. Pacing (64 MiB/s) and a flush every 8 MiB bound what any one command flush waits
  behind; they do not remove it. The runbook recommends a device of its own for the standby's root and a limit on
  the link where its network is shared.
- ➖ Two connections per instrument on the standby, each channel with a cap of its own (256 command connections, 256
  snapshot connections, and 256 still authenticating): snapshot connections, a replacement included, never take a
  command connection's place, so they can never get one refused. The event journal crosses the network as well as
  the commands.
- ➖ The standby's snapshot can lag the primary's by one interval or more after a failure; promotion then replays
  more, never wrongly.
- Promotion is unchanged: an operator's command, with the standby stopped (ADR-0025 §4).
