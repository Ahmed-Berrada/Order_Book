# REST API (version 1)

Order entry and market data over HTTP/JSON, for integration and administration. Design rationale:
[ADR-0005](../adr/0005-rest-api.md). The generated OpenAPI description is served at
`/v3/api-docs`, with a browsable UI at `/swagger-ui.html`.

REST is not the low-latency path: members trading at speed use [FIX](fix-rules-of-engagement.md).

## Conventions

- Base path `/api/v1`. JSON in and out (`application/json`); errors are RFC 9457 problem details
  (`application/problem+json`).
- **Prices are decimal strings** in responses (`"185.25"`), never binary floating point. Requests may
  send a price as a string or a JSON number; it must be an exact multiple of the tick size (OE-002).
- **Quantities are whole lots.** A fractional quantity such as `10.5` is a `400`, never truncated.
- **Unknown fields are refused** with `400`: a misspelt or unsupported field (for example a trailing
  offset, which does not exist) must not be silently ignored on an order.
- Timestamps are UTC ISO-8601 with microseconds, e.g. `2026-10-08T09:11:38.669599Z`. All events of a
  command share the command's timestamp (RS-006).

## Authentication

With security on (the default; [access control](../rulebook/access-control.md), ADR-0017) every request
carries HTTP Basic credentials, over TLS whenever the port is open beyond loopback (AC-010: `server.ssl.*`, or TLS terminated in front). Roles, from lowest:

| Role | May |
|---|---|
| `READ` | every `GET`: instruments, books, trades made public, order status (of the caller's own orders only, AC-017), the market-data feed |
| `MEMBER` | also enter, replace and cancel orders, for its own member, or its own trader of it (AC-016) |
| `ADMIN` | also set the trading phase, members' and traders' limits, and their kill switches; may act for any member with `X-Member-Id`, and any of its traders with `X-Trader-Id` |

No credentials or wrong ones: `401`. After 5 failures in a row for one user name from one address (the defaults, `lob.security.max-failures` and `lob.security.lockout`), that name is refused from that address for a minute with `429`, `Retry-After` and reason `LOCKED_OUT`, even with the right password (AC-009). The secret is checked for at most five requests of one name and address at a time; more wait up to 2 seconds for a slot, then get `429` with reason `AUTHENTICATION_BUSY`. A role too low, another member named, or a write the browser marks as coming from another site or with a form body (AC-008): `403`. Everything the API does not
name is refused. For local development only, the `dev` profile turns all of it off.

## Endpoints

### `GET /api/v1/instruments`

Listed instruments.

```json
[{"symbol":"AAPL","tickSize":"0.01","maxOrderQuantity":1000000,"maxPrice":"100000.00","halted":false,"phase":"CONTINUOUS"}]
```

`phase` is the [trading phase](../rulebook/trading-phases.md): `CONTINUOUS`, `CALL` or `CLOSED`.

### `PUT /api/v1/instruments/{symbol}/phase`

Moves an instrument to another trading phase (TP-002). Leaving `CALL` runs the uncross (AU-001).

```json
{"phase":"CONTINUOUS"}
```

```json
{"symbol":"AAPL","from":"CALL","to":"CONTINUOUS","auctionPrice":"185.50","auctionVolume":5,"trades":1,
 "commandSequence":6,"timestamp":"2026-10-08T09:11:38.669599Z"}
```

`auctionPrice` is `null`, and `auctionVolume` and `trades` are `0`, when nothing traded. A request for the
current phase is a `409` (`INVALID_PHASE_TRANSITION`). Until members and authentication exist (phases 5
and 8) this is an operator action that anyone who reaches the port can take.

In a `CALL` phase the book can be crossed. Market, IOC, FOK and post-only orders are refused with `422`
(`NOT_ALLOWED_IN_PHASE`); in `CLOSED` every new order and every replace is.

### `POST /api/v1/instruments/{symbol}/orders`

```json
{"side":"BUY","type":"LIMIT","price":"185.25","quantity":10}
{"side":"SELL","type":"MARKET","quantity":5}
```

`type` is `LIMIT`, `MARKET`, `STOP` or `STOP_LIMIT` ([stop orders](../rulebook/stop-orders.md)).
`price` (the limit) is required for `LIMIT` and `STOP_LIMIT` and must be absent otherwise;
`stopPrice` is required for `STOP` and `STOP_LIMIT` and must be absent otherwise. Optional fields
for `LIMIT` and `MARKET` orders
([order types](../rulebook/order-types.md)):

| Field | Values | Default |
|---|---|---|
| `timeInForce` | `GTC`, `IOC`, `FOK`, `DAY` (`GTC` and `DAY` are rejected on a `MARKET` order) | `GTC` for `LIMIT`, `IOC` for `MARKET` |
| `postOnly` | `true` or `false`; `LIMIT` only, and only with `GTC` | `false` |
| `displayQuantity` | The peak of an [iceberg](../rulebook/iceberg-orders.md) order, at most `quantity`; `LIMIT` `GTC` only | `0`, fully visible |
| `hidden` | `true` asks for the [large-in-scale waiver](../rulebook/pre-trade-transparency-waivers.md): the order rests without being shown (PW-001). `LIMIT` only, `GTC` or `DAY`, without `displayQuantity`; worth at least the instrument's threshold, `price` × `quantity` (PW-002) | `false` |

```json
{"side":"BUY","type":"LIMIT","price":"185.25","quantity":10,"timeInForce":"IOC"}
{"side":"SELL","type":"LIMIT","price":"185.40","quantity":10,"postOnly":true}
{"side":"SELL","type":"LIMIT","price":"185.40","quantity":5000,"displayQuantity":100}
{"side":"SELL","type":"LIMIT","price":"185.40","quantity":5000,"hidden":true}
{"side":"SELL","type":"STOP","stopPrice":"180.00","quantity":10}
{"side":"BUY","type":"STOP_LIMIT","stopPrice":"190.00","price":"190.50","quantity":10}
```

`201 Created`, with `Location: /api/v1/instruments/{symbol}/orders/{orderId}`:

```json
{
  "orderId": 7,
  "status": "PARTIALLY_FILLED",
  "commandSequence": 42,
  "timestamp": "2026-10-08T09:11:38.669599Z",
  "filledQuantity": 4,
  "restingQuantity": 6,
  "cancelledQuantity": 0,
  "trades": [{"sequence": 103, "makerOrderId": 3, "price": "185.20", "quantity": 4}]
}
```

`status` follows FIX `OrdStatus`, as the order stands once the command is processed:

| Status | Meaning |
|---|---|
| `NEW` | Rests in the book, nothing filled |
| `PARTIALLY_FILLED` | Partly filled, the rest rests in the book |
| `FILLED` | Completely filled |
| `CANCELLED` | The unfilled remainder of a market, IOC or FOK order was cancelled (CT-006, OT-002, OT-003), possibly after fills |
| `PARKED` | A stop order waits for its trigger, outside the book (ST-003) |

The response describes this order only. A command can also release stop orders (ST-005), whose
events are not in it; if a released stop trades with this order, that fill is included.

### `DELETE /api/v1/instruments/{symbol}/orders/{orderId}`

`200 OK`:

```json
{"orderId": 7, "cancelledQuantity": 6, "commandSequence": 43, "timestamp": "2026-10-08T09:11:39.000001Z"}
```

`404` if the order is not resting (CT-008). The cancel request is still journaled.

### `DELETE /api/v1/instruments/{symbol}/orders?side=BUY`

Mass cancel (RK-006): cancels all the caller's open orders in the instrument, resting and parked stops, on the
`side` given (`BUY` or `SELL`) or on both without one; for a trader, only that trader's orders (RK-013), and for the
member itself, all the member's. Role `MEMBER`. An `ADMIN` without `X-Member-Id` acts as the
operator and cancels every member's orders, and must then also pass `allMembers=true`; without it, or with it from a
member, `400`. Accepted in every phase and while the member is suspended. `200 OK`:

```json
{"symbol": "AAPL", "side": "BUY", "cancelledOrders": 2, "cancelledOrderIds": [1, 2], "commandSequence": 44,
 "timestamp": "2026-10-08T09:11:40.000001Z"}
```

### `PUT /api/v1/instruments/{symbol}/orders/{orderId}`

Replaces a resting order's price and **remaining** quantity (OT-005). The order keeps its ID.

```json
{"price":"185.50","quantity":6}
```

`200 OK`:

```json
{
  "orderId": 1,
  "price": "185.50",
  "priorityKept": false,
  "commandSequence": 4,
  "timestamp": "2026-11-15T10:00:00.000001Z",
  "filledQuantity": 4,
  "restingQuantity": 2,
  "trades": [{"sequence": 9, "makerOrderId": 2, "price": "185.50", "quantity": 4}]
}
```

`priorityKept` is true only when the price is unchanged and the quantity not increased (OT-006). A
replace that crosses the book trades immediately (OT-007). `404 UNKNOWN_ORDER` if the order is not
resting; `422` with the engine's reason if the replace is refused, in which case the order is
unchanged. A hidden order stays hidden, and its replace is refused with `422 NOT_LARGE_IN_SCALE` unless the new price
times the new quantity is still at or above the threshold (PW-003).

### `GET /api/v1/instruments/{symbol}/orders/{orderId}`

```json
{"orderId": 7, "resting": true, "restingQuantity": 6}
```

An order that is not resting (filled, cancelled or unknown) returns `resting: false`.
`restingQuantity` is the full remainder, hidden quantity included, so it is answered to the order's owner only
(AC-017): a `MEMBER` user of the order's member (a user bound to a trader other than `0`, for that trader's own orders
only) or an `ADMIN`. To anyone else, a `READ` user or another member's, someone else's order is answered exactly
as an unknown order: `200` with `resting: false` and `restingQuantity: 0`. The headers `X-Member-Id` and
`X-Trader-Id` do not apply.

### Members

[Members and risk](../rulebook/members-and-risk.md): an order, a replace or a cancel is entered for the member
named by the header `X-Member-Id` (a positive number, one of the venue's configured members: another is a `400`,
AC-015); without it the operator (member `0`) acts, with no limits. A member can cancel and replace only its own orders (MB-003): another's order is a `404`. With
[authentication](#authentication) on, a `MEMBER` user acts for its own member whatever the header says (naming
another member is a `403`), and the endpoints below need `ADMIN`.

| Endpoint | Does |
|---|---|
| `GET /api/v1/members/{memberId}` | The member's state in every instrument: `suspended`, `netPosition` and each limit (`0` means none) |
| `PUT /api/v1/members/{memberId}/limits` | Sets the limits in every instrument. Body: `maxOrderQuantity`, `maxOrderNotional` (a price times a quantity, e.g. `1000.00`), `priceCollarBps`, `maxOpenOrders`, `maxNetPosition`, all `0` or more. Returns the member's state |
| `PUT /api/v1/members/{memberId}/suspension` | The kill switch: suspends the member and cancels its open orders in every instrument. Returns `{"memberId":2,"suspended":true,"cancelledOrders":2}`. `409 INVALID_MEMBER` if already suspended |
| `DELETE /api/v1/members/{memberId}/suspension` | Lifts the suspension. `409 INVALID_MEMBER` if the member is not suspended |

Limits can also be configured (`lob.members`, see `application.yml`); the venue applies them when it starts
and journals a change only if the configured limits differ from the instrument's. An order that breaks a
limit is a `422` with `RISK_ORDER_QUANTITY`, `RISK_ORDER_NOTIONAL`, `RISK_PRICE_COLLAR`, `RISK_OPEN_ORDERS`,
`RISK_POSITION` or `MEMBER_SUSPENDED`.

### Traders

A member's [traders](../rulebook/members-and-risk.md#traders) are configured under it (`lob.members[i].traders`,
see `application.yml`), each with a positive ID unique within the member; the member itself is trader `0`. An order,
a replace or a cancel is entered for the trader named by the header `X-Trader-Id`, with `X-Member-Id` naming its
member; without it, for the member itself. A `MEMBER` user configured with a `trader-id`, or a token with the trader
claim (`lob_trader`) other than `0`, acts for that trader whatever the header says: the header may name only that
trader, and anything else is a `403`, as is any trader from a user of the member itself. A trader claim of `0` is the
member itself, as if the claim were absent; one that is not `0` or a positive ID, or names a trader its member does
not have, is a `401`. From an `ADMIN`, a trader its member does not have, or a trader without a member, is a `400`
(AC-016). A trader cancels and replaces only its own orders (MB-007), and its mass cancel cancels only its own
(RK-013). Its orders are checked against its member's limits, then its own (RK-010): the reasons are the same, plus
`TRADER_SUSPENDED`. A replace by the member itself of a trader's order is checked against that trader's limits and
suspension too (RK-010). Restricted instruments stay the member's; the credit limit and the throttles are the member's,
and a trader may also have its own (RK-014, OE-011).

| Endpoint | Does |
|---|---|
| `GET /api/v1/members/{memberId}/traders/{traderId}` | The trader's state in every instrument: `suspended`, `netPosition` and each limit (`0` means none) |
| `PUT /api/v1/members/{memberId}/traders/{traderId}/limits` | Sets the trader's own limits in every instrument (RK-009), the body as for a member's. Returns the trader's state |
| `PUT /api/v1/members/{memberId}/traders/{traderId}/suspension` | The trader's kill switch (RK-012): suspends it and cancels its open orders in every instrument. Returns `{"memberId":1,"traderId":7,"suspended":true,"cancelledOrders":2}`. An instrument where the trader is already suspended counts as done, with no order cancelled there, so the request can be repeated until the trader is suspended everywhere: `200` with `cancelledOrders` `0` if it already was. `409` for any other refusal |
| `DELETE /api/v1/members/{memberId}/traders/{traderId}/suspension` | Lifts the trader's suspension in every instrument. An instrument where it is not suspended counts as done: `200` if it was suspended nowhere. `409` for any other refusal |

All four need `ADMIN`, and a trader not configured under the member is a `404`. Traders' limits can also be
configured (`lob.members[i].traders[j].limits`); they are applied when the venue starts, like members'.

### FIX sessions

With the FIX gateway enabled, the operator's kill switch for one member session (RK-015):

| Endpoint | Does |
|---|---|
| `PUT /api/v1/fix/sessions/{compId}/suspension` | Logs the session out at once and rejects its Logon until resumed; orders and replaces it sends from then on are refused with `SESSION_SUSPENDED`. A trader's session also suspends its trader in every instrument (RK-012), cancelling all its open orders, FIX and REST alike, including one the session was already submitting. Returns `{"compId":"ALPHA_T7","memberId":1,"traderId":7,"suspended":true,"cancelledOrders":2}`; for the member's own session (`traderId` `0`) nothing is cancelled and `cancelledOrders` is `0`, and an order it was already submitting may still be accepted after the response. Repeatable until it succeeds everywhere |
| `DELETE /api/v1/fix/sessions/{compId}/suspension` | Resumes a trader's session's trader in every instrument, then lets the session log on again |

Both need `ADMIN`. A drop copy session, or a CompID that is not a member session, is a `404`, as is the path when
the gateway is off. The session's block is held in memory and lifted by a restart; a trader's suspension stays.

### Self-trade prevention

REST orders have no [self-trade prevention](../rulebook/self-trade-prevention.md) group: the API has no
notion of who is calling until phases 5 and 8, and a group chosen by the caller would be no protection.
A REST order therefore trades with anyone, including the resting orders of FIX members; an order of a
FIX member that is cancelled by prevention shows up in the book and in `restingQuantity` like any other
cancel.

### `GET /api/v1/instruments/{symbol}/book?depth=10`

`depth` is 1 to 100 (default 10). Quantities are what the market may see: an iceberg counts with its
peak only (IC-002), and a hidden order not at all, its price included (PW-006).

```json
{
  "symbol": "AAPL",
  "commandSequence": 43,
  "phase": "CONTINUOUS",
  "bids": [{"price": "185.20", "quantity": 12, "orders": 2}],
  "asks": [{"price": "185.25", "quantity": 4, "orders": 1}]
}
```

### `GET /api/v1/instruments/{symbol}/trades?since=...`

The instrument's trades as the venue makes them public ([post-trade transparency](../rulebook/post-trade-transparency.md),
TT-001 to TT-008), in the order they became public: by publication time, then by trade. A trade below the
instrument's large-in-scale thresholds is public from its trade time; a large-in-scale one only from the end of its
deferral, flagged `LRGS` (TT-004, TT-005). A request sees the trades public by the venue's time less one
microsecond (`asOf`), never one before its publication time (TT-006).

| Parameter | Meaning | Default |
|---|---|---|
| `since` | ISO-8601 instant: only trades made public after it; `400` if it cannot be held in microseconds since the epoch (beyond the year 294,000 either way) | every trade |
| `limit` | 1 to 1000 trades; a response may hold more, to end with every trade of its last publication time | `1000` |

```json
{
  "symbol": "AAPL",
  "asOf": "2026-12-02T11:00:02.499999Z",
  "next": "2026-12-02T11:00:02.499999Z",
  "complete": true,
  "trades": [{
    "transactionId": "AAPL0000000000000000006",
    "tradeTime": "2026-12-02T10:00:00.000004Z",
    "publicationTime": "2026-12-02T11:00:00.000004Z",
    "instrumentIdType": "ISIN", "instrumentId": "US0378331005",
    "price": "100.00", "currency": "EUR", "quantity": 4000, "venue": "XLOB",
    "flags": ["LRGS"]
  }]
}
```

To follow the trades, ask again with `since` set to `next`: it misses none and repeats none. `complete` is `false`
when the response stopped at `limit`; `next` is then its last publication time. `instrumentIdType` is `SYMBOL`, and
`instrumentId` the symbol, for an instrument the venue has no ISIN for. It needs the `READ` role, as every `GET`.

## Errors

| Status | When | `reason` |
|---|---|---|
| `400` | Malformed JSON, missing or unknown field, fractional quantity, price, `postOnly`, `displayQuantity` or `hidden` on a market or stop order, depth out of range | — |
| `404` | Unknown symbol (OE-001) | `UNKNOWN_INSTRUMENT` |
| `409` | Phase change to the current phase (TP-002); suspending a suspended member or resuming one that is not (RK-004, RK-005); a trader command the engine refuses for another reason than the trader's being already in the state asked (RK-012) | `INVALID_PHASE_TRANSITION`, `INVALID_MEMBER`, `INVALID_TRADER` |
| `404` | A trader not configured under the member, on the trader endpoints (AC-016) | — |
| `404` | Cancel or replace of an order that is not resting (CT-008, OT-005) | `UNKNOWN_ORDER` |
| `422` | Off-tick price (OE-002) | `OFF_TICK_PRICE` |
| `422` | Rejected by the engine (CT-007, CT-009, OT-001, OT-004); the body carries the `orderId` it consumed | `INVALID_QUANTITY`, `QUANTITY_ABOVE_MAXIMUM`, `INVALID_PRICE`, `PRICE_ABOVE_MAXIMUM`, `NO_LIQUIDITY`, `INVALID_TIME_IN_FORCE`, `POST_ONLY_WOULD_TRADE`, `INVALID_DISPLAY_QUANTITY`, `STOP_PRICE_ALREADY_REACHED`, `NOT_ALLOWED_IN_PHASE`, `INVALID_TICK_SIZE`, `MEMBER_SUSPENDED`, `TRADER_SUSPENDED`, `RISK_ORDER_QUANTITY`, `RISK_ORDER_NOTIONAL`, `RISK_PRICE_COLLAR`, `RISK_OPEN_ORDERS`, `RISK_POSITION` |
| `422` | Replace refused by the engine (OT-005); the order is unchanged | the same reasons |
| `422` | A hidden order, or a replace of one, worth less than the instrument's large-in-scale threshold, or in an instrument without one (PW-002, PW-003); not journaled, no order ID. Assessed only once the cheaper checks pass: a hidden order that is `IOC` or `FOK`, has a `displayQuantity` or a price or quantity that is not positive, and a replace in the `CLOSED` phase or with a new price or quantity that is not positive, get the engine's reason instead | `NOT_LARGE_IN_SCALE` |
| `403` | The member is restricted from this instrument (RK-007): new orders and replaces are refused, cancels are accepted | `RESTRICTED` |
| `403` | The order would take the member, or its trader, over its credit limit across the venue (RK-008, RK-014); cancels are accepted | `CREDIT_LIMIT` |
| `429` | The member, or its trader, is over its message rate (OE-008, OE-011) or its order-to-trade ratio for the day (OE-009, OE-011), with `Retry-After` in seconds: until the next message is accepted, or at most until the end of the UTC day (new trades can lift the ratio refusal sooner). Cancels are never refused this way | `THROTTLED`, `ORDER_TO_TRADE_LIMIT` |
| `503` | Queue full (OE-005), with `Retry-After: 1` | `OVERLOADED` |
| `503` | Instrument halted (OE-006) or venue shutting down (OE-007) | `HALTED`, `STOPPED` |
| `500` | The command's journal write failed: **its outcome is unknown** (ADR-0003 §8) | `OUTCOME_UNKNOWN` |
| `503` | No response within the request timeout: **outcome unknown** | — |

Example:

```json
{
  "type": "about:blank",
  "title": "Order rejected",
  "status": 422,
  "detail": "Order 9 rejected: QUANTITY_ABOVE_MAXIMUM",
  "reason": "QUANTITY_ABOVE_MAXIMUM",
  "orderId": 9
}
```

**Unknown outcomes.** After a `500 OUTCOME_UNKNOWN` or a timeout, the order may or may not exist. REST
has no client order ID yet, so the member must inspect the book. The FIX gateway solves this
with `ClOrdID` and order status requests.
