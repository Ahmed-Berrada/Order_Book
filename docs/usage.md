# Using the venue

Every interface, with commands to try. They run from the repository root and expect a venue started in the `dev`
profile, which switches authentication off ([how to run it](../README.md#run-it)); on Windows, use `mvnw.cmd` in place
of `./mvnw`. The figures in the sample outputs are examples.

## Trading through the REST API

The full contract is in [`docs/interfaces/rest-api.md`](interfaces/rest-api.md); a Swagger UI is
served at <http://localhost:8080/swagger-ui.html>.

```bash
curl -s -X POST localhost:8080/api/v1/instruments/AAPL/orders -H 'Content-Type: application/json' \
     -d '{"side":"SELL","type":"LIMIT","price":"185.30","quantity":10}'
curl -s -X POST localhost:8080/api/v1/instruments/AAPL/orders -H 'Content-Type: application/json' \
     -d '{"side":"BUY","type":"LIMIT","price":"185.35","quantity":4}'
```

```json
{"orderId":2,"status":"FILLED","commandSequence":2,"timestamp":"2026-10-08T12:21:19.603850Z",
 "filledQuantity":4,"restingQuantity":0,"cancelledQuantity":0,
 "trades":[{"sequence":4,"makerOrderId":1,"price":"185.30","quantity":4}]}
```

An off-tick price is refused before it reaches the engine:

```json
{"status":422,"title":"Price off the tick grid","reason":"OFF_TICK_PRICE",
 "detail":"The price is not a multiple of the tick size of AAPL","instance":"/api/v1/instruments/AAPL/orders"}
```

## Trading over FIX

The venue accepts FIX 4.4 on port 9878 for the sessions provisioned in `application.yml`
(`MEMBER1`, `MEMBER2`, venue CompID `LOB`). Connect any FIX engine as an initiator; the
[Rules of Engagement](interfaces/fix-rules-of-engagement.md) list the messages, fields and reject
codes. Both sides of a trade receive an ExecutionReport, and reports sent while a member is
disconnected are delivered by FIX resend when it logs on again.

Both HTTP and FIX listen on `127.0.0.1` by default. Set `LOB_BIND_ADDRESS` to expose them: with authentication
on, the venue then refuses to start unless each exposed port speaks TLS (`server.ssl.*` for REST, `lob.fix.tls.*`
for FIX, optionally mutual) or TLS is declared terminated in front of it (`lob.security.tls-terminated-in-front`;
AC-010, see [Security](#security)).

## Security

[Access control](rulebook/access-control.md) is on by default (ADR-0017): REST uses HTTP Basic with
the roles `READ`, `MEMBER` and `ADMIN`, and a member user acts only for its own member; FIX sessions log on
with a password. Secrets are configured as salted hashes:

```bash
java -cp api/target/api-0.1.0-SNAPSHOT.jar -Dloader.main=io.github.ahmedberrada.lob.api.HashPassword \
  org.springframework.boot.loader.launch.PropertiesLauncher 'the password'     # prints {bcrypt}$2a$...
```

```yaml
lob:
  security:
    users:
      - {name: ops,   password: "{bcrypt}$2a$10$...", roles: [ADMIN]}
      - {name: alpha, password: "{bcrypt}$2a$10$...", roles: [MEMBER], member-id: 1}
      - {name: desk7, password: "{bcrypt}$2a$10$...", roles: [MEMBER], member-id: 1, trader-id: 7}  # AC-016
  fix:
    passwords: {MEMBER1: "{bcrypt}$2a$10$..."}
```

A venue with security on and no users, a plain-text secret, or a FIX session without a password does not
start. The threat model and the checklist against OWASP ASVS are in [`docs/security`](security/).
Report a vulnerability as described in [`SECURITY.md`](../SECURITY.md).

## Watching the books

Each instrument's book is published at `ws://localhost:8080/api/v1/market-data/{symbol}`: a snapshot,
then one update per command that changed the book, with its trades and the new top of book
([wire format](interfaces/market-data-websocket.md)). A resting sell of 10 at 185.30, then a market
buy of 4, give:

```json
{"type":"update","symbol":"AAPL","feedSequence":2,"commandSequence":2,"timestamp":"2026-11-15T14:39:56.290324Z",
 "bids":[],"asks":[{"price":"185.30","quantity":6,"orders":1}],
 "trades":[{"price":"185.30","quantity":4,"aggressor":"BUY"}],
 "bestBid":null,"bestAsk":{"price":"185.30","quantity":6,"orders":1}}
```

Subscribers check that `feedSequence` grows by 1 and reconnect for a fresh snapshot if it does not.
A connection that stops reading is closed with 1008 "slow consumer"; it never slows the venue.

## Binary feed and drop copy

Low-latency consumers read the [binary feed](interfaces/market-data-binary.md): ITCH-style
messages on sequenced UDP packets (`127.0.0.1:9900` by default, or a multicast group), with a TCP
service on port 9901 that retransmits lost messages and serves snapshots.
`io.github.ahmedberrada.lob.marketdata.binary.BinaryFeedClient` is a reference consumer that follows
the recovery procedure of the specification.

Risk and back-office systems log on as a drop copy session (`RISK` by default) and receive a copy of
every ExecutionReport sent to any member, marked `CopyMsgIndicator=Y` and naming the member in
`OnBehalfOfCompID`.

## Replaying a journal

`ReplayTool` rebuilds an instrument's book from its journal, at any command, and can check that the
current code regenerates exactly the recorded events. It never modifies the files.

```bash
./mvnw -q install -DskipTests
CP=engine-core/target/engine-core-0.1.0-SNAPSHOT.jar:engine-journal/target/engine-journal-0.1.0-SNAPSHOT.jar
java -cp "$CP" io.github.ahmedberrada.lob.journal.ReplayTool <instrument-dir> [--to <sequence>] [--verify]
java -cp "$CP" io.github.ahmedberrada.lob.journal.JournalVerify <instrument-dir> seal.pub   # sealed journals (RS-013)
```

```
Instrument      AAPL (max quantity 1000 lots, max price 100000 ticks)
Commands        5 replayed, last at 2026-10-08T09:11:38.669599Z
Book            3 resting orders
  side          price     quantity   orders
  SELL          18510           45        1
  BUY           18500           10        1
  BUY           18495           30        1
Verification    OK: 5 event batches identical to the event journal
```

## Trade file and fees

`PostTradeTool` turns an instrument's journals into the file a clearing house receives (one line per side of
every trade, the counterparty hidden) and the members' fee statements, with maker, taker and auction rates in
basis points. Auction trades are neither maker nor taker. Rules: [post-trade](rulebook/post-trade.md);
format: [trade file](interfaces/trade-file.md).

```bash
java -cp "$CP:post-trade/target/post-trade-0.1.0-SNAPSHOT.jar" io.github.ahmedberrada.lob.posttrade.PostTradeTool \
    trades data/AAPL --tick-size 0.01 --fees maker=-0.20,taker=0.30,auction=0.10
```

`transactions data/AAPL --tick-size 0.01 --reporting reporting.properties` writes the RTS 22 transaction reports
of the members that are not investment firms, from the venue's reference data (LEIs, MIC, ISIN, and who each trader
is, for the fields 57 to 60); `cancellations` and `corrections` cancel reports sent by their transaction reference
numbers, and report them anew from corrected reference data:
[transaction reports](compliance/transaction-reports.md).

```
trade_id,trade_date,timestamp_utc,instrument,member_id,order_id,side,liquidity,price_ticks,price,quantity,notional,fee_rate_bps,fee
AAPL-4,2026-11-26,2026-11-26T09:00:00.000001Z,AAPL,2,2,BUY,TAKER,18550,185.50,100,18550.00,0.3,0.56
AAPL-4,2026-11-26,2026-11-26T09:00:00.000001Z,AAPL,1,1,SELL,MAKER,18550,185.50,100,18550.00,-0.2,-0.37
```

## Trade publications

Each trade is made public with its RTS 1 fields (MiFIR art. 6) on the feeds and on
`GET /api/v1/instruments/{symbol}/trades`; a trade at or above an instrument's large-in-scale thresholds
(`lob.transparency`) is flagged `LRGS` and published only 60 or 120 minutes later, or at the end of the trading day,
by the venue's clock, even across a restart. Thresholds and the trading day change by dated versions (ESMA's annual
recalibration), each trade keeping the settings in force at its time. `TransparencyTool publications` writes them from the journals, for
audit. Rules: [post-trade transparency](rulebook/post-trade-transparency.md); formats:
[trade publications](interfaces/trade-publications.md); design: [ADR-0029](adr/0029-post-trade-transparency.md).

## Hidden large-in-scale orders

A member may ask for the large-in-scale waiver of pre-trade transparency (MiFIR art. 4(1)(c)) order by order: REST
`"hidden": true`, FIX `MaxFloor=0`. An order worth at least the instrument's configured threshold
(`lob.transparency.instruments[i].large-in-scale-order`) rests without being shown in the REST book or either feed,
behind the displayed orders at its price; anything smaller is refused `NOT_LARGE_IN_SCALE`. Its trades are published
as any trade. Rules: [pre-trade transparency waivers](rulebook/pre-trade-transparency-waivers.md); design:
[ADR-0030](adr/0030-pre-trade-transparency-waivers.md).

## Market analytics

`analytics/` reads the trade file and the order records and reports the day: VWAP, open, high, low and
close, auction share, the venue's fee revenue, trade-size percentiles, realized volatility, price impact
(Kyle's lambda) and each member's order-to-trade ratio (RTS 9). With `--alerts` it adds market-abuse indicators
for review: wash trades, spoofing and layering, excessive cancellation, marking the close, momentum ignition (MAR).
Definitions: [analytics](analytics.md).

```bash
cd analytics && python3 -m lob_analytics --trades AAPL-trades.csv --records AAPL-records.csv
```
