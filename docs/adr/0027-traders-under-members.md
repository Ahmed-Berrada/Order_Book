# ADR-0027: Traders under members

- Status: accepted
- Date: 2026-11-30

## Context

A member is a firm; its orders are entered by desks, traders and algorithms that the venue so far could not tell
apart. RTS 6 asks for limits and a kill functionality that can reach a trader or an algorithm, not only the whole
firm, and RTS 22 and RTS 24 identify who decided and who executed. Rules:
[`members-and-risk.md`](../rulebook/members-and-risk.md) (MB-005 to MB-009, RK-009 to RK-016) and
[`access-control.md`](../rulebook/access-control.md) (AC-016).

## Decisions

### 1. The trader is a second argument of the engine, next to the member

`process(command, member, trader)`, with `process(command, member)` meaning trader `0`. The trader is kept on each
order and parked stop, named in trades and mass cancels, and recorded with each journal entry and event batch, as
the member is (ADR-0015 §3). Three alternatives were rejected:

- **A field of every command.** Every command and its codec would change, and a caller could put any trader in
  it; the trader is who sends the command, not what it says, like the member.
- **Traders as members.** Their limits would not narrow the firm's, positions and credit would be split, and
  self-trade prevention between two desks of one firm would be lost.
- **A gate in front of the engine.** Trader limits and positions depend on state that must replay exactly; outside
  the engine they would need their own journal and snapshots (ADR-0015 §1).

### 2. Trader 0 is the member itself

Every existing caller, journal and snapshot means trader `0`, so they keep their meaning without a migration, as
member `0` is the operator. A trader other than `0` for member `0`, or a negative one, is refused by the call; in a
journal it is corruption.

### 3. What stays the member's

Self-trade prevention (all of a member's sessions share its group, the member ID), the member's position (RK-003),
its kill switch (which still cancels and blocks every trader, and is checked first), its credit limit (RK-008), its
throttles (OE-008 to OE-010) and its restricted instruments (RK-007). Traders share them. A trader's own limits are
the five of RK-001 over its own orders and position, checked after the member's: they only narrow. Per-trader credit
limits and throttles came later (§8, §9).

### 4. Journal format 10 adds, it does not change the layout

A venue keeps appending to the files of its old version, and every record is read with the newest layout, so the
trader is appended at the end of each command record and event batch, with new event codes for the trade and mass
cancel that carry traders; a record without it reads as trader `0`. Rewriting or rolling the files would break the
seal over each file's SHA-256 (RS-013) and the byte-for-byte replication stream (RS-014). Snapshots are written whole
with a header, so they are read by their version: a version 9 snapshot has no traders. A version 9 binary refuses
version 10 records rather than misread them: upgrade the standby first.

### 5. Short codes in the venue, long codes later

The venue keeps a trader's short code: a number unique within its member, as RTS 24 allows, the member keeping the
mapping. The long codes (national IDs, the decision maker, the algorithm) are reference data for reporting, to come
with the RTS 22 fields 57 to 60 (phase 5h), never in the engine or its journal.

### 6. One FIX session per trader, for now

A session acts for one trader, configured under its member; the member's own sessions act for trader `0`. A trader
on a shared session (FIX party tags per order) came later (§12). With one session per trader, the trader's kill
switch is the session's (§10). Two sessions for one trader stop the venue from starting.

### 7. A replace is checked against the trader of the order

Trader `0` may replace any of its member's orders (MB-007). The replace is checked against the member's limits, then
against the limits, open orders, position and suspension of the trader whose order it is (RK-010), as that trader's
own replace would be: the replace keeps the order's trader, so it changes that trader's open orders and future
position, and a trader's limits and kill switch would mean little if its member's own session could raise its orders
past them. A suspended trader's orders cannot be replaced, only cancelled. The operator, member `0`, stays exempt
from every check (RK-002). Rejected: checking such a replace as trader `0`, against the member's limits only, which
let trader `0` take a trader's order past that trader's limits or keep a suspended trader's order working.

### 8. A trader's own credit limit, on its member's lock (amended 2026-12-03)

A configured trader may have a credit limit of its own (RK-014), checked after its member's at ingress, as RK-008. The
member's account and its traders' accounts share one lock, the member's: an order reserves on both or neither without
an order of locks to keep, and members, the unit of contention, never wait on each other. Each instrument reports
per account, member or trader, only what changed, from a fixed list of the limited accounts. The instrument alone knows
the trader of an order a replace changes, so a replace by trader `0` of a trader's order reserves against the member's
limit at ingress and, on the instrument's thread before it is journaled, against the order's trader's, looked up in the
book (a parked stop cannot be replaced); refused there, it is not journaled. Only a member with limited traders pays for
the lookup, and only for trader `0`'s replaces. Rejected: a reservation per account with its own lock, which needs a
lock order and lets a check on one account see the other half-done; and reserving such a replace against the member's
limit only, which let trader `0` take a trader far past its own limit and keep it there.

### 9. A trader's own throttles, in addition to its member's (amended 2026-12-03)

A configured trader may have throttles of its own (OE-011): its values over its member's effective ones, value by
value as a member's over the venue's (OE-010), with its own bucket and counts, checked after its member's. A message
counts for both, or, when either refuses it, for neither: the member's token taken before the trader's refuses is given
back. Only traders with throttles of their own are counted on their own, so a venue without them pays for nothing
more than a map lookup. Rejected: dividing the member's limits between its traders, which would leave a quiet trader's
share unused and need a share configured for each.

### 10. A session's kill switch is its trader's, and a block of the session (amended 2026-12-03)

RTS 6 art. 12 asks that a venue can cancel the orders of a session. The journal records who entered an order, the
member and the trader, not the session: a session in the journal would change every command record and the
replication stream for what §6 already gives, since each trader has exactly one session. So the kill switch of a
session (RK-015) blocks the session in the gateway, logging it out at once and rejecting its Logon and any order it
still sends, and, for a trader's session, is the trader's kill switch (RK-012) in every instrument, journaled. It
covers more than the session: the trader's REST orders are cancelled and refused too, since they are the same
principal's. The member's own session cancels nothing: trader `0`'s orders cannot be told from the member's REST
orders, and cancelling all the member's would reach its traders. The operator has the member's mass cancel and kill
switch for that. The session is blocked first: an order or replace it sends once the block is in place is refused, and
a session still logging on is logged out as soon as it is on. One the gateway was already submitting when the block
took effect is not held back: a trader's is journaled before the trader's suspension, which cancels it, or after, which
refuses it, so none of it outlives the switch; the member's own session's may still be accepted after the request
returns, and the operator cancels it as any of the member's orders.

Rejected: cancelling the orders the gateway remembers a session entered. Its memory of them is lost at a restart and
misses orders still in flight, so the switch would be best effort where a kill switch must be complete. The block of the
session itself is in memory too and a restart lifts it; the trader's suspension stays. Rejected too: a lock per session
that the switch takes to wait for the submissions in flight, a cost on every order for a window that the member's own
session's switch, which cancels nothing, leaves open anyway.

### 11. Cancel on disconnect, a mass cancel of the session's principal after a grace period (amended 2026-12-09)

Venues commonly cancel a member's orders when its session is lost, at its request, so that a crashed engine or a
broken line does not leave orders working that nobody watches. A session configured for it (RK-016) that goes from
logged on to logged out (QuickFIX/J's `onLogout`), for any reason but the two below, arms a timer for its grace period; a Logon before it ends disarms it, and its end submits `MassCancel` for the session's member and
trader to every instrument, as the member's own `35=q` would. A session has at most one timer, and whichever of the
timer and the next Logon takes it first wins, so a session back on is never cancelled for its earlier disconnection.
The timers run on a scheduler of the gateway's own, which tests replace with one whose time they move: the grace period
is a duration, not a time of day, so the venue's clock (TimeSource) has nothing to add.

- **The reason stays `MASS_CANCEL` in the engine and the journal.** A reason of its own would need a new command or a
  field on `MassCancel`, a new cancel code and journal format 11, which an older binary refuses, for what the journal
  already says: who cancelled (the member and trader of `MassCancelled`) and that it was everything they had. The FIX
  reports, which the gateway builds knowing why it sent the command, say `CANCEL_ON_DISCONNECT`; feeds and REST say
  `MASS_CANCEL`. The gateway's log records each disconnection, timer and cancel.
- **The scope is configured and must match the session.** A trader's session cancels its trader's orders (RK-013), REST
  ones included since they are the same principal's, as its kill switch does (§10). The member's own session can only
  cancel all its member's (RK-006): the journal cannot tell its orders from the member's REST orders or its traders'
  (§10). So the operator states the scope, `TRADER` or `MEMBER`, and a scope that is not the session's own stops the
  venue: no one gets the member-wide cancel by configuring a trader's session, nor believes the member's own session
  cancels only its own orders. Rejected: refusing cancel on disconnect for the member's own session, which leaves a firm
  with one session without it; and cancelling the orders the gateway remembers the session entering, lost at a restart
  and blind to orders in flight (§10).
- **The venue's kill switch and the venue stopping cancel nothing.** The session kill switch (RK-015) has its own
  semantics, which cancel on disconnect must not widen. The gateway records that it is logging the session out when the
  switch is thrown (or when a Logon that slipped past it completes) and consumes that record at the `onLogout`, so a
  session resumed before its logout completes (a counterparty that never answers the Logout, say) still cancels
  nothing, while its next disconnection, once logged on again, does. Stopping the venue logs every session out, but
  orders are recovered at the restart, so cancelling them would turn every restart into a mass cancel; the timers are
  dropped and not re-armed at the restart. Rejected: persisting the timers, which needs a journal of the gateway for a
  rare case the operator's mass cancel covers.
- **Every other logout is a disconnection**, including one QuickFIX/J sends for a session-level fault of the
  counterparty (a sequence number too low, an unanswered test request): the venue sent it, but the counterparty caused
  it, and its engine is as likely to be lost as after a dropped connection.

### 12. A trader per order on the member's own session, by the Parties block (amended 2026-12-09)

A firm often runs one engine and one session for many desks or algorithms; one session per trader (§6) made it open a
session each to have their limits and kill switches apply. A member's own session may now name the trader of each
order in FIX 4.4's Parties block: one party of role `12`, executing trader, source `D`, proprietary, and the trader's ID,
the short code the venue already keeps (§5), as PartyID (MB-009). The gateway resolves it against the member's
configured traders and submits the command for that trader, exactly as the trader's own session would: the engine,
throttles, credit limits, attribution and order records need no change, since the trader was already an argument of
every command (§1). The order remembers the trader in the gateway, so a cancel or replace naming another trader is
refused as unknown before the engine (MB-007, which the engine applies anyway), and its reports repeat the block, as
members' engines expect of a party they set.

- **A trader's session cannot name another.** It would let one trader's credentials act for another; naming itself is
  accepted and echoed, so a member can send the block on every session.
- **No party, trader `0`.** Existing members change nothing. Other roles are ignored rather than refused, since engines
  send client and firm parties the venue does not use.
- **A mass cancel cannot name a trader.** FIX 4.4's OrderMassCancelRequest has no Parties block and the venue validates
  against the standard dictionary; from the member's own session it stays the member's, all its traders' included. A
  trader's orders are cancelled one by one, by its own session's mass cancel, or by its kill switch.
- **The kill switch of the member's own session still cancels nothing** (§10): it cannot tell the orders it entered for
  its traders from theirs, and those are cancelled by each trader's kill switch.

Rejected: a TargetSubID or SenderSubID per trader in the header, which FIX gives to routing rather than to the
parties of an order; and the client's own trader codes mapped by a table per member,
which would add a second identifier for what the short code already is.

## Consequences

- ➕ Limits, positions and kill switches per trader replay exactly and are in every snapshot.
- ➕ Old journals and snapshots read unchanged, as trader `0`; journals are not rewritten, seals and replication hold.
- ➕ One mechanism for REST (users, tokens, `X-Trader-Id`) and FIX (a session per trader, or a trader per order on the
  member's own session).
- ➖ No downgrade once version 10 records are written.
- ➖ A member's own session's kill switch cancels none of its orders, and a restart lifts a session's block.
- ➖ Cancel on disconnect is journaled as a mass cancel, and its grace periods do not survive a restart.
