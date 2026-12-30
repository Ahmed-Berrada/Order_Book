# Market analytics

`analytics/` is a Python package (standard library only, Python 3.11+) that reads the venue's post-trade
files and reports how the market behaved: activity and prices per day, the venue's fee revenue, trade sizes,
volatility, price impact, and each member's order-to-trade ratio. It is a reader of the files the Java
tools write, nothing more: it never sees the engine or the journals.

| Input | Written by | Needed for |
|---|---|---|
| Trade file | `lob-post-trade trades` ([format](interfaces/trade-file.md)) | Everything but the order-to-trade ratio |
| Order records | `lob-records` ([format](compliance/order-records.md)) | The order-to-trade ratio |

```bash
cd analytics
python3 -m lob_analytics --trades AAPL-trades.csv --records AAPL-records.csv            # Markdown
python3 -m lob_analytics --trades AAPL-trades.csv --bucket 300 --json                   # JSON, 5 minute buckets
python3 -m unittest discover -s tests -t .                                               # the tests
```

Exit codes: `0` success, `1` a file is missing or not in the venue's format, `2` usage error. A test reads the
column lists from the Java sources, so the two sides of each format cannot drift apart.

## Definitions

All figures are per instrument and trade date (the UTC date of PT-005). A **trade** is one trade, counted
once, not one line of the trade file (which has a line per side).

| Metric | Definition |
|---|---|
| Trades, volume, notional | Count, total quantity and total notional of the day's trades |
| VWAP | Notional / volume, to 4 decimal places |
| Open, high, low, close | Prices of the first trade, the highest, the lowest and the last |
| Auction share | Volume traded in uncrosses / volume (PT-003) |
| Fees, rebates, net revenue | Sum of the positive fees, sum of the negative ones, and their total: what the venue keeps |
| Trade size percentiles | Nearest-rank p50, p90, p99 and maximum of trade quantity |
| Buckets | The day is cut into fixed intervals (`--bucket`, 60 s by default) from the epoch; only intervals with a trade count. Each has its last trade price and its **net taker volume**: lots bought by takers minus lots sold by takers. Auction trades have no aggressor and add nothing |
| Realized volatility | Sample standard deviation of the log returns between consecutive traded buckets, per bucket (not annualised). Needs at least two returns |
| Price impact | Least-squares slope of each bucket's price change (from the previous traded bucket) on its net taker volume, with R² (Kyle's lambda, a standard measure of how much a lot of aggressive buying moves the price). Needs at least three observations and some variation in volume |
| Order-to-trade ratio | Per UTC date of the records: messages a member sent (new orders, replaces and its own cancels, including those the venue refused; a mass cancel is one message) / trades it took part in, as buyer or seller. A trade between two orders of the same member counts once. Cancels by the venue (expiry, kill switch, IOC remainders) and the operator's commands about a member (limits, suspension, even when refused) are not the member's messages |

The order-to-trade ratio is the measure of MiFID II RTS 9. The venue also limits it as orders arrive (OE-009,
[ADR-0021](adr/0021-ingress-throttles.md)); this report measures it after the fact, from the records, which is what
surveillance does with it.

## Surveillance

`--alerts` (with `--records`) adds market-abuse indicators, the first stage of the surveillance MAR art. 16 asks
of a venue: alerts a person reviews, each with the evidence that raised it. An alert is not a finding that abuse
took place. The thresholds are starting points for a venue to calibrate (`surveillance.Thresholds`), not
standards.

| Alert | Raised when | Evidence |
|---|---|---|
| `WASH_TRADE` | A trade has the same member as buyer and seller (per day, instrument and member). FIX members' orders cannot meet their own (self-trade prevention, SP-001); a REST order has no group, so this catches what prevention does not | Trades, lots, the orders involved |
| `SPOOFING` | A member's order is large (at least 5 times the day's median order size in the instrument). The member cancels it within 60 s of entering it, with at most 10% of it traded, and meanwhile the member traded on the other side, as taker or maker. This is the pattern of spoofing and layering: size shown to move the price, never meant to trade | The order, its side, size and price, entry and cancel times, the trades on the other side |
| `EXCESSIVE_CANCELLATION` | A member cancels at least 90% of the orders it entered in the day, with at least 50 orders | Orders and cancels |
| `MARKING_THE_CLOSE` | In the 300 s before a close, the last price moved at least 5 ticks from the last price before them, and a member's aggressive trades that way (as taker, outside an uncross, not with itself) are at least half of the lots traded in those 300 s and at least half of its aggressive lots that way in the day: buying or selling at the close to set the closing price (MAR art. 12(2)(b)). A close is an end of continuous trading (`PHASE_CHANGED` out of `CONTINUOUS`, into the closing call or the close) that continuous trading does not resume after the same day: an interruption followed by a return to `CONTINUOUS`, such as a volatility call, is not one. If continuous trading did not end at or after the day's last continuous trade, that trade's time is the close (`end of day`), whatever records come after it. The window's trades, lots and prices are continuous trades only: an interruption's uncross is in none of them | The close and its kind, the price before and at the close, the move in ticks, the member's lots, the window's, its aggressive lots of the day, whether its trade set the close, its orders and traders |
| `MOMENTUM_IGNITION` | A member's aggressive orders on one side, at least 3 within 10 s, moved the price at least 5 ticks their way from the trade before them; then, within 60 s of the burst's last trade, the member traded at least half as many lots the other way, as taker or maker, at an average price better than the burst's: a move started to draw others in, then traded into (MAR art. 12(2)(c), Delegated Regulation 2016/522 Annex II). A burst starts at a member's aggressive trade and holds its aggressive trades that way within 10 s of it, up to its first trade the other way (as taker or maker); the longest first part of it that meets every threshold raises the alert, at most one per burst, and the next burst starts after the burst's last trade: a later order in the 10 s does not hide one | The burst's side, start and end, orders, lots and average price, the price before and after it, the move, the trades back, their lots, average price and last time, the burst's traders |

Every threshold is a field of `surveillance.Thresholds` (`close_window_seconds`, `close_min_move_ticks`,
`close_min_share`, `close_min_day_share`; `ignition_window_seconds`, `ignition_min_orders`, `ignition_min_move_ticks`,
`ignition_reversal_seconds`, `ignition_min_unwind_share`); a value at its threshold raises the alert. Prices are
compared in ticks, from the order records' `price_ticks`. Aggression is the taker's side of a `TRADE`: the trades of
an uncross (after an `AUCTION_PRICE`, before the next `PHASE_CHANGED`) have a taker by convention only (AU-002) and
count for neither detector's aggression, and a trade with itself is a wash trade, not aggression nor trading back.
The trading-pattern alerts name the traders (`trader_id`) whose orders raised them.

Cancels by the venue (expiry, the kill switch, IOC remainders) are not the member's, and are not counted; a mass cancel by the member is (RK-006). The
detectors read the order records only, so they see no orders of other venues: cross-venue and cross-product
manipulation is outside what one venue can detect alone. Marking the close reads the last continuous price: orders
entered in a closing call to move its uncross price are not judged. Momentum ignition sees trades only: a burst
of orders that moved the price without trading, or a member drawing others in through a second member, is not
detected. Both are computed after the day, not in real time.

## Limits

- No quote-based measures (quoted, effective and realised spreads, depth). They need the state of the book at
  each trade, which the order records hold only implicitly; rebuilding the book in Python would duplicate the
  engine. The market-data feed or a replay (RS-009) is where those belong.
- One instrument and one tick size per trade file, as `lob-post-trade` writes them; reports for several
  instruments are run once per file.
