# Rulebook: members and pre-trade risk

Every order is entered on behalf of a **member** (a trading firm), and a venue must stop a member's
orders before they can do harm: MiFID II RTS 6 requires pre-trade limits and a kill switch, and the US
market access rule (SEC 15c3-5) requires the same of brokers. This chapter adds members and their limits
to [continuous trading](continuous-trading.md). Every rule ID is cited by tests through `@Rulebook("MB-xxx")`
or `@Rulebook("RK-xxx")`. Design: [ADR-0015](../adr/0015-members-and-risk.md).

Terms used below:
- **Member ID**: a non-negative number. `0` is the operator: it has no limits, cannot be suspended, and is
  who a command is processed for when none is named.
- **Net position**: for a member, the lots it bought minus the lots it sold in this instrument.
- **Open orders**: a member's resting orders and parked stop orders.
- **Trader ID**: a non-negative number naming a trader (a desk or a person) within a member. `0` is the member
  itself.

## Members

**MB-001: Commands are for a member.** `process(command, member)` processes a command on behalf of a
member; `process(command)` is `process(command, 0)`. A negative member ID is not accepted (the call
throws). Nothing else about a command changes.

**MB-002: Attribution.** A resting order and a parked stop order keep the member that entered them, through
replaces and releases. `TradeExecuted` carries `takerMemberId` and `makerMemberId`.

**MB-003: Ownership of cancels and replaces.** A cancel or a replace made by a member other than `0` of an
order that belongs to another member is refused as if the order did not exist (`UNKNOWN_ORDER`), so a
member cannot learn that another's order exists. Member `0` may cancel and replace any order.

**MB-004: State.** Members' limits, suspensions and net positions are part of the engine's state; a
snapshot restores them (RS-010).

## Limits

**RK-001: Limits.** A member has limits, set by the `SetMemberLimits(member, limits)` command, which emits
`MemberLimitsChanged(member, limits)`. The limits are, each with `0` meaning "none":

| Limit | Meaning |
|---|---|
| `maxOrderQuantity` | largest quantity of one order, in lots |
| `maxOrderNotional` | largest price × quantity of one order, in ticks × lots |
| `priceCollarBps` | largest distance of a limit price from the last trade price, in basis points |
| `maxOpenOrders` | most open orders at once |
| `maxNetPosition` | largest long or short position, counting open orders as if filled |

A negative limit, or member `0`, is refused with `MemberCommandRejected(member, INVALID_MEMBER_LIMITS)`
and changes nothing. A new member starts with no limits.

**RK-002: Checks.** After the checks of CT-007, CT-009, TK-002, OT-004, IC-001, ST-002, SP-001 and TP-004/TP-005,
and in this order, a new order of a member other than `0` is rejected (and a replace refused) with:

| Reason | When |
|---|---|
| `MEMBER_SUSPENDED` | the member is suspended (RK-004) |
| `RISK_ORDER_QUANTITY` | the quantity exceeds `maxOrderQuantity` |
| `RISK_ORDER_NOTIONAL` | price × quantity exceeds `maxOrderNotional`; the price is the limit price, the stop price of a stop order without a limit, and the last trade price for a MARKET order (no check before the first trade) |
| `RISK_PRICE_COLLAR` | a limit price, or the limit price of a stop-limit order, is more than `priceCollarBps` from the last trade price (no check before the first trade) |
| `RISK_OPEN_ORDERS` | the member already has `maxOpenOrders` open orders (a replace is not a new open order) |
| `RISK_POSITION` | a buy would take `net position + open buy quantity + quantity` above `maxNetPosition`, a sell `−net position + open sell quantity + quantity` (a replace counts its new quantity instead of the order's remaining one) |

A rejected order consumes an order ID as any rejection (CT-010).

**RK-003: Position.** On every trade the engine adds the quantity to the net position of the buyer and
subtracts it from the seller's, in an auction as in continuous trading. A trade between two orders of one
member changes nothing (the position is net), although SP-001 normally prevents it.

## Kill switch

**RK-004: Suspension.** `SuspendMember(member)` suspends the member and cancels all its open orders: it emits
`MemberSuspended(member, cancelledOrders)`, then an `OrderCancelled` with reason `KILL_SWITCH` for each of its
resting orders and parked stops, in order of order ID. While suspended, its new orders and replaces are
rejected (`MEMBER_SUSPENDED`); cancels are accepted. Suspending member `0`, or a member that is already
suspended, is refused with `MemberCommandRejected(member, INVALID_MEMBER)`.

**RK-005: Resuming.** `ResumeMember(member)` ends the suspension: `MemberResumed(member)`. Resuming a member
that is not suspended is refused with `INVALID_MEMBER`. Cancelled orders do not come back.

## Mass cancel

**RK-006: Mass cancel.** `MassCancel(side)`, processed for a member, cancels all the member's open orders in the
instrument, its resting orders and parked stops, on one side or on both when no side is given. It emits
`MassCancelled(member, side, cancelledOrders)`, then an `OrderCancelled` with reason `MASS_CANCEL` for each order,
in order of order ID. It is accepted in every phase and while the member is suspended, since it only removes
orders, and with no open orders (`cancelledOrders` is `0`). For member `0`, the operator, it cancels every
member's open orders on that side. It changes nothing else: the member is not suspended (RK-004) and may enter
orders again at once. Required by RTS 6 art. 12 as a member's own kill functionality.

**RK-007: Restricted instruments.** A configured member may be restricted from some instruments
(`lob.members[i].restricted-instruments`, symbols of listed instruments, or the venue does not start). Its new
orders, stop orders and replaces in them are refused with `RESTRICTED` before they reach the instrument, so they
are neither journaled nor counted by the throttles; its cancels and mass cancels are accepted, so that it can
always take out what it has in the market. Unlike a suspension (RK-004), the restriction is the venue's standing
configuration, not an operator's action: it leaves the member's open orders in place, and lifting it is a change of
configuration and a restart.

**RK-008: Credit limit.** A configured member may have a credit limit across the venue
(`lob.members[i].credit-limit`, in the venue's currency; `0` or left out, none). What the member has at stake is,
summed over every instrument: each open order at its price times its open quantity, each parked stop at the higher
of its limit and stop prices times its quantity, both sides counted, and its net position, bought or sold, at the
instrument's last trade price. A new order, stop order or replace is refused with `CREDIT_LIMIT` before it reaches
the instrument, so it is neither journaled nor counted by the throttles, if what it could add, at the instrument's
prices when it is checked, would take the member over its limit:
- a buy limit order counts at its price, since it trades at that price or lower;
- a sell limit order, and a replace, count at their price or the best bid, whichever is higher, since a sell trades
  at the bids and its position then counts at the trade price;
- a stop order counts at the higher of its limit and stop prices;
- a market order counts at the best opposite price or the last trade price, whichever is higher, or before either
  at the instrument's maximum price.

The best bid and the best ask are those the market sees: orders hidden under the large-in-scale waiver are left out
(PW-006), so that whether an order is refused never tells a member that a hidden order rests at a better price.

Cancels and mass cancels are never refused.

Each instrument reports, on its own thread after every command, what each limited member has at stake there; an
order sets aside what it could add when it is checked, and gives it back once its instrument has reported its
outcome. Orders sent to several instruments at once are therefore checked against each other; at worst one is
refused that would have fitted a moment later, because the order it replaces, or the order just filled, still
counts until its instrument reports. An order whose outcome is unknown (its instrument halted on a failed write,
OE-006) keeps what it set aside until the venue restarts.

The check is an entry limit at the prices of the moment, not a margin system. A member can go over its limit, after
which only orders that fit again are accepted, when prices move after the check:
- a market order sweeping past the best price;
- a stop released at worse prices than its own;
- a call auction uncrossing at a price no order named;
- a sell, market or limit, or a replace, trading with a hidden bid above the displayed best bid at which it was
  reckoned, its position then counting at that higher trade price;
- any trade, the member's own included, moving the last trade price at which its position counts.

Nothing already in the market is cancelled. Buys and sells count alike, including an order that would close a
position. A replace counts its new price and quantity in full until its instrument reports; a member at its limit
reduces an order by cancelling it.

A member's traders share its credit limit: what each of them has at stake counts as the member's. A trader may
also have a limit of its own (RK-014).

## Traders

**MB-005: Traders.** A member may have traders, each a positive trader ID unique within the member.
`process(command, member, trader)` processes a command on behalf of a trader of a member; `process(command, member)`
is `process(command, member, 0)`, and trader `0` is the member itself. A negative trader ID, or a trader other than
`0` for member `0`, is not accepted (the call throws). Everything that applies to a member applies to all its traders:
its limits and checks (RK-002), its suspension (RK-004), its position (RK-003), its restricted instruments (RK-007),
its credit limit (RK-008) and its throttles (OE-008 to OE-010), which its traders share; a trader may also
have a credit limit (RK-014) and throttles (OE-011) of its own.

**MB-006: Attribution to traders.** A resting order and a parked stop order keep the trader that entered them,
through replaces and releases. `TradeExecuted` carries `takerTraderId` and `makerTraderId`, and `MassCancelled` the
trader it was processed for.

**MB-007: Ownership between traders.** A cancel or a replace made by a trader other than `0` of an order that
belongs to another trader, of its member or not, is refused as if the order did not exist (`UNKNOWN_ORDER`).
Trader `0` may cancel and replace all its member's orders, and member `0` any order (MB-003).

**MB-008: Trader state.** Traders' limits, suspensions and net positions are part of the engine's state; a snapshot
restores them (RS-010), listed by member then trader ID, and lists only traders that have one of them.

**MB-009: Trader per order on a member's session.** A member's own FIX session, trader `0`, may name the trader an
order is for in its Parties block (`453`), with one party of role `452=12` (executing trader), source `447=D`
(proprietary) and the trader ID as `448`. The trader must be configured under the session's member
(`lob.members[i].traders`), with or without a session of its own. A NewOrderSingle naming it is processed for that
trader (MB-005): checked against the trader's limits and suspension (RK-010), its throttles (OE-011) and its credit limit
(RK-014), attributed to it (MB-006) and recorded with it. An OrderCancelRequest or OrderCancelReplaceRequest naming it is
processed for that trader and reaches only that trader's orders (MB-007): another's is refused as unknown. A request
naming no trader acts for the member itself, as before. Every execution report of an order that named a trader repeats
its Parties block, its refusals included. Refused before the instrument, and so neither journaled nor counted by the
throttles, with:

| Text | When |
|---|---|
| `UNKNOWN_TRADER` | from a member's own session, a trader ID that is not a positive number naming a configured trader of its member |
| `TRADER_NOT_ALLOWED` | from a trader's session, a trader other than its own; naming its own changes nothing but the echo |
| `INVALID_PARTIES` | more than one party of role `12`, or one whose source is not `D` |

Parties of other roles are ignored. An OrderMassCancelRequest has no Parties block in FIX 4.4: from a member's own
session it cancels all the member's orders (RK-006), those it entered for its traders included.

**RK-009: Trader limits.** A trader other than `0` has its own limits, set by the
`SetTraderLimits(member, trader, limits)` command, which emits `TraderLimitsChanged(member, trader, limits)`. They are
the five limits of RK-001, each with `0` meaning "none", reckoned over the trader's own open orders and net position
(RK-011). A negative limit, member `0` or trader `0` is refused with
`TraderCommandRejected(member, trader, INVALID_TRADER_LIMITS)` and changes nothing. A new trader starts with no limits.
A trader's limits only narrow its member's: they never let through an order its member's limits refuse.

**RK-010: Trader checks.** After the checks of RK-002 for its member have passed, a new order of a trader other than
`0` is rejected (and a replace refused) with `TRADER_SUSPENDED` if the trader is suspended (RK-012), then with the
reasons of RK-002, in the order of RK-002, against the trader's limits, its open orders and its net position. So
`MEMBER_SUSPENDED` and the member's limits come first. New orders of trader `0`, the member itself, are checked against
the member's limits only. A replace is checked against the trader of the order it changes, whoever sends it: a
replace by trader `0` of an order of a trader other than `0` is checked against the member's limits, then refused
with `TRADER_SUSPENDED` if that trader is suspended and with the reasons of RK-002 against that trader's limits, open
orders and net position. A replace by member `0`, the operator, is not checked.

**RK-011: Trader position.** On every trade the engine also adds the quantity to the net position of the buyer's
trader and subtracts it from the seller's, for traders other than `0`. A trader's net position is used only for its
own limits. A trade between two traders of one member moves both traders' positions and not the member's (RK-003).

**RK-012: Trader kill switch.** `SuspendTrader(member, trader)` suspends the trader and cancels all its open
orders: it emits `TraderSuspended(member, trader, cancelledOrders)`, then an `OrderCancelled` with reason
`KILL_SWITCH` for each of its resting orders and parked stops, in order of order ID. The member's other traders and
the member itself are not affected. While suspended, the trader's new orders and the replaces of its orders, by
itself or by trader `0`, are rejected (`TRADER_SUSPENDED`); cancels of its orders and its mass cancels are accepted.
`ResumeTrader(member, trader)` ends the suspension:
`TraderResumed(member, trader)`. Suspending member `0`, trader `0` or a trader that is already suspended, or resuming
one that is not suspended, is refused with `TraderCommandRejected(member, trader, INVALID_TRADER)`. Suspending the
member (RK-004) cancels and blocks all its traders' orders too; resuming the member does not resume a suspended
trader.

**RK-013: Trader mass cancel.** `MassCancel(side)` processed for a trader other than `0` cancels only that trader's
open orders (RK-006), and `MassCancelled` names the trader. Processed for trader `0`, it cancels all the member's.

**RK-014: Trader credit limit.** A configured trader may have a credit limit of its own across the venue
(`lob.members[i].traders[j].credit-limit`, in the venue's currency; `0` or left out, none), checked in addition to its
member's (RK-008): first the member's, then the trader's, a new order, stop order or replace refused with `CREDIT_LIMIT`
before it reaches the instrument if it would take either over. What the trader has at stake is reckoned as RK-008
reckons the member's, over its own open orders and parked stops and its own net position (RK-011) at each instrument's
last trade price, and what an order could add at the same prices. An order sets aside what it could add against both
limits or neither, and gives both back once its instrument has reported. A trader's limit only narrows its member's,
which still counts every trader's orders, and a member without a limit of its own may have limited traders. Trader `0`,
the member itself, has only the member's limit. A replace by trader `0` of a limited trader's order (MB-007) is checked
against both: the member's limit before the instrument, the trader's on the instrument, which alone knows the order's
trader, before the replace is journaled; refused with `CREDIT_LIMIT` if it would take the trader over, it is not
journaled and counts as no message (OE-008, OE-009). Everything else in RK-008 holds for the trader's limit too: an
entry limit at the prices of the moment, cancels never refused, nothing cancelled when prices move.

## Sessions

**RK-015: Session kill switch.** The operator may suspend a member's FIX session (`PUT
/api/v1/fix/sessions/{compId}/suspension`): the session is logged out at once with `Text=SESSION_SUSPENDED`, or as soon
as a Logon in progress completes, its Logon is rejected, and any new order or replace received once the suspension has
taken effect, before the session is logged out, is refused with `SESSION_SUSPENDED` before it reaches an instrument; its
cancels and mass cancels are still processed. An order or replace the gateway was already submitting when the suspension
took effect is not held back: a trader's session's reaches its instrument before the trader's suspension, which cancels
it, or after, which refuses it; the member's own session's may still be accepted after the request returns. The venue's
journal records who entered an order, member and trader, not through which session, and each trader has at most one
session of its own (ADR-0027 §6), so what is cancelled is what that session's principal, member and trader, owns:
- the session of a trader other than `0` also suspends that trader in every instrument (RK-012): all its open orders,
  entered over FIX or REST, are cancelled with `KILL_SWITCH`, and its new orders over REST are refused with
  `TRADER_SUSPENDED` too. The orders its member's own session entered for it (MB-009) are its own: they are cancelled,
  and new ones naming it are refused with `TRADER_SUSPENDED`;
- the member's own session, trader `0`, cancels nothing: its orders cannot be told apart from those the member itself
  enters over REST. The operator cancels them with the member's mass cancel (RK-006) or its kill switch (RK-004).

Resuming (`DELETE`) resumes the trader of a trader's session in every instrument, then lets the session log on
again. The block of the session itself is kept in memory: a restart of the venue lifts it, while a trader's suspension
is journaled and stays (RK-012). A session suspended with its trader may be logged on again only through this
endpoint; resuming the trader alone (RK-012) does not unblock its session.

**RK-016: Cancel on disconnect.** A member's FIX session may be configured to cancel on disconnect
(`lob.fix.cancel-on-disconnect.<CompID>`, with a `scope` and a `grace` period, `5s` by default; a session left out keeps
its orders when it disconnects, as before). When such a session, once logged on, is disconnected and has not logged on
again when its grace period ends, the venue cancels its
party's open orders, resting orders and parked stops, on both sides, in every instrument: a mass cancel (RK-006) for
the session's member and trader, journaled as any, its orders cancelled with `MASS_CANCEL` and reported over FIX with
`Text=CANCEL_ON_DISCONNECT`. A grace period of `0s` cancels at once. A Logon within the grace period cancels nothing; a
later disconnection starts a grace period anew. The scope names what is cancelled and must be what the session acts for,
or the venue does not start:
- `TRADER`, for a trader's session: its trader's orders (RK-013), entered over FIX or REST, and nothing of the member's
  other traders or of the member itself;
- `MEMBER`, for a member's own session, trader `0`: all the member's orders, its traders' and those entered over REST
  included (RK-006), since the venue cannot tell the orders of the member's own session from the member's others
  (RK-015).

The member is neither suspended nor blocked and may enter orders again as soon as it logs on. Two logouts cancel
nothing: the session's kill switch (RK-015), which cancels what RK-015 says, even if the session is resumed before its
logout completes, and the venue stopping, since orders outlive a restart; a grace period running when the venue stops is
dropped, and a session that does not log on after a restart cancels nothing. Any other logout is a disconnection: the
session's own Logout, a dropped connection, a heartbeat timeout, and a Logout the venue sends for a session-level fault
of the counterparty, such as a sequence number too low or an unanswered test request. An instrument that refuses the mass cancel (a halt, a full queue) keeps the orders there.
