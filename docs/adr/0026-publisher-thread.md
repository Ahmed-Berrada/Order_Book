# ADR-0026: Reports on a publisher thread per instrument

- Status: accepted
- Date: 2026-11-29

## Context

The FIX load test (docs/performance.md) put the limit of one instrument on its own thread: at saturation it ran at
about 90% of a core while matching took about 4 µs a command. The rest was the work around matching, and a large
part of it was the listeners: the ExecutionReports to the FIX sessions (QuickFIX/J encodes each one and writes it to
its message store, for resends), the market-data feeds and the throttles' counts, all called on the instrument's
thread before each command's future completed.

## Decision

Each instrument has two threads. Its own thread takes a group of commands, journals and matches them and flushes the
journal (ADR-0020), as before. It then hands the group's outcomes, in order, to the instrument's publisher thread,
which runs the listeners and only then completes the futures. Nothing a client or a listener sees changes:

- the listeners still see each instrument's batches in sequence order, on one thread per instrument;
- a command's future still completes after its listeners have run, and after its group's flush, so an
  acknowledgement still means the command is on the device (RS-001) and its reports are out;
- a failed or refused command is reported in its place in the order, not ahead of earlier successes.

The hand-off is bounded in commands, by the queue's own capacity: when that many commands are processed but not yet
reported, the instrument's thread waits, so a slow listener slows the instrument as it did before, and with the
queue in front, at most twice the queue's capacity is ever in the venue unacknowledged. The commands waiting on the
publisher are shown as `lob_reports_pending`, beside `lob_queue_depth`.

An error in a listener fails what is left of its group, marks the instrument's state unknown and halts it (OE-006),
and from then on no later group is reported to the listeners either: they would see a gap, and the market-data book
and the FIX order registry would silently diverge. The commands of those groups are journaled and fail with an
unknown outcome, like after a failed flush. An error on the instrument's own thread fails its group in its place,
after the groups before it are reported, and the publisher still drains and stops, so the instrument still closes.
At close, the instrument's thread finishes its queue, then the publisher its reports.

## Measurements

Thread CPU time while `FixLoadRun` offered 12,000 requests a second for 5 s of warm-up and 20 s, on 4 vCPUs shared
with the load client; two runs of each build, which agreed to within 2%. The builds did not process the same number
of commands (the old one fell behind and refused some), so the time per command is the fair comparison:

| | Commands | Instrument thread | Publisher thread | Total per command |
|---|---:|---:|---:|---:|
| Before | 278,905 and 278,160 | 14.8 s: 53 µs a command | — | 53 µs |
| After | 299,350 and 300,004 | 6.4 s: 21 µs a command | 13.0 s: 44 µs a command | 65 µs |

## Consequences

- The instrument's thread does less than half its former work: journalling and matching. The ceiling of one
  instrument is now the publisher's. Estimated from the CPU per command above, not measured at saturation, it is
  about 23,000 commands a second here against about 19,000 before: some 20% more, not twice, because the reports
  cost more on their own thread than they did inline (the hand-off, and the batch read on another core), and they
  were most of the cost. Per-command costs at saturation, with larger groups, will differ.
- About a third more CPU in total per command. A venue with many busy instruments on few cores may not gain.
- The reports remain the cost to cut next: QuickFIX/J's per-message store write is what makes resends work, so it is
  kept.
- Saturation sweeps on this shared machine were too noisy to show a latency change: the p99 at 12,000 a second moved
  between 60 and 300 ms from run to run for either build.
