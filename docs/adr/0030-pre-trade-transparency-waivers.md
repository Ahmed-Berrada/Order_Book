# ADR-0030: Pre-trade transparency waivers: hidden large-in-scale orders

- Status: accepted
- Date: 2026-12-09

## Context

A venue makes public the bids and offers its book advertises, and their depth, continuously and in real time (MiFIR
art. 3). The competent authority may waive this for orders that are large in scale compared with normal market size
(art. 4(1)(c)), by thresholds that RTS 1 (Delegated Regulation 2017/587) art. 7 and Annex II Table 1 set from the
share's average daily turnover; the other waivers of art. 4 are the reference price waiver (a), the negotiated trade
waiver (b) and the order management facility waiver (d). Until now every resting order was public, as itself or as
an iceberg's peak (IC-002), and ADR-0029 §4 noted that hiding the book change a large trade makes would need the
large-in-scale order waiver. Rules: PW-001 to PW-007 ([pre-trade transparency
waivers](../rulebook/pre-trade-transparency-waivers.md)).

The regulation could not be fetched while this was written: the thresholds, the treatment of partial fills and the
reading of art. 7 below are this project's, from memory of the texts and of ESMA's guidance, to be checked against the
Official Journal and the current ESMA Q&A before anyone relies on them.

## Decisions

### 1. The member asks; the venue checks

Most venues offer hidden large orders as an order type the member chooses, and some apply the waiver automatically
to every order that qualifies. The venue takes the first: a member that sends a large order may want it seen, to
attract the other side, and an order that is hidden unasked changes its owner's execution without its knowledge. A
REST order says `hidden: true`; a FIX order says `MaxFloor` (111) `= 0`, which is what FIX 4.4 defines the field as:
the most to show at any time, here nothing. FIX 4.4 has no ExecInst value for it, and the session's dictionary is
the standard one, so a custom tag would be refused. `MaxFloor=0` was accepted before as a fully visible order, a
meaning the rules of engagement did not give it (they said it was refused); it now asks for the waiver, which an
order below the threshold is refused (PW-001, PW-002).

The engine does not know the threshold. It is configuration, in the instrument's currency, and changes with ESMA's
annual recalibration; were the engine to check it, a replay with another configuration would give other events. So
the service checks it before the command is journaled, as it checks restrictions and credit limits (RK-007, RK-008):
a hidden order worth less, its price times its quantity exactly, is refused `NOT_LARGE_IN_SCALE`, never journaled,
and the journal holds only hidden orders that were large in scale when entered. The engine checks only what does not
depend on configuration: a hidden order rests (GTC or DAY), and is not also an iceberg (`INVALID_DISPLAY_QUANTITY`).

The threshold is configured per instrument next to its post-trade thresholds,
`lob.transparency.instruments[i].large-in-scale-order`: the same turnover band gives both. It is not versioned by
date as the post-trade thresholds are (ADR-0029 §2): those decide when a past trade was published, which must not
change on a restart, whereas this one only decides whether an entry or a replace is accepted from now on, and the
hidden orders already resting stay as they were. A new threshold takes a restart.

### 2. Assessed at entry and on amendment, kept through partial fills

RTS 1 art. 7 speaks of an order large in scale at its entry or after any amendment. A replace of a hidden order is
therefore assessed as an entry, at its new price and new remaining quantity, on the instrument's thread, where the
book says whether the order is hidden, before it is journaled; refused, the order is unchanged (PW-003). The check
applies only to a replace the engine would let through, the owner's or the operator's: another member's replace of a
hidden order is rejected `UNKNOWN_ORDER` by the engine as before, so a refusal never tells a member that an order it
cannot see is hidden. A refused replace is not a message for the throttles, as a replace refused for the credit
limit of its trader is not (RK-014). An instrument whose threshold is removed refuses every replace of its hidden
orders, as it would refuse them as entries; they can still be cancelled.

A partial fill is not an amendment: the remainder stays hidden, whatever it is worth (PW-004). This is how the
project reads art. 7 and ESMA's answer that an order large in scale when entered keeps the waiver when partly
executed; the alternative, showing the remainder once it falls below the threshold, would publish a residue of an
order the member wanted hidden, at a moment chosen by its counterparties.

Reasons follow the engine's order of checks where they can. The threshold of a new hidden order is checked before the
instrument, after the checks that cost nothing and that the engine would make first: an order that cannot be hidden
(IOC or FOK, an iceberg) or has a price or quantity that is not positive goes to the engine, which rejects it with
its reason, as the FIX rules of engagement list them. A replace is checked on the instrument's thread, after the
phase (`CLOSED` gets `NOT_ALLOWED_IN_PHASE`) and the same validation; a suspended member or trader has no resting
order, so its replace is `UNKNOWN_ORDER`. A new order is still held to the threshold before the phase and the
member's suspension, which only the instrument knows.

### 3. Price, then display, then time

A hidden order trades with incoming orders at its price like any order, but at one price what is shown trades first:
each price level keeps two queues, the shown orders by arrival, then the hidden ones by arrival (PW-005). This is the
common rule of venues that offer hidden orders, and the consistent one here: an iceberg's hidden reserve already
ranks behind the orders queued after its peak (IC-004, ADR-0010 §1), and a member that shows its interest earns
priority over one that does not. An iceberg's refilled peak is shown, so it goes to the back of the shown queue,
still ahead of the hidden orders at its price.

A hidden order trades whole, not by peaks: it is not an iceberg with a display of zero. The executable quantity a FOK
order counts, and an uncross's volume, include it; a post-only order that would trade with it is rejected, which
tells its sender that something rests there, as any trade with it would. The reference engine of the property tests
models the same priority without sharing code (ADR-0002 §7), and the generators now enter hidden orders.

### 4. No format change for events and snapshots; one command code

The engine marks a hidden order with a displayed quantity of 0 in `OrderRested` and in the snapshot's resting orders.
No other resting order shows 0: a fully visible order shows its remainder, an iceberg a peak of at least one lot, so
the value is free, and old snapshots never hold it. Events and snapshots keep their layouts; the feed's book image
recognises a hidden order by it, and so does the engine on restoring a snapshot.

The command must say it is hidden, so the format changes, the additive way of ADR-0027 §4: command type 14 has the
fields of type 1, a limit order, and nothing else changes. Version 11 only adds that code, like version 9 (ADR-0022):
files of versions 8 to 10 are read, a venue upgraded from version 10 goes on appending to them, and a version 10
reader stops at the first hidden order rather than misread it. Rejected: a trailing flag on type 1 records, after the
trader that version 10 appended (two optional trailers would make a record's length ambiguous); a negative display
quantity, which old journals may hold as a rejected command, so a replay would accept what was rejected.

### 5. Nothing public before the trade

Every public channel was audited:

| Channel | Shows a hidden order? | Decision |
|---|---|---|
| WebSocket and binary level-2 feeds: snapshots, updates, reconnection images (MD-001 to MD-007, BF-001 to BF-005) | no | the book image keeps hidden orders out of every level, count and top of book; a command that changes only hidden orders sends no update |
| `GET .../book` | no | the displayed depth leaves hidden orders out, a price holding only them included |
| Trades on the feeds and on `GET .../trades` (TT-001 to TT-010) | the trade, after it | a trade with a hidden order is a trade: published at once, or deferred with `LRGS` if it is large in scale itself; its book change is the incoming order's only |
| An uncross | the trades, after it | the venue publishes no indicative auction price or volume (ADR-0013 left it for later), so a hidden order counts in the uncross without being seen before it; an indicative price added later must decide whether to count hidden orders, which would reveal them |
| `GET .../orders/{id}` | to the order's member (to a trader's principal, its own orders only; trader 0, all its member's) and to `ADMIN` | scoped (AC-017): any other caller, a `READ` user or another member, gets exactly the answer to an unknown order, decided on the instrument's thread from the order's owner. Rejected: the `READ` role alone, which would tell anyone a hidden order's remainder |
| Order responses, FIX execution reports | to the member and its counterparty in a trade | none: order status and trade reports, not pre-trade data |
| FIX drop copy (DC-001) | to every drop copy session: every member's hidden orders, as they are entered, amended and traded | accepted: drop copy sessions are venue-wide, provisioned for the operator and clearing, never for a member, and copy every member's execution reports; they are not the public, and must not be given to a member. A member's own risk systems use its own sessions |
| `CREDIT_LIMIT` refusals (RK-008, RK-014) | nothing | the reservation prices sells, replaces and market orders at the displayed best bid and ask, without hidden orders: reckoned at the full best bid, a refusal or its absence would reveal a hidden bid's price to any limited member, without a journaled command or a throttled message. So a sell that trades with a hidden bid above the displayed one is reckoned below what it then puts at stake, one more case of prices moving after the check |
| A volatility interruption (VI-002, VI-003) | that executable interest rests outside the band, at about the price that breached | accepted, inherent: an incoming order that would trade with a hidden order outside the band breaches it like any fill, and the interruption, with the price that breached, is public. Exempting hidden orders from the band would let them make the trades the band forbids |
| `PUT .../phase` response | an uncross's volume, to `ADMIN` | none: the operator is not the public |
| Feed updates' command sequence | that some command changed nothing public | accepted: rejections and member commands make the same gaps; it says nothing of what the command was |
| Post-only rejection, FOK fill | to the member whose order met it | accepted: the hidden order is executable liquidity, and trading with it reveals it too |

A hidden order in a call phase stays hidden, unlike an iceberg, which is shown in full there (TP-008): an iceberg
hides its reserve to protect its priority, which a call does not have, but a hidden order hides its existence, which
a call would reveal (PW-007).

### 6. The other waivers: later, or never here

The reference price waiver (art. 4(1)(a)) matches orders at a price taken from the most relevant market, mid-point
or best bid and offer of another venue: the venue would need a reference price feed and a second matching mode, and
the double volume cap of art. 5 that limits the waiver. Not cheap, and not sound without the feed, so later. The
negotiated trade waiver (b) needs off-book trade reporting. The order management facility waiver (d) is the one RTS 1
art. 8 gives reserve and stop orders: the venue's icebergs and parked stops arguably rely on it already, without the
minimum sizes it sets being checked; the regulatory mapping says so.

## Consequences

- A member can rest a large order without showing it, and trade it at its price, behind the shown orders.
- No public view of the book shows a hidden order, by construction: the feeds rebuild their book from events in which
  it shows nothing.
- The threshold lives in configuration, checked before the journal, so a replay never depends on it.
- A venue upgraded to journal format 11 cannot go back to a version 10 binary once a hidden order is written.
- Not done: a threshold computed from ESMA's turnover bands (FITRS), or versioned by date; the waiver indicator of
  RTS 22 field 61 (`LRGS` among the waiver flags) in transaction reports, and the order's waiver in the order records
  beyond a note; the reference price, negotiated trade and order management facility waivers; the double volume cap.
