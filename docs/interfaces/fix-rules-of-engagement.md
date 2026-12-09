# FIX Rules of Engagement (FIX 4.4)

How members trade on the venue over FIX: the document an exchange gives its members before
certification. Design rationale: [ADR-0006](../adr/0006-fix-gateway.md). Matching behaviour is
specified in the [rulebook](../rulebook/); this document only covers the protocol.

## Session layer

| Item | Value |
|---|---|
| Protocol | FIX 4.4 over TCP |
| Venue `SenderCompID` / member `TargetCompID` | `LOB` / one per member, and one per trader of a member, declared in the venue configuration (see Members and limits) |
| Heartbeat interval | Set by the member in Logon (`108`), 30 s recommended |
| Sequence numbers | Persisted by the venue across restarts and reconnections |
| Resend | Standard `ResendRequest` / `SequenceReset`. Messages sent while a member is disconnected (for example fills of its resting orders) are delivered by resend after it logs on again |
| Authentication | The Logon must carry a `Password` (tag 554) matching the hash configured for the session's CompID (`lob.fix.passwords`, AC-007); otherwise the Logon is rejected and the connection closed. After 5 failed Logons in a row for a CompID from one address, its Logons from that address are rejected for a minute whatever the password (AC-009); both numbers are the venue's defaults. The acceptor listens on `127.0.0.1` unless `lob.fix.bind-address` opens it, and then only over TLS 1.2 or 1.3 (`lob.fix.tls.*`, AC-010); with `lob.fix.tls.need-client-auth`, the connection must also present a certificate from a CA in the venue's trust store (mutual TLS, AC-011), whose one common name (`CN`) is the session's CompID (AC-013, unless `lob.fix.tls.bind-certificate-to-comp-id=false`) |
| Session kill switch | The operator may suspend a session (RK-015): it is sent a `Logout` with `Text=SESSION_SUSPENDED` and disconnected, and its Logons are rejected until it is resumed. A trader's session also suspends its trader, whose open orders are cancelled (`Text=KILL_SWITCH`, delivered by resend at the next logon); the member's own session cancels nothing |
| Cancel on disconnect | Off unless configured for the session (RK-016, `lob.fix.cancel-on-disconnect`). A session configured for it that is disconnected, by its Logout, a dropped connection, a heartbeat timeout (no message for 2.4 heartbeat intervals) or a Logout the venue sends for a session-level fault of the counterparty (a sequence number too low, an unanswered test request), and does not log on again within its grace period (`5s` by default, `0s` at once) has its party's open orders and parked stops cancelled in every instrument: a trader's session its trader's (scope `TRADER`), the member's own session all its member's, its traders' and REST orders included (scope `MEMBER`). Each order is reported `150=4` with `Text=CANCEL_ON_DISCONNECT`, delivered by resend at the next logon. Logging on within the grace period cancels nothing. Only the venue's session kill switch (RK-015), even if the session is resumed before its logout completes, and the venue stopping log a session out without cancelling on disconnect |
| Validation | Messages are checked against the FIX 4.4 data dictionary; a malformed message gets a session `Reject` (`35=3`). A field the venue requires but FIX 4.4 makes optional, such as `OrderQty`, gets a `BusinessMessageReject` with reason `5`, naming the field in `Text` |

Unsupported application messages get a `BusinessMessageReject` (`35=j`).

## Order entry

### NewOrderSingle (`35=D`)

| Tag | Field | Rules |
|---|---|---|
| 11 | ClOrdID | Required. Unique per session; a duplicate is rejected (`OrdRejReason=6`) |
| 55 | Symbol | Required. A listed instrument (OE-001) |
| 54 | Side | `1` Buy, `2` Sell |
| 40 | OrdType | `1` Market, `2` Limit, `3` Stop, `4` Stop limit ([stop orders](../rulebook/stop-orders.md)) |
| 44 | Price | Required for Limit and Stop limit, forbidden otherwise. Multiple of the tick size (OE-002) |
| 99 | StopPx | Required for Stop and Stop limit, forbidden otherwise. Multiple of the tick size |
| 38 | OrderQty | Whole lots |
| 59 | TimeInForce | Optional, not allowed on stop orders. Limit: `0` Day (default) rests until the instrument closes ([day orders](../rulebook/day-orders.md)), `1` GTC until cancelled, `3` IOC, `4` FOK. Market: `0` Day (default) and `3` mean IOC, `4` FOK; `1` GTC is rejected (OT-001). Other values are refused |
| 18 | ExecInst | Optional, limit orders only: `6` Participate don't initiate, i.e. post-only (OT-004). Other values are refused |
| 111 | MaxFloor | Optional, limit GTC orders only: the peak of an [iceberg](../rulebook/iceberg-orders.md) order, in whole lots, at most `OrderQty` (IC-001). `0`, nothing shown, asks for the [large-in-scale waiver](../rulebook/pre-trade-transparency-waivers.md) (PW-001): a limit order, Day or GTC, that rests hidden if worth at least the instrument's threshold, `Price` × `OrderQty` (PW-002); refused `NOT_LARGE_IN_SCALE` otherwise, but only once it is a valid hidden order: `MaxFloor=0` on an IOC or FOK order is rejected `INVALID_DISPLAY_QUANTITY`, and a price or quantity that is not positive with the engine's reason, whatever its value. Before phase 7f, `MaxFloor=0` was taken as a fully visible order |
| 60 | TransactTime | Required by FIX; the venue's own timestamp is authoritative |
| 453 | NoPartyIDs | Optional: the executing trader, from a member's own session (see Executing trader) |

### Executing trader (Parties, `453`)

A member's own session may enter each order for one of the member's traders (MB-009), configured under the member in
`lob.members[i].traders`, whether or not the trader has a session of its own. The order carries a Parties block with one
party:

| Tag | Field | Value |
|---|---|---|
| 453 | NoPartyIDs | `1`, or more if parties of other roles, which the venue ignores, are sent too |
| 448 | PartyID | the trader ID, a positive number unique within the member, in its canonical decimal form: no sign, no leading zero (`7`, not `07` or `+7`, which are refused) |
| 447 | PartyIDSource | `D` Proprietary / custom code |
| 452 | PartyRole | `12` Executing trader |

The order is then the trader's, as if its own session had sent it: checked against the trader's limits, suspension,
throttles and credit limit after the member's, and attributed to it in trades and order records. An OrderCancelRequest
or OrderCancelReplaceRequest with the same block acts for that trader and reaches only its orders: another trader's order
is unknown to it (`CxlRejReason=1`). Without a block, a request acts for the member itself, trader `0`, which reaches all
the member's orders sent on the session. Every ExecutionReport of an order entered with a block repeats it, rejections
and unsolicited reports included. A trader's session may send the block naming its own trader only.

| Refusal | Text (58) |
|---|---|
| From a member's own session, a PartyID that is not a configured trader of the member, or not in canonical form | `UNKNOWN_TRADER` |
| From a trader's session, a trader other than its own, or its own not in canonical form | `TRADER_NOT_ALLOWED` |
| Two parties of role `12`, or one whose source is not `D` | `INVALID_PARTIES` |

A NewOrderSingle is refused with `OrdRejReason=99` and `OrderID=NONE`, a cancel or replace request with an
OrderCancelReject, `CxlRejReason=99`. FIX 4.4's OrderMassCancelRequest has no Parties block: from a member's own session
it cancels all the member's orders, including those entered for its traders. OrderStatusRequest's Parties are ignored.

### OrderCancelRequest (`35=F`)

`41 OrigClOrdID` names the order to cancel; `11 ClOrdID` identifies the request; `55` and `54` must
match the original order. A member can only cancel its own orders; with a Parties block naming a trader, only that
trader's (see Executing trader).

### OrderCancelReplaceRequest (`35=G`)

Changes the price and quantity of a resting limit order (OT-005 to OT-008). `11 ClOrdID` is the
request's new identifier, `41 OrigClOrdID` any ClOrdID the order has carried; `55` and `54` must match
the order; `40` must be `2` Limit, with `44 Price`. `38 OrderQty` is the new **total** quantity,
fills included: the order's remaining quantity becomes `OrderQty − CumQty`, which must be positive.
TimeInForce and ExecInst cannot be changed and are ignored. A parked stop order cannot be replaced
(ST-007): the request is answered with `CxlRejReason=0`, `NOT_RESTING`; cancel it and send a new one.

A successful replace is reported with `150=5` (Replaced), the new `ClOrdID`, the previous one in
`OrigClOrdID`, the new `OrderQty`, `Price` and `LeavesQty`. If the new price crosses the book, `Trade`
reports follow at once (OT-007). From then on the order answers to its new ClOrdID. Keeping the same
price with a smaller or equal quantity keeps the order's place in the queue; anything else loses it
(OT-006). A hidden order (`MaxFloor=0`) stays hidden; its replace is refused, `CxlRejReason=99`,
`NOT_LARGE_IN_SCALE`, unless the new price times the new remaining quantity is still at or above the instrument's
large-in-scale threshold (PW-003).

### OrderMassCancelRequest (`35=q`)

`11 ClOrdID`, `530 MassCancelRequestType`, `60 TransactTime`, and optionally `55 Symbol` and `54 Side`. Cancels
all the session's member's open orders, resting and parked stops, on that side or on both (RK-006); from a trader's
session, only that trader's orders (RK-013), and from the member's own session, all the member's, its traders'
included:

| `530` | Scope |
|---|---|
| `1` | the instrument named in `55` |
| `7` | every instrument |

Each order cancelled that the session entered over FIX since the gateway started is reported first, as an
ExecutionReport `150=4` with `Text=MASS_CANCEL`; orders entered over REST or before a restart are cancelled and
counted but have no ExecutionReport (see Current limitations). Then an OrderMassCancelReport (`35=r`) gives
`531 MassCancelResponse` (the request type), `533 TotalAffectedOrders`, `37=NONE` and `60 TransactTime`, the
venue's time of the cancel. It goes to the session only, not to drop copies, which see each cancel. If an
instrument refused the request (a halt, say) while others accepted it, `58 Text` lists it after
`NOT_CANCELLED_IN`; one whose outcome is unknown (a failed journal write) is listed after `OUTCOME_UNKNOWN_IN`,
and its orders may have been cancelled: check them with OrderStatusRequest. The request is rejected only when
every instrument refused it. A rejected request gets `531=0`, with `532 MassCancelRejectReason` when FIX 4.4 has a
value for the reason (`1` unknown security, `0` an unsupported request type) and the reason in `58 Text`
(`UNKNOWN_INSTRUMENT`, `UNSUPPORTED_MASS_CANCEL_REQUEST_TYPE`, `INVALID_SIDE`, `DUPLICATE_CLORDID`). A mass cancel
is accepted in every phase and while the member is suspended, and does not suspend it.

### TradingSessionStatus (`35=h`) and TradingSessionStatusRequest (`35=g`)

FIX 4.4's TradingSessionStatus names no instrument, so each instrument is a trading session of its own:
`336 TradingSessionID` is its symbol. `340 TradSesStatus`:

| Venue state | `340` |
|---|---|
| Continuous trading | `2` Open |
| Call phase, before an auction | `4` Pre-open |
| Closed | `3` Closed |
| Stopped after a journal failure (OE-006) | `1` Halted |

Every member and drop copy session receives the status of each instrument when it logs on, and again whenever an
instrument's phase changes (`325 UnsolicitedIndicator=Y`), after the reports of the command that changed it; a
change made by the volatility band carries `58 Text=VOLATILITY_INTERRUPTION` (FS-001). A member may ask with
`35=g` (`335 TradSesReqID`, `263 SubscriptionRequestType`, and `336` for one instrument or none for all): it gets
a snapshot with `335` echoed and `325=N`, and the changes keep coming as they do anyway, whatever `263` asks. An
unknown `336` is answered with `340=6`, `567 TradSesStatusRejReason=1` and `58 Text=UNKNOWN_INSTRUMENT` (FS-002).
A halted instrument carries `58 Text=HALTED`; a phase that cannot be read at that moment (a full queue, a venue
stopping) is `340=0` Unknown with the reason in `58` (`OVERLOADED`, `STOPPED`). Each status gives the phase at the
end of a command, and a session never receives one older than one it already has. A halt after a journal failure
is not announced when it happens: it shows at the next logon or request.

### OrderStatusRequest (`35=H`)

`11 ClOrdID` (the order's ClOrdID), `55`, `54`. Answered with an ExecutionReport `150=I`.

### Self-trade prevention

Every member is its own [self-trade prevention](../rulebook/self-trade-prevention.md) group, shared by all its
sessions, its traders' included: orders sent on the sessions of one member never trade with each other, whichever
instrument they are for. Nothing is sent in the order; the venue applies the group of the session it arrives on, so
a member cannot choose or dodge it. The *mode* is a venue setting (`lob.fix.self-trade-mode`), the same for every member:

| Mode | When an order meets one of its own member's resting orders |
|---|---|
| `CANCEL_NEWEST` (default) | The new order's remaining quantity is cancelled |
| `CANCEL_OLDEST` | The resting order is cancelled, and matching continues |
| `CANCEL_BOTH` | Both are cancelled |

Each cancel is an ExecutionReport `150=4 / 39=4` with `Text=SELF_TRADE_PREVENTION`, sent to the owner of
the cancelled order, in event order (SP-005). The group is the member ID configured for the session, or else a
number derived from the session's CompID (see `FixGatewayConfig.selfTradeGroup`), so it does not change when members
are added or reordered. The venue does not start if two members would share a group. Orders from other channels,
such as REST, have no group and trade with anyone, members' orders included.

## Execution reports (`35=8`)

| Event | ExecType (150) | OrdStatus (39) |
|---|---|---|
| Order accepted and resting | `0` New | `0` New |
| Fill | `F` Trade | `1` Partially filled or `2` Filled |
| Remainder of a market, IOC or FOK order cancelled (CT-006, OT-002, OT-003), or an order cancelled by self-trade prevention (SP-002 to SP-004); `Text` gives the reason | `4` Canceled | `4` Canceled |
| Replace confirmed | `5` Replaced | `0` New or `1` Partially filled |
| Stop order accepted (parked, ST-003) | `0` New | `0` New |
| Stop order triggered (ST-005); `378 ExecRestatementReason=99`, `Text=STOP_TRIGGERED`. FIX 4.4 has no ExecType for a trigger | `D` Restated | `0` New |
| Cancel confirmed | `4` Canceled | `4` Canceled |
| Order rejected | `8` Rejected | `8` Rejected |
| Status request answered | `I` Order status | current status |
| Outcome unknown (journal failure) | `A` Pending new | `A` Pending new |

Every report carries `37 OrderID` (`<symbol>-<engine order ID>`, or `NONE` when no order was created),
`17 ExecID` (`<symbol>-<event sequence>`, unique), `11 ClOrdID`, `55`, `54`, `38`, `14 CumQty`,
`151 LeavesQty`, `6 AvgPx` and `60 TransactTime` (the command's timestamp, microseconds, RS-006).
Fills add `31 LastPx` and `32 LastQty`. **Both** sides of a trade receive a fill report: the taker in
reply to its order, the maker on its own session, whoever caused the trade (another FIX member or the
REST API). The maker's report has the same ExecID as the taker's with a `-M` suffix. An order
cancelled or replaced by another channel (for example an operator over REST) gets an unsolicited
`Canceled` or `Replaced` report on its owner's session.

An order accepted and filled by the same command gets a `New` report, then one `Trade` report per
fill, in execution order. An iceberg is reported like any order: `LeavesQty` is its whole remainder,
hidden quantity included, and its refills produce no report. A triggered stop's fills are reported to
the stop's owner, as its own, even though another member's order caused the trigger.

### Rejections

| Cause | OrdRejReason (103) | Text (58) |
|---|---|---|
| Unknown symbol (OE-001) | `1` Unknown symbol | `UNKNOWN_INSTRUMENT` |
| Venue shutting down (OE-007) | `2` Exchange closed | `STOPPED` |
| Quantity above the instrument maximum | `3` Order exceeds limit | `QUANTITY_ABOVE_MAXIMUM` |
| Price above the instrument maximum | `3` Order exceeds limit | `PRICE_ABOVE_MAXIMUM` |
| Duplicate ClOrdID | `6` Duplicate order | `DUPLICATE_CLORDID` |
| Unsupported field value (Side other than buy/sell, TimeInForce, ExecInst, OrdType), price or ExecInst on a market order, price missing on a limit order | `11` Unsupported order characteristic | `UNSUPPORTED_SIDE`, `UNSUPPORTED_TIME_IN_FORCE`, `UNSUPPORTED_EXEC_INST`, `UNSUPPORTED_ORD_TYPE`, `PRICE_NOT_ALLOWED_FOR_MARKET`, `POST_ONLY_NOT_ALLOWED_FOR_MARKET`, `MAX_FLOOR_NOT_ALLOWED_FOR_MARKET`, `PRICE_REQUIRED_FOR_LIMIT`, `STOP_PRICE_REQUIRED`, `STOP_PRICE_NOT_ALLOWED`, `STOP_ORDER_ATTRIBUTES` (TimeInForce, ExecInst or MaxFloor on a stop order) |
| Time in force not allowed for the order (GTC market order, post-only IOC or FOK) | `11` Unsupported order characteristic | `INVALID_TIME_IN_FORCE` |
| Zero, negative or fractional quantity; negative or fractional MaxFloor; MaxFloor above the quantity or on an IOC or FOK order, `MaxFloor=0` included | `13` Incorrect quantity | `INVALID_QUANTITY`, `FRACTIONAL_QUANTITY`, `INVALID_DISPLAY_QUANTITY` |
| Off-tick or non-positive price, no liquidity, post-only order that would trade, stop price already reached, overload, halt, the member's or the trader's message rate (OE-008, OE-011) or order-to-trade ratio (OE-009, OE-011), an instrument the member is restricted from (RK-007), the member's or the trader's credit limit (RK-008, RK-014), a hidden order (`MaxFloor=0`) below the instrument's large-in-scale threshold (PW-002), a suspended trader (RK-012), a suspended session not yet logged out (RK-015), Parties naming a trader the session may not act for (MB-009) | `99` Other | `OFF_TICK_PRICE`, `INVALID_PRICE`, `NO_LIQUIDITY`, `POST_ONLY_WOULD_TRADE`, `STOP_PRICE_ALREADY_REACHED`, `OVERLOADED`, `HALTED`, `THROTTLED`, `ORDER_TO_TRADE_LIMIT`, `RESTRICTED`, `CREDIT_LIMIT`, `NOT_LARGE_IN_SCALE`, `TRADER_SUSPENDED`, `SESSION_SUSPENDED`, `UNKNOWN_TRADER`, `TRADER_NOT_ALLOWED`, `INVALID_PARTIES` |

Rejections by the engine carry the `OrderID` they consumed (CT-010); refusals before the engine carry
`OrderID=NONE` and were not journaled.

`NOT_LARGE_IN_SCALE` (PW-002) is checked after the reasons above that need no instrument: a hidden order (`MaxFloor=0`)
that is IOC or FOK is rejected `INVALID_DISPLAY_QUANTITY`, and one whose price or quantity is not positive
`INVALID_PRICE` or `INVALID_QUANTITY`, by the engine, whatever its value. It is checked before the instrument, so before
the trading phase and the member's suspension: a hidden order below the threshold gets `NOT_LARGE_IN_SCALE`, not
`NOT_ALLOWED_IN_PHASE` or `MEMBER_SUSPENDED`.

### OrderCancelReject (`35=9`)

`434 CxlRejResponseTo` is `1` for a cancel request and `2` for a cancel/replace request, and
`102 CxlRejReason`:

| Reason | When | Text (58) |
|---|---|---|
| `0` Too late to cancel | The order exists but no longer rests (filled or already cancelled) | `NOT_RESTING` |
| `1` Unknown order | No such ClOrdID on this session (another member's orders are invisible), or symbol or side mismatch | `UNKNOWN_ORDER` |
| `3` Pending status | The order's acknowledgement has not been sent yet | `PENDING` |
| `6` Duplicate ClOrdID | The cancel request reuses a ClOrdID | `DUPLICATE_CLORDID` |
| `99` Other | Refused by the venue (overload, halt, shutdown) | `OVERLOADED`, `HALTED`, `STOPPED` |
| `99` Other | Parties that do not name a trader the session may act for (MB-009) | `UNKNOWN_TRADER`, `TRADER_NOT_ALLOWED`, `INVALID_PARTIES` |
| `99` Other | Replace only: the member's or the trader's message rate or order-to-trade ratio (OE-008, OE-009, OE-011), an instrument it is restricted from (RK-007), or its or its trader's credit limit (RK-008, RK-014), or a suspended session (RK-015); cancels are never refused this way | `THROTTLED`, `ORDER_TO_TRADE_LIMIT`, `RESTRICTED`, `CREDIT_LIMIT`, `SESSION_SUSPENDED` |
| `99` Other | Replace only: a hidden order that would no longer be large in scale (PW-003); the order is unchanged. Checked after the engine's phase and validation: a replace in the `CLOSED` phase gets `NOT_ALLOWED_IN_PHASE`, and invalid new values their own reason (last row) | `NOT_LARGE_IN_SCALE` |
| `99` Other | Replace only: invalid new values, or refused by the engine (OT-005); the order is unchanged | `QUANTITY_NOT_ABOVE_FILLED`, `FRACTIONAL_QUANTITY`, `OFF_TICK_PRICE`, `ONLY_LIMIT_PRICE_AND_QUANTITY`, `QUANTITY_ABOVE_MAXIMUM`, `INVALID_PRICE`, `PRICE_ABOVE_MAXIMUM`, `POST_ONLY_WOULD_TRADE` |

A ClOrdID used by a refused cancel or replace request stays used. A cancel or replace whose journal
write fails is answered with an ExecutionReport `150=6 / 39=6` (Pending cancel) or `150=E / 39=E`
(Pending replace) and `Text=OUTCOME_UNKNOWN`, never with a reject.

An OrderStatusRequest on an unknown ClOrdID is answered with `150=I`, `39=8`, `103=5` (Unknown order);
on an order still awaiting its acknowledgement with `39=A`.

## Unknown outcomes

If the venue cannot journal a command, its outcome is unknown (ADR-0003 §8). The member receives an
ExecutionReport `150=A / 39=A` with `Text=OUTCOME_UNKNOWN`, and must send an OrderStatusRequest once
the venue has recovered.

## Drop copy

Drop copy sessions are provisioned like member sessions (`lob.fix.drop-copy-sessions`) and carry no
orders. Every ExecutionReport sent to any member is copied to each drop copy session (DC-001), with:

| Tag | Field | Where | Value |
|---|---|---|---|
| 797 | CopyMsgIndicator | body | `Y` |
| 115 | OnBehalfOfCompID | header | the member the report was sent to |

The body is identical to the member's report. Any application message a drop copy session sends is
answered with a `BusinessMessageReject`, reason `6` (Not authorized) (DC-002).

Drop copy sessions are venue-wide: each receives every member's reports, not one member's. They are for the
operator and the clearing house only, and must never be provisioned for a member: they carry every member's orders,
including those hidden under the large-in-scale waiver (PW-001), from entry, through amendments and fills, to
cancellation, which no member may see of another (PW-006). A member's own risk systems read its own sessions'
reports instead.

## Current limitations

- Order ownership (which session owns which order) and ClOrdIDs are held in memory. After a venue restart,
  orders entered before it still rest and trade, and the journal knows their member, but their fills cannot
  be reported over FIX and their ClOrdIDs are forgotten.
- A Day order that expires is reported as `ExecType=C` (Expired), `OrdStatus=C`, `Text=DAY_EXPIRED`, when the
  venue sets the instrument to closed. There is no trading calendar: an operator closes the instrument (REST).
- A volatility interruption (a fill that would execute outside the band) is announced as a move to `340=4`
  with `Text=VOLATILITY_INTERRUPTION`; the affected order's remainder is cancelled with `Text=VOLATILITY_INTERRUPTION`, or rests, and later orders are
  collected as in any call phase.
- Trading phases ([trading phases](../rulebook/trading-phases.md)) are set by an operator over REST and
  announced over FIX with `TradingSessionStatus` (above). In a call phase the venue accepts
  limit GTC orders and stops, and rejects the rest with `OrdRejReason=2` (Exchange closed) and text
  `NOT_ALLOWED_IN_PHASE`; the same reason is given for every new order while the instrument is closed.
  Auction fills are reported as ordinary `ExecType=Trade` reports at the auction price.
- The operator's kill switch (REST) cancels all of a member's orders and suspends it, or a trader's orders and
  suspends that trader; each order is reported as `ExecType=4` with `Text=KILL_SWITCH`. A member's own mass cancel
  is `35=q` (above). The kill switch of a session (RK-015) logs it out and blocks it; a trader's session's also
  suspends its trader, but the member's own session's cancels nothing, since the venue cannot tell its orders from
  the member's REST orders. The block is held in memory: a venue restart lifts it.
- One session per trader, and per member for the member itself: two CompIDs for the same trader stop the venue
  from starting. The member's own session may enter orders for any of its traders (Executing trader), but a mass cancel
  from it cannot be limited to one of them.
- Cancel on disconnect (RK-016) is journaled as a mass cancel of the session's member and trader (`MASS_CANCEL` in the
  journal and on the feeds); only the FIX reports say `CANCEL_ON_DISCONNECT`. Its grace period is timed in memory: a
  session still in its grace period when the venue stops, or one that never logs on after a restart, cancels nothing.

## Members and limits

A member session acts for a **member**: the ID configured in `lob.members` for its CompID, or else a number
derived from the CompID. The ID is also the session's self-trade prevention group. The member's pre-trade
limits ([members and risk](../rulebook/members-and-risk.md)) apply to its orders: an order that breaks one is
rejected with `OrdRejReason=3` (Order exceeds limit) and `Text` naming the limit (`RISK_ORDER_QUANTITY`,
`RISK_ORDER_NOTIONAL`, `RISK_PRICE_COLLAR`, `RISK_OPEN_ORDERS`, `RISK_POSITION`); a suspended member's orders
are rejected with `OrdRejReason=99` and `Text=MEMBER_SUSPENDED`.

A session listed under a **trader** of its member (`lob.members[i].traders[j].fix-comp-ids`, also listed in
`lob.fix.members`) acts for that trader (MB-005, AC-016); a session listed under the member acts for the member
itself, trader `0`, unless an order names one of the member's traders in its Parties block (MB-009, see Executing
trader). A trader's orders are checked against the member's limits first, then against the trader's own
(RK-010), with the same `OrdRejReason` and `Text`; a suspended trader's orders are rejected with `OrdRejReason=99`
and `Text=TRADER_SUSPENDED`. A trader's session cancels and replaces only its own orders, and an order of another
session is unknown to it anyway (ClOrdIDs are per session). Restricted instruments stay the member's; the credit
limit and the throttles are the member's, shared by its traders, and a trader may also have its own (RK-014,
OE-011).
