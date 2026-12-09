# Rulebook: pre-trade transparency waivers

A trading venue makes public, continuously and in real time, the current bid and offer prices and the depth of
trading interest at those prices that its systems advertise (MiFIR art. 3). Its competent authority may waive that
obligation for some orders (MiFIR art. 4; RTS 1, Delegated Regulation 2017/587, art. 4 to 8), among them an order
that is **large in scale compared with normal market size** (art. 4(1)(c)): such an order may rest in the book
without being shown. This chapter defines how the venue offers that waiver. Every rule ID is cited by tests through
`@Rulebook("PW-xxx")`. Design: [ADR-0030](../adr/0030-pre-trade-transparency-waivers.md); formats:
[REST API](../interfaces/rest-api.md#post-apiv1instrumentssymbolorders),
[FIX rules of engagement](../interfaces/fix-rules-of-engagement.md#newordersingle-35d) and the
[market data feeds](../interfaces/market-data-websocket.md). Not legal advice: the
[regulatory mapping](../compliance/regulatory-mapping.md) says what is covered and what is not.

The venue offers no other waiver: not the reference price waiver (art. 4(1)(a)), nor the negotiated trade waiver
(art. 4(1)(b)), nor the order management facility waiver (art. 4(1)(d)).

## The large-in-scale order waiver

**PW-001: A hidden order is asked for.** A member asks for the waiver order by order: over REST with `hidden: true`,
over FIX with `MaxFloor` (111) `= 0`, the order showing nothing. Only a LIMIT order that rests can be hidden: time
in force GTC or DAY, with or without post-only. A hidden order with a display quantity (an iceberg cannot be hidden
too), or with time in force IOC or FOK, is rejected by the engine with `INVALID_DISPLAY_QUANTITY`, quantity and price
being checked first (IC-001); all of these come before the threshold of PW-002. MARKET and STOP orders cannot be hidden. The venue never hides an order the member did
not ask to hide. A hidden order is journaled as such (command type 14, journal format 11), and its resting order
shows a displayed quantity of 0 in the events and snapshots; after a restart or a failover it is still hidden.

**PW-002: Large in scale at entry.** An instrument has a configured minimum value for a hidden order, in its
currency: the large-in-scale threshold of RTS 1 Annex II Table 1 for the instrument's band of average daily
turnover, as the operator reads it; the venue neither computes the turnover nor carries the table. A hidden order is
accepted only if its value at entry, its limit price times its quantity, exactly, is at or above that threshold (a
value equal to it reaches it). Otherwise, and for every hidden order in an instrument without a threshold, the
request is refused before the instrument with `NOT_LARGE_IN_SCALE`: it is not journaled, and has no order ID. The
threshold is assessed only for an order that may be hidden (PW-001) with a positive price and quantity; any other
goes to the engine, which rejects it with its own reason. Being assessed before the instrument, it comes before the
trading phase and the member's suspension: a hidden order below the threshold is refused `NOT_LARGE_IN_SCALE` in the
`CLOSED` phase, or from a suspended member, too.

**PW-003: An amendment is assessed again.** A replace of a hidden order is assessed like an entry (RTS 1 art. 7
speaks of an order large in scale at the point of entry or following any amendment): unless its new price times its
new quantity is at or above the threshold, it is refused before the instrument with `NOT_LARGE_IN_SCALE`, and the
order stays as it was. It is assessed on the instrument's thread, after what the engine would refuse first: a
replace in the `CLOSED` phase gets `NOT_ALLOWED_IN_PHASE`, one with a new price or quantity that is not positive
`INVALID_PRICE` or `INVALID_QUANTITY`, whatever its value; a suspended member or trader has no resting order (RK-004,
RK-012), so its replace gets `UNKNOWN_ORDER`. An accepted replace keeps the order hidden and follows the priority rules of OT-006 within
the hidden orders at its price (PW-005).

**PW-004: Partial fills.** A hidden order stays hidden after partial fills, even once its remainder is worth less than
the threshold. This is the venue's reading of RTS 1 art. 7 and of ESMA's guidance that an order large in scale when
entered keeps the waiver when partly executed, which this project could not check against the current texts; an
amendment is assessed again (PW-003).

## Trading

**PW-005: Price, display, time.** A hidden order trades with incoming orders like any other resting order, at its own
price (CT-003), but at one price what is shown trades first: fully visible orders and icebergs' peaks, in their
queue (CT-002, IC-003, IC-004), then the hidden orders, oldest first. An iceberg's refilled peak is shown, so it
ranks ahead of the hidden orders at its price, as its hidden reserve ranks behind the orders queued after it. A
hidden order is traded whole, not by peaks. Its quantity is executable: a FOK order counts it (OT-003), a post-only
order that would trade with it is rejected (OT-004), and self-trade prevention applies to it (SP-001).

**PW-006: Nothing of a hidden order is public.** A hidden order is in no public view of the book: not in a level's
quantity nor its number of orders, nor a price at which only hidden orders rest, nor the best bid and offer, in the
level-2 feeds (snapshots, updates and the images given on reconnection, MD-001 to MD-006, BF-001), and in
`GET .../book`. A command that changes only hidden orders changes no level, so it publishes no level. The member sees
its own order as any other: the order's acknowledgement, `GET .../orders/{id}` and its execution reports;
`GET .../orders/{id}` answers anyone else, a `READ` user or another member, as for an unknown order (AC-017). The
operator sees it too, and so does every drop copy session, which is the venue's or its clearing's and copies every
member's execution reports (DC-001). The best bid and offer at which credit limits reckon an order exclude hidden
orders (RK-008), so that a refusal does not reveal one. A trade
with a hidden order is a trade like any other: published under the post-trade rules, at once or deferred if it is
large in scale itself (TT-003, TT-004), its book change being only that of the incoming order.

What cannot be kept from the market is the effect of a trade with a hidden order: an incoming order that would trade
with a hidden order priced outside the volatility band breaches it like any other fill (VI-002), and the
interruption that follows is public (VI-003: `VolatilityInterruption` with the price that breached, and the phase
change), telling the market that executable interest rested at that price. This is inherent: the band protects the
market from trades at such prices, whoever's order would make them.

**PW-007: Call phases and auctions.** A hidden order may be entered, replaced and cancelled during a call phase like
any order (TP-005, TP-006), and stays hidden: unlike an iceberg (TP-008), it is not shown in full during the call.
It takes part in the uncross with its whole quantity, which counts in the auction price and volume (AU-001), and it
trades after the shown orders at its price (PW-005). The venue publishes no indicative auction price or volume, so
nothing of a hidden order is public before the uncross; the uncross's trades are published as trades (PW-006).
