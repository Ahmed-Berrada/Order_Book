# ADR-0029: Post-trade transparency, with large-in-scale deferral

- Status: accepted
- Date: 2026-12-03

## Context

A trading venue makes public the price, volume and time of each transaction in shares as close to real time as is
technically possible (MiFIR art. 6; RTS 1, Delegated Regulation 2017/587, art. 14: within one minute), with the
fields of RTS 1 Annex I Table 2 and the flags of Table 3. Its competent authority may let it defer the publication
of a transaction that is large in scale compared with the normal market size (MiFIR art. 7, RTS 1 art. 15): for
shares, 60 minutes, 120 minutes or the end of the trading day, by thresholds that depend on the instrument's average
daily turnover (Annex II Table 4). Until now the venue printed every trade at once on its level-2 feeds (MD-002),
with no identifier, no currency, no instrument code, no venue and no flag, and deferred nothing. Rules: TT-001 to
TT-010 ([post-trade transparency](../rulebook/post-trade-transparency.md)).

## Decisions

### 1. A publication per trade, computed from the journal alone

Each `TradeExecuted` becomes a `TradePublication` (market-data module, package `transparency`): the trade's time is
its command's journal timestamp, in microseconds (RS-006, the granularity RTS 25 asks of the fastest venues); its
code is the symbol and the 19-digit event sequence, the trade code of its RTS 22 reports (TR-001), so the two name
it alike; the instrument's ISIN, currency and the venue's MIC come from configuration. A trade's publication time
is a function of its timestamp and the configuration: the trade time itself, or the end of its deferral. Nothing
reads a clock, so the same journal gives the same publications on every run, on the primary, on a promoted standby
and in the audit tool (TT-002, TT-006, TT-009).

A publication carries no member, trader, order or aggressor side: the feeds' trades carry the aggressor side, the
publications do not, as RTS 1 does not ask for it.

### 2. Thresholds configured, not computed

ESMA publishes each share's average daily turnover band (FITRS); Table 4 gives each band three thresholds and their
deferrals. The venue neither downloads FITRS nor computes a turnover from its own trades, which would be the wrong
measure (ESMA's is across the Union), and it does not carry Table 4: the operator configures, per instrument, up to
three thresholds with their deferrals, in the instrument's currency (TT-004). The configuration is checked as a
whole (TT-010): increasing thresholds, each deferring longer than the one below. Rejected: a table of bands in the
code, which this project could not check against the regulation's current text, and which ESMA's annual
recalibration would leave behind.

ESMA recalibrates the bands every year (FITRS, applicable from 1 April), so an instrument's thresholds change while
its trades of the year before stay as they were published. The settings are therefore versioned: those configured
first are in force since forever, and `lob.transparency.changes` lists dated changes, each with the thresholds of
the instruments it changes, and optionally a new time zone or end of trading day. A change applies from the start of
its date in the venue's time zone before it, and a trade is evaluated with the settings in force at its trade time
(TT-007). Without this, a restart with new thresholds or a new calendar would recompute every past publication: a
trade already shown could move after a follower's cursor and be shown twice, or a deferred one move before it and be
missed, and the audit file would no longer show what was published. Changes must be in date order, each date once,
and are checked at start (TT-010); the audit tool takes them as `--from` options. Rejected: a date of the trade in UTC
(the trading day is the venue's), and recording each publication time when it is computed, a second record to keep
in step with the journal. The ISIN, the currency and the MIC are not versioned: an ISIN or a currency that changes is
a new instrument.

The end of the trading day is the configured time in the venue's time zone, Monday to Friday. A trade too close to
it, or after it, is published at noon of the next trading day (TT-005): this is how the project reads art. 15(2) and
the end-of-day timing of Table 4; a 60- or 120-minute deferral runs to its end even past the close, because a
deferral is the latest time allowed and publishing within it is always permitted. There is no holiday calendar.

### 3. Derived from the journals, so a restart changes nothing

`TradePublications` keeps every publication of every instrument, ordered by publication time. At start it registers
as a listener, reads each instrument's state (whose read completes after the events of every command it includes
are written, ADR-0020 §3), reads the event journal up to that command, then applies what the listener buffered
after it: the same handshake as the book images (ADR-0007 §1). A trade deferred before a restart, or before a
failover, is therefore published at its time after it (TT-007). Rejected: a timer that fires each deferral in
memory, lost on a restart; a table of pending publications written by the venue, a second record to keep in step
with the journal.

### 4. Never visible before its time, on any channel

The publications are served by `GET /api/v1/instruments/{symbol}/trades`. A request reads the venue's time `T` from
the `TimeSource` that stamps commands, then queues a read behind the instrument's commands; when it completes, every
trade stamped before `T` has reached the publications, and the response holds those public by `T - 1 µs`. A trade
whose time is `T` itself may still be on its way, hence the microsecond. So a cursor (`next`) misses no trade and
repeats none, and a deferred trade is shown only from its publication time (TT-006).

That holds only if no command is stamped below a time already served. Each instrument's journal stamps
`max(now, last timestamp)` (RS-006), which keeps one instrument's stamps in order but not below the endpoint's
reading: after an NTP step back, a trade could be stamped, and published, before a `next` already returned. The
venue's `TimeSource` is therefore one clock for the whole venue, shared by the engine and the endpoint, that never
goes back: the running maximum of the system clock, held while the system clock is behind. Across a restart the
journals' last timestamps still keep each instrument's stamps in order, but a horizon served before the restart is
not remembered: a venue restarted with its clock behind the time it stopped could stamp a trade before a `next`
already given. The operator starts the venue with a synchronised clock, as RTS 25 asks anyway.

Every other channel was audited:

| Channel | Shows a trade's price or quantity? | Decision |
|---|---|---|
| WebSocket and binary level-2 feeds (MD-002, BF-001) | yes, every trade in its update | a deferred trade is left out of its update, then and later |
| `GET .../book`, `GET /instruments` | no: levels only, no last price | none needed |
| `GET .../orders/{id}` | the order's remaining quantity, to its member and `ADMIN` only (AC-017, added with ADR-0030) | none: it is order status, not a trade report |
| Order responses, FIX execution reports, drop copy | yes, to the two members of the trade and their risk systems | none: they are the counterparties, not the public |
| `PUT .../phase` response | an uncross's volume and number of trades, to `ADMIN` only | none: the operator is not the public |
| Metrics (`lob_trades_total`) | the number of trades, no price or volume, to `READ` | none |

The level-2 feed still shows the book change a deferred trade makes: displayed quantity leaves the level it rested
at. That is pre-trade transparency, which the venue owes in real time (MiFIR art. 3), and it says that quantity left,
not whether by a trade or a cancel, at what price against whom. Hiding it would need the large-in-scale waiver for
orders (art. 4(1)(c)), which the venue does not model: an order that large is displayed like any other, or kept
partly hidden as an iceberg (IC-002). (ADR-0030 later added that waiver: the book change of a trade with a hidden
order is not shown, as the order never was.) The deferral protects the trade report, not the order. The deferred trade is
not pushed onto the feeds when it becomes due: the feeds are order-book feeds, sequenced per command (MD-005), and
the endpoint is where publications are made.

### 5. Flags: `LRGS` only

The venue sets `LRGS` on a deferred trade and no other flag of Table 3 (TT-008). A trade is never cancelled or
amended after execution, the engine having no trade bust, so `CANC` and `AMND` never arise; the other flags describe
negotiated, benchmark, agency-cross or off-venue trades, or publications by an APA or a systematic internaliser.
`ALGO` would need to know, at the trade, whether a member's order came from an algorithm, which the venue records
only in the reference data of its transaction reports (TR-005): a gap.

### 6. An audit file from the journals

`TransparencyTool publications` writes an instrument's publications from its journals as CSV, optionally those made
public on one date, in a fixed format with microsecond timestamps: the record of what the venue published and when,
which can be recomputed at any time and compared (TT-009). It lives in the market-data module next to the code it
shares, not in post-trade, which does not depend on the service layer.

## Consequences

- Every trade has a stable public identifier, the same in its publication and its transaction reports.
- A large-in-scale trade is withheld from every public channel until its time, including across restarts.
- The publications are kept in memory for the life of the process, every trade since the journal began: a venue
  that keeps years of journal under one directory would want to keep only the recent days.
- The endpoint answers `503` while an instrument is halted with an unknown state (OE-006), as its book does: its
  deferred trades wait until it recovers.
- Not done: connection to an APA or a consolidated tape provider (the venue publishes on its own endpoint only);
  the publication of data free of charge 15 minutes after it (MiFIR art. 13): the endpoint needs the `READ` role,
  like every other; FITRS and a computed turnover band; the ISIN when none is configured; `ALGO`; waivers and
  pre-trade deferral of large orders; non-equity instruments (MiFIR art. 10 and 11, RTS 2), which the venue does not
  list; a holiday calendar.
