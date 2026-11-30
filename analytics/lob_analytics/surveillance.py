"""Market-abuse indicators over the order records (docs/analytics.md, "Surveillance").

These are alerts for a person to review, the first stage of surveillance under MAR art. 16: each names the
member, the orders and the times that triggered it. None of them is a finding that abuse took place.
"""

from collections import defaultdict
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from statistics import median
from typing import Dict, List, Optional, Sequence, Set, Tuple

from .files import OrderRecord


@dataclass(frozen=True)
class Alert:
    kind: str                 # WASH_TRADE, SPOOFING, EXCESSIVE_CANCELLATION, MARKING_THE_CLOSE, MOMENTUM_IGNITION
    trade_date: str
    instrument: str
    member_id: int
    summary: str
    evidence: Dict[str, object] = field(default_factory=dict)


@dataclass(frozen=True)
class Thresholds:
    """What triggers an alert. The defaults are starting points for a venue to calibrate, not standards."""
    spoof_size_multiple: float = 5.0      # a large order: at least this many times the day's median order size
    spoof_window_seconds: float = 60.0    # entered and cancelled within this time
    spoof_max_filled_share: float = 0.1   # at most this share of it traded before the cancel
    cancel_min_orders: int = 50           # excessive cancellation needs at least this many orders in the day
    cancel_ratio: float = 0.9             # and at least this share of them cancelled by the member
    close_window_seconds: float = 300.0   # marking the close: the member's buying or selling this long before a close
    close_min_move_ticks: int = 5         # moved the last price at least this much since the window opened
    close_min_share: float = 0.5          # the member took at least this share of the lots traded in the window
    close_min_day_share: float = 0.5      # with at least this share of its own aggressive lots of the day that way
    ignition_window_seconds: float = 10.0  # momentum ignition: a burst of aggressive orders within this time
    ignition_min_orders: int = 3           # of at least this many orders of one member, one side
    ignition_min_move_ticks: int = 5       # moving the price at least this much in their direction
    ignition_reversal_seconds: float = 60.0  # then, within this time of the burst's end, the member trades back
    ignition_min_unwind_share: float = 0.5   # at least this share of the burst's lots, at a better average price


# Cancels the member asked for: one by one, or all at once (RK-006). The venue's are not the member's doing.
MEMBER_CANCELS = {"CLIENT_REQUEST", "MASS_CANCEL"}


def _date(r: OrderRecord) -> str:
    return r.timestamp.astimezone(timezone.utc).date().isoformat()


def _opposite(side: str) -> str:
    return "SELL" if side == "BUY" else "BUY"


def wash_trades(records: Sequence[OrderRecord]) -> List[Alert]:
    """Trades whose buyer and seller are the same member, per day, instrument and member."""
    found: Dict[Tuple[str, str, int], List[OrderRecord]] = defaultdict(list)
    for r in records:
        if r.record == "TRADE" and r.member_id == r.counterparty:
            found[(_date(r), r.instrument, r.member_id)].append(r)
    alerts = []
    for (date, instrument, member), trades in sorted(found.items()):
        lots = sum(int(t.quantity) for t in trades)
        alerts.append(Alert("WASH_TRADE", date, instrument, member,
                            f"{len(trades)} trade(s) with itself, {lots} lots",
                            {"trades": len(trades), "quantity": lots,
                             "orders": sorted({int(t.order_id) for t in trades}
                                              | {int(t.counterparty_order_id) for t in trades
                                                 if t.counterparty_order_id})}))
    return alerts


def spoofing(records: Sequence[OrderRecord], thresholds: Thresholds = Thresholds()) -> List[Alert]:
    """A large order cancelled unfilled soon after entry, while its member traded on the other side."""
    orders: Dict[Tuple[str, int], OrderRecord] = {}                 # (instrument, order ID) -> NEW_ORDER
    filled: Dict[Tuple[str, int], int] = defaultdict(int)
    sizes: Dict[Tuple[str, str], List[int]] = defaultdict(list)    # (date, instrument) -> order sizes
    member_trades: Dict[Tuple[str, int], List[Tuple[object, str, int]]] = defaultdict(list)
    for r in records:
        if r.record == "NEW_ORDER" and r.order_id:
            orders[(r.instrument, int(r.order_id))] = r
            sizes[(_date(r), r.instrument)].append(int(r.quantity))
        elif r.record == "TRADE":
            lots = int(r.quantity)
            filled[(r.instrument, int(r.order_id))] += lots
            if r.counterparty_order_id:
                filled[(r.instrument, int(r.counterparty_order_id))] += lots
            member_trades[(r.instrument, r.member_id)].append((r.timestamp, r.side, lots))          # the taker
            member_trades[(r.instrument, r.counterparty)].append((r.timestamp, _opposite(r.side), lots))  # maker
    medians = {key: median(values) for key, values in sizes.items()}
    alerts = []
    for r in records:
        if r.record != "ORDER_CANCELLED" or r.detail not in MEMBER_CANCELS or not r.order_id:
            continue
        entry = orders.get((r.instrument, int(r.order_id)))
        if entry is None or entry.member_id != r.member_id:
            continue
        size = int(entry.quantity)
        day_median = medians[(_date(entry), entry.instrument)]
        held = (r.timestamp - entry.timestamp).total_seconds()
        traded = filled[(r.instrument, int(r.order_id))]
        if (size < thresholds.spoof_size_multiple * day_median or held > thresholds.spoof_window_seconds
                or traded > thresholds.spoof_max_filled_share * size):
            continue
        other_side = [(t, lots) for t, side, lots in member_trades[(r.instrument, r.member_id)]
                      if side == _opposite(entry.side) and entry.timestamp <= t <= r.timestamp]
        if not other_side:
            continue
        lots = sum(q for _, q in other_side)
        alerts.append(Alert("SPOOFING", _date(entry), entry.instrument, entry.member_id,
                            f"{entry.side} {size} lots (x{size / day_median:.1f} the median) cancelled after "
                            f"{held:.1f} s, {lots} lots traded on the other side meanwhile",
                            {"order_id": int(entry.order_id), "side": entry.side, "quantity": size,
                             "price_ticks": entry.price_ticks, "entered": entry.timestamp.isoformat(),
                             "cancelled": r.timestamp.isoformat(), "filled_before_cancel": traded,
                             "other_side_trades": len(other_side), "other_side_quantity": lots}))
    return sorted(alerts, key=lambda a: (a.trade_date, a.instrument, a.member_id, a.evidence["order_id"]))


def excessive_cancellation(records: Sequence[OrderRecord], thresholds: Thresholds = Thresholds()) -> List[Alert]:
    """Members who cancel nearly every order they enter, per day and instrument."""
    entered: Dict[Tuple[str, str, int], int] = defaultdict(int)
    cancelled: Dict[Tuple[str, str, int], int] = defaultdict(int)
    owners: Dict[Tuple[str, str], int] = {}                       # (instrument, order ID) -> member who entered it
    for r in records:
        key = (_date(r), r.instrument, r.member_id)
        if r.record == "NEW_ORDER":
            entered[key] += 1
            if r.order_id:
                owners[(r.instrument, r.order_id)] = r.member_id
        elif (r.record == "ORDER_CANCELLED" and r.detail in MEMBER_CANCELS
              and owners.get((r.instrument, r.order_id)) == r.member_id):    # not the operator's mass cancel
            cancelled[key] += 1
    alerts = []
    for key in sorted(entered):
        n, c = entered[key], cancelled[key]
        if n >= thresholds.cancel_min_orders and c >= thresholds.cancel_ratio * n:
            date, instrument, member = key
            alerts.append(Alert("EXCESSIVE_CANCELLATION", date, instrument, member,
                                f"{c} of {n} orders cancelled ({c / n:.0%})", {"orders": n, "cancelled": c}))
    return alerts


def _trades(records: Sequence[OrderRecord]) -> Dict[Tuple[str, str], List[OrderRecord]]:
    """The TRADE records per (date, instrument), in journal order."""
    trades: Dict[Tuple[str, str], List[OrderRecord]] = defaultdict(list)
    for r in records:
        if r.record == "TRADE":
            trades[(_date(r), r.instrument)].append(r)
    return trades


def _uncrosses(records: Sequence[OrderRecord]) -> Set[int]:
    """The id() of every trade of an uncross: after an AUCTION_PRICE, before the next PHASE_CHANGED of its instrument
    (PT-003). Their aggressor side is a convention (AU-002), not someone's aggression."""
    auction: Set[str] = set()
    found: Set[int] = set()
    for r in records:
        if r.record == "AUCTION_PRICE":
            auction.add(r.instrument)
        elif r.record == "PHASE_CHANGED":
            auction.discard(r.instrument)
        elif r.record == "TRADE" and r.instrument in auction:
            found.add(id(r))
    return found


def _aggressive(r: OrderRecord, member: int, side: str, uncross: Set[int]) -> bool:
    """A trade the member's order took on this side on arrival: not in an uncross, not with itself."""
    return r.member_id == member and r.side == side and r.counterparty != member and id(r) not in uncross


def _closes(records: Sequence[OrderRecord], trades: Dict[Tuple[str, str], List[OrderRecord]],
            uncross: Set[int]) -> Dict[Tuple[str, str], List[Tuple[datetime, str]]]:
    """The closes of each (date, instrument): every end of continuous trading (a PHASE_CHANGED out of CONTINUOUS) that
    continuous trading does not resume after the same day, so not an interruption such as a volatility call; and the
    time of the day's last continuous trade if continuous trading did not end at or after it."""
    ends: Dict[Tuple[str, str], List[Tuple[datetime, str]]] = defaultdict(list)
    for r in records:
        if r.record != "PHASE_CHANGED":
            continue
        key = (_date(r), r.instrument)
        if r.detail.startswith("CONTINUOUS to "):
            ends[key].append((r.timestamp, r.detail))
        elif r.detail.endswith(" to CONTINUOUS"):
            ends[key].clear()                                   # an interruption: continuous trading resumed
    closes: Dict[Tuple[str, str], List[Tuple[datetime, str]]] = defaultdict(list, ends)
    for key, day in trades.items():
        continuous = [r for r in day if id(r) not in uncross]
        if continuous and not any(t >= continuous[-1].timestamp for t, _ in closes[key]):
            closes[key].append((continuous[-1].timestamp, "end of day"))
    return closes


def _taker_side(r: OrderRecord, member: int) -> Optional[str]:
    """The side the member traded in this trade as taker or maker, or None; a trade with itself counts for neither."""
    if r.member_id == r.counterparty:
        return None
    if r.member_id == member:
        return r.side
    return _opposite(r.side) if r.counterparty == member else None


def marking_the_close(records: Sequence[OrderRecord], thresholds: Thresholds = Thresholds()) -> List[Alert]:
    """A member's aggressive trades in the last minutes before a close that moved the last price their way, when they
    are most of what traded then and most of the member's aggressive trading of the day that way (MAR art. 12(2)(b))."""
    t = thresholds
    trades = _trades(records)
    uncross = _uncrosses(records)
    alerts = []
    for key, closes in sorted(_closes(records, trades, uncross).items()):
        day = [r for r in trades.get(key, []) if id(r) not in uncross]     # the continuous trades
        for close, what in closes:
            opens = close - timedelta(seconds=t.close_window_seconds)
            before = [r for r in day if r.timestamp < opens]
            window = [r for r in day if opens <= r.timestamp <= close]
            if not before or not window:
                continue
            start, end = int(before[-1].price_ticks), int(window[-1].price_ticks)
            move = end - start
            if abs(move) < t.close_min_move_ticks:
                continue
            side = "BUY" if move > 0 else "SELL"
            traded = sum(int(r.quantity) for r in window)
            for member in sorted({r.member_id for r in window}):
                mine = [r for r in window if _aggressive(r, member, side, uncross)]
                lots = sum(int(r.quantity) for r in mine)
                day_lots = sum(int(r.quantity) for r in day if _aggressive(r, member, side, uncross))
                if not mine or lots < t.close_min_share * traded or lots < t.close_min_day_share * day_lots:
                    continue
                alerts.append(Alert("MARKING_THE_CLOSE", key[0], key[1], member,
                                    f"{side} {lots} of {traded} lots in the {t.close_window_seconds:g} s before the "
                                    f"close ({what}), last price {start} to {end} ticks ({move:+d})",
                                    {"close": close.isoformat(), "close_kind": what, "side": side,
                                     "price_before_ticks": start, "close_price_ticks": end, "move_ticks": move,
                                     "member_quantity": lots, "window_quantity": traded,
                                     "day_aggressive_quantity": day_lots, "trades": len(mine),
                                     "sets_the_close": any(r is window[-1] for r in mine),
                                     "orders": sorted({int(r.order_id) for r in mine}),
                                     "traders": sorted({r.trader_id for r in mine})}))
    return alerts


def momentum_ignition(records: Sequence[OrderRecord], thresholds: Thresholds = Thresholds()) -> List[Alert]:
    """A burst of a member's aggressive orders on one side that moved the price their way, followed soon by the member
    trading the other way at a better average price: the move it started, sold into (MAR art. 12(2)(c))."""
    t = thresholds
    uncross = _uncrosses(records)
    alerts = []
    for _, day in sorted(_trades(records).items()):
        for member in sorted({r.member_id for r in day}):
            for side in ("BUY", "SELL"):
                aggressive = [i for i, r in enumerate(day) if _aggressive(r, member, side, uncross)]
                start = 0
                while start < len(aggressive):
                    burst = _burst(day, member, side, aggressive[start:], t)
                    alert = None
                    if aggressive[start] > 0:
                        for end in range(len(burst), 0, -1):        # the longest prefix that meets every threshold
                            alert = _ignition(day, member, side, burst[:end], t)
                            if alert is not None:
                                break
                    if alert is None:
                        start += 1
                        continue
                    alerts.append(alert)
                    start += len(burst)
    return sorted(alerts, key=lambda a: (a.trade_date, a.instrument, a.member_id, a.evidence["burst_start"]))


def _burst(day: List[OrderRecord], member: int, side: str, aggressive: List[int], t: Thresholds) -> List[int]:
    """The candidate burst from the first of these aggressive trades: those within the window of it, up to the member's
    first trade the other way (as taker or maker), where it started trading back."""
    first = day[aggressive[0]]
    burst = []
    for i in aggressive:
        if (day[i].timestamp - first.timestamp).total_seconds() > t.ignition_window_seconds:
            break
        if burst and any(_taker_side(r, member) == _opposite(side) for r in day[burst[-1] + 1:i]):
            break
        burst.append(i)
    return burst


def _ignition(day: List[OrderRecord], member: int, side: str, burst: List[int], t: Thresholds) -> Optional[Alert]:
    """The alert of a burst (indices into the day's trades, the first not the day's first trade), or None."""
    orders = sorted({int(day[i].order_id) for i in burst})
    if len(orders) < t.ignition_min_orders:
        return None
    before, end = int(day[burst[0] - 1].price_ticks), int(day[burst[-1]].price_ticks)
    move = (end - before) * (1 if side == "BUY" else -1)
    if move < t.ignition_min_move_ticks:
        return None
    started, ended = day[burst[0]].timestamp, day[burst[-1]].timestamp
    unwind = [r for r in day[burst[-1] + 1:]
              if (r.timestamp - ended).total_seconds() <= t.ignition_reversal_seconds
              and _taker_side(r, member) == _opposite(side)]
    lots = sum(int(day[i].quantity) for i in burst)
    back = sum(int(r.quantity) for r in unwind)
    if not unwind or back < t.ignition_min_unwind_share * lots:
        return None
    paid = sum(int(day[i].quantity) * int(day[i].price_ticks) for i in burst) / lots
    got = sum(int(r.quantity) * int(r.price_ticks) for r in unwind) / back
    if (got - paid) * (1 if side == "BUY" else -1) <= 0:
        return None
    return Alert("MOMENTUM_IGNITION", _date(day[burst[0]]), day[burst[0]].instrument, member,
                 f"{len(orders)} aggressive {side} orders in {(ended - started).total_seconds():.1f} s moved the price "
                 f"{move} ticks, then {back} of {lots} lots traded back within "
                 f"{(unwind[-1].timestamp - ended).total_seconds():.1f} s",
                 {"side": side, "burst_start": started.isoformat(), "burst_end": ended.isoformat(),
                  "orders": orders, "burst_quantity": lots, "price_before_ticks": before, "price_after_ticks": end,
                  "move_ticks": move, "burst_average_ticks": round(paid, 4), "unwind_trades": len(unwind),
                  "unwind_quantity": back, "unwind_average_ticks": round(got, 4),
                  "unwind_end": unwind[-1].timestamp.isoformat(),
                  "traders": sorted({day[i].trader_id for i in burst})})


def alerts(records: Sequence[OrderRecord], thresholds: Optional[Thresholds] = None) -> List[Alert]:
    """Every alert: wash trades, spoofing, excessive cancellation, marking the close, momentum ignition, in that order."""
    t = thresholds or Thresholds()
    return (wash_trades(records) + spoofing(records, t) + excessive_cancellation(records, t)
            + marking_the_close(records, t) + momentum_ignition(records, t))
