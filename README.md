# Order Book — LOB Matching Engine

[![CI](../../actions/workflows/ci.yml/badge.svg)](../../actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21-orange)
![Spring Boot 4](https://img.shields.io/badge/Spring%20Boot-4.1-green)
![License: all rights reserved](https://img.shields.io/badge/License-All%20rights%20reserved-lightgrey)

A **limit order book (LOB) matching engine** written in Java 21: price-time priority matching,
a REST API on Spring Boot, and [published benchmarks](docs/performance.md).

The goal is engineering rigour rather than feature count. The engine is **deterministic**,
backed by **invariant tests**, and **measured before it is optimised**.

> **Status: closed, December 2026.** The engine, the interfaces and the controls listed below are built and tested.
> What was left out on purpose is in [Scope](#roadmap). Dependency updates may still land.
>
> **Performance:** [`docs/performance.md`](docs/performance.md) publishes the JMH and HdrHistogram results, an
> open-loop (coordinated-omission-aware) end-to-end load tests over REST and FIX, the hardware, and JMH error bars.
>
> Price-time matching
> ([rulebook](docs/rulebook/continuous-trading.md)) is durable, with a write-ahead journal, crash
> recovery and a replay tool ([resilience rules](docs/rulebook/resilience.md)). Every listed instrument
> runs on its own writer thread with a bounded queue ([order-entry rules](docs/rulebook/order-entry.md)).
> Members trade over **FIX 4.4** ([Rules of Engagement](docs/interfaces/fix-rules-of-engagement.md)),
> with a drop copy for risk systems, or a [REST API](docs/interfaces/rest-api.md) with OpenAPI. The books
> are published as a level-2 feed over [WebSocket](docs/interfaces/market-data-websocket.md) and as a
> sequenced [binary feed](docs/interfaces/market-data-binary.md) with retransmission
> ([feed rules](docs/rulebook/market-data.md), [binary feed and drop copy rules](docs/rulebook/feeds.md)).
> **Venue functionality:** IOC, FOK, post-only and cancel/replace with priority
> rules ([order types](docs/rulebook/order-types.md)), [iceberg orders](docs/rulebook/iceberg-orders.md),
> [stop orders](docs/rulebook/stop-orders.md) and
> [self-trade prevention](docs/rulebook/self-trade-prevention.md) [trading phases and call auctions](docs/rulebook/trading-phases.md),
> [tick sizes](docs/rulebook/tick-size-regime.md), [day orders](docs/rulebook/day-orders.md) and
> [volatility interruptions](docs/rulebook/volatility-interruptions.md) are in force. **Members and risk:** members,
> [pre-trade limits and the kill switch](docs/rulebook/members-and-risk.md), and
> [message-rate and order-to-trade throttles](docs/rulebook/order-entry.md#throttles) are in force.

---

## Table of contents

1. [Architecture](#architecture)
2. [Design patterns](#design-patterns)
3. [UML](#uml)
4. [Key technical decisions](#key-technical-decisions)
5. [Build & run](#build--run)
6. [Testing strategy](#testing-strategy)
7. [Roadmap](#roadmap)
8. [Origins: the C++ prototype](#origins-the-c-prototype)

---

## Architecture

**Guiding principle: the engine is a plain Java library. Spring Boot is only the access layer
around it.**

```mermaid
flowchart LR
    client([HTTP client])
    member([FIX member])
    viewer([market data subscriber])

    subgraph api ["api — Spring Boot"]
        ctrl[OrderController<br/>InstrumentController]
    end

    subgraph fix ["fix-gateway — QuickFIX/J"]
        gw[FixApplication<br/>ClOrdID ↔ order]
    end

    svc[MatchingService<br/>router + event listeners]

    subgraph md ["market-data"]
        pub[MarketDataPublisher<br/>book images, snapshot + updates]
    end

    subgraph journal ["engine-service + engine-journal — plain Java"]
        w1[SymbolWorker AAPL<br/>single thread]
        w2[SymbolWorker MSFT<br/>single thread]
        j1[(commands + events<br/>journal AAPL)]
        j2[(commands + events<br/>journal MSFT)]
    end

    subgraph core ["engine-core — pure Java, no I/O"]
        b1[(OrderBook AAPL)]
        b2[(OrderBook MSFT)]
    end

    bench[[engine-bench — JMH<br/>and HdrHistogram]]
    tests[[JUnit 5 + jqwik]]

    client -->|JSON| ctrl --> svc
    member -->|FIX 4.4| gw --> svc
    svc -.->|events| gw
    svc -.->|events| pub
    pub -->|WebSocket JSON| viewer
    pub -->|UDP binary + TCP recovery| viewer
    svc -->|Command| w1
    svc -->|Command| w2
    w1 -->|1. append| j1
    w1 -->|2. process| b1
    w2 -->|1. append| j2
    w2 -->|2. process| b2
    bench -.->|calls directly| core
    tests -.->|calls directly| core
```

| Module | Responsibility | Allowed dependencies |
|---|---|---|
| `engine-core` | Order book, matching, commands and events, snapshot/restore | JDK only, no I/O (Spring is **banned by the build**) |
| `engine-journal` | Write-ahead journal, event journal, snapshots, recovery, replay tool | `engine-core`, JDK only |
| `engine-service` | One writer thread and bounded queue per instrument, routing, price conversion, refusals | `engine-journal`, JDK only |
| `fix-gateway` | FIX 4.4 acceptor: orders, cancels, status, execution reports to both sides of a trade | `engine-service`, QuickFIX/J |
| `market-data` | Level-2 book images built from events; snapshots, incremental updates, slow-consumer protection; binary ITCH-style feed with retransmission and a reference consumer | `engine-service`, JDK only |
| `api` | REST adapter, OpenAPI, WebSocket market data, venue configuration; hosts the FIX gateway | `engine-service`, `fix-gateway`, `market-data`, Spring Boot |
| `engine-bench` | JMH micro-benchmarks, latency and soak runs | `engine-core`, `engine-journal`, JMH, HdrHistogram |

Why the core is isolated:
- **Benchmarks measure the algorithm**, not Tomcat or Jackson.
- **Core tests run in milliseconds** without a Spring context.
- The boundary is **checked by the compiler and by `maven-enforcer`**, not left to good intentions.

### Concurrency model

**Each order book is processed sequentially. Different books are processed in parallel.**

Matching depends on strict ordering: an incoming buy is matched against resting sells by best price, then by
arrival time. Two threads mutating the same book would break time priority. They could also fill the same
liquidity twice. Each instrument therefore owns **one single-writer thread**. Instruments never interact,
so they run in parallel with no locks.

---

## Design patterns

| Pattern | Where | Why |
|---|---|---|
| **Single Writer** (LMAX-style) | `SymbolWorker`: one thread owns one `OrderBook` | No locks and no races on the critical path. The result is deterministic. Real exchanges work this way. |
| **Command → Events** | `MatchingEngine.process(Command) : List<Event>` | One input and one output, with no hidden side effects. Tests read as "given these orders, expect these events". Replay comes for free (phase 2). |
| **Algebraic data types** (sealed interfaces + records) | `Command`, `Event` | Java 21 `switch` pattern matching is **exhaustive**: forgetting to handle a case is a compile error. |
| **Router** | `MatchingService` sends a command to the `SymbolWorker` that owns its symbol | Keeps concurrency out of the domain. |
| **Write-ahead log + snapshots** | `JournaledEngine`: journal the command, then process it | Crash recovery is a replay. The same mechanism serves audit and debugging. |
| **Adapter** (light hexagonal) | `api` translates HTTP and decimal prices to and from core commands and ticks | The domain stays independent of the transport. |

**Rejected for now (YAGNI):** a Strategy for the matching algorithm (there is only one: price-time),
an Observer or event bus, full hexagonal ports, Kafka, a database, and the LMAX Disruptor. Each can be
added later if a benchmark or a requirement justifies it.

---

## UML

### Class diagram: domain model

```mermaid
classDiagram
    direction LR

    class Command {
        <<sealed interface>>
    }
    class LimitOrder {
        <<record>>
        Side side
        long priceTicks
        long quantity
    }
    class MarketOrder {
        <<record>>
        Side side
        long quantity
    }
    class CancelOrder {
        <<record>>
        long orderId
    }
    Command <|.. LimitOrder
    Command <|.. MarketOrder
    Command <|.. CancelOrder

    class Event {
        <<sealed interface>>
        long sequence
    }
    class OrderAccepted {
        <<record>>
        long orderId
    }
    class OrderRejected {
        <<record>>
        long orderId
        RejectReason reason
    }
    class TradeExecuted {
        <<record>>
        long takerOrderId
        long makerOrderId
        Side aggressorSide
        long priceTicks
        long quantity
        long takerRemainingQuantity
        long makerRemainingQuantity
    }
    class OrderRested {
        <<record>>
        long orderId
        Side side
        long priceTicks
        long quantity
    }
    class OrderCancelled {
        <<record>>
        long orderId
        long cancelledQuantity
        CancelReason reason
    }
    class CancelRejected {
        <<record>>
        long orderId
        RejectReason reason
    }
    Event <|.. OrderAccepted
    Event <|.. OrderRejected
    Event <|.. TradeExecuted
    Event <|.. OrderRested
    Event <|.. OrderCancelled
    Event <|.. CancelRejected

    class MatchingEngine {
        -Instrument instrument
        -OrderBook book
        -long nextOrderId
        -long nextSequence
        +process(Command) List~Event~
    }
    class Instrument {
        <<record>>
        String symbol
        long maxOrderQuantity
        long maxPriceTicks
    }
    class OrderBook {
        -TreeMap~Long, PriceLevel~ bids
        -TreeMap~Long, PriceLevel~ asks
        -HashMap~Long, Order~ ordersById
        +bestBid() OptionalLong
        +bestAsk() OptionalLong
        +depth(Side) List~Level~
    }
    class PriceLevel {
        -long priceTicks
        -ArrayDeque~Order~ orders
        -long totalQuantity
    }
    class Order {
        -long orderId
        -Side side
        -long priceTicks
        -long remainingQuantity
    }

    MatchingEngine --> Instrument
    MatchingEngine --> OrderBook
    MatchingEngine ..> Command : consumes
    MatchingEngine ..> Event : emits
    OrderBook "1" *-- "*" PriceLevel
    PriceLevel "1" o-- "*" Order : FIFO
```

### Sequence diagram: `POST /orders`

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant Ctl as OrderController
    participant Svc as MatchingService
    participant W as SymbolWorker (lob-AAPL thread)
    participant J as JournaledEngine

    C->>Ctl: POST /api/v1/instruments/AAPL/orders {side, type, price, quantity}
    Ctl->>Ctl: validate JSON, convert price to ticks (OE-002)
    Ctl->>Svc: submit("AAPL", LimitOrder)
    Svc->>W: enqueue : CompletableFuture
    Note over Ctl: servlet thread released
    W->>J: process(LimitOrder)
    J->>J: append to commands.journal, fsync
    J->>J: match, append events
    J-->>W: EventBatch
    W-->>Ctl: complete future
    Ctl-->>C: 201 Created {orderId, status, trades}
```

### Thread model

```mermaid
flowchart LR
    T1[Tomcat thread 1] --> R{EngineService<br/>route by symbol}
    T2[Tomcat thread 2] --> R
    T3[Tomcat thread N] --> R
    R --> Q1[[queue AAPL]] --> W1[AAPL writer] --> B1[(Book AAPL)]
    R --> Q2[[queue MSFT]] --> W2[MSFT writer] --> B2[(Book MSFT)]
```

Many request threads feed one queue per symbol. A queue has exactly one consumer, so each book is
mutated by a single thread and never needs a lock.

---

## Key technical decisions

The full rationale is in [ADR-0001](docs/adr/0001-foundations.md), [ADR-0002](docs/adr/0002-core-engine-model.md)
[ADR-0003](docs/adr/0003-journal-and-recovery.md) [ADR-0004](docs/adr/0004-service-layer.md), [ADR-0005](docs/adr/0005-rest-api.md),
[ADR-0006](docs/adr/0006-fix-gateway.md), [ADR-0007](docs/adr/0007-market-data.md),
[ADR-0008](docs/adr/0008-binary-feed-and-drop-copy.md), [ADR-0009](docs/adr/0009-order-types-and-replace.md),
[ADR-0010](docs/adr/0010-iceberg-orders.md), [ADR-0011](docs/adr/0011-stop-orders.md) and
[ADR-0012](docs/adr/0012-self-trade-prevention.md) [ADR-0013](docs/adr/0013-trading-phases-and-auctions.md), [ADR-0014](docs/adr/0014-venue-controls.md) and
[ADR-0015](docs/adr/0015-members-and-risk.md) and [ADR-0016](docs/adr/0016-performance-and-the-queue.md) and [ADR-0017](docs/adr/0017-access-control.md).
The matching behaviour itself is specified in the [rulebook](docs/rulebook/continuous-trading.md).

| Decision | Choice | Reason |
|---|---|---|
| Price representation | `long` ticks | `double` causes rounding errors. `BigDecimal` allocates on the hot path. Conversion happens in the API layer. |
| Book sides | `TreeMap<Long, PriceLevel>` | Sorted best price in O(log n). Simple and correct first. |
| Time priority | An intrusive doubly linked list of orders per price level | FIFO by construction. |
| Cancel | O(1): the order unlinks itself from its level | Measured with JMH: a cancel from a 10,000-order level went from about 2 µs to 0.15 µs ([ADR-0016](docs/adr/0016-performance-and-the-queue.md)). |
| Order IDs | Assigned by the engine, per instrument | Deterministic replay ([ADR-0002](docs/adr/0002-core-engine-model.md)). |
| Ordering and time | Gap-free sequence numbers; one µs UTC timestamp per command, taken at ingress and journaled | Determinism and reproducible replay ([ADR-0003](docs/adr/0003-journal-and-recovery.md)). |
| Durability | Write-ahead journal per instrument, CRC-framed, flushed before every acknowledgement, optionally sealed with the venue's signature | No acknowledged order is lost; journals are never rewritten, and a sealed journal that was is found (record keeping, RS-013). |
| Overload | Bounded queue per instrument; a full queue refuses at once (`OVERLOADED`) | Predictable latency instead of unbounded queuing ([ADR-0004](docs/adr/0004-service-layer.md)). |
| Errors | Typed `OrderRejected(reason)`, no exceptions on the hot path | Rejection is a business outcome, not an error. |
| Instruments | Declared at startup (`application.yml`) | Exchanges do not create symbols on demand. |

---

## Build & run

Requirements: **JDK 21+**. Maven is not required because the wrapper is included.

```bash
./mvnw verify                                   # build, tests and quality gates
./mvnw -pl engine-core,engine-journal,engine-service,market-data -am -Pmutation verify   # mutation testing (PIT), slower
./mvnw -pl api -am install -DskipTests && \
  ./mvnw -pl api spring-boot:run -Dspring-boot.run.profiles=dev   # REST on :8080, FIX on :9878 (journals in ./data)
```

The `dev` profile switches authentication off. Without it the venue is secure by default and **refuses to
start** until users are configured (see [Security](#security)).

On Windows, use `mvnw.cmd` in place of `./mvnw`.

### Trading through the REST API

The full contract is in [`docs/interfaces/rest-api.md`](docs/interfaces/rest-api.md); a Swagger UI is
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

### Trading over FIX

The venue accepts FIX 4.4 on port 9878 for the sessions provisioned in `application.yml`
(`MEMBER1`, `MEMBER2`, venue CompID `LOB`). Connect any FIX engine as an initiator; the
[Rules of Engagement](docs/interfaces/fix-rules-of-engagement.md) list the messages, fields and reject
codes. Both sides of a trade receive an ExecutionReport, and reports sent while a member is
disconnected are delivered by FIX resend when it logs on again.

Both HTTP and FIX listen on `127.0.0.1` by default. Set `LOB_BIND_ADDRESS` to expose them: with authentication
on, the venue then refuses to start unless each exposed port speaks TLS (`server.ssl.*` for REST, `lob.fix.tls.*`
for FIX, optionally mutual) or TLS is declared terminated in front of it (`lob.security.tls-terminated-in-front`;
AC-010, see [Security](#security)).

### Security

[Access control](docs/rulebook/access-control.md) is on by default (ADR-0017): REST uses HTTP Basic with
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
start. The threat model and the checklist against OWASP ASVS are in [`docs/security`](docs/security/).
Report a vulnerability as described in [`SECURITY.md`](SECURITY.md).

### Watching the books

Each instrument's book is published at `ws://localhost:8080/api/v1/market-data/{symbol}`: a snapshot,
then one update per command that changed the book, with its trades and the new top of book
([wire format](docs/interfaces/market-data-websocket.md)). A resting sell of 10 at 185.30, then a market
buy of 4, give:

```json
{"type":"update","symbol":"AAPL","feedSequence":2,"commandSequence":2,"timestamp":"2026-11-15T14:39:56.290324Z",
 "bids":[],"asks":[{"price":"185.30","quantity":6,"orders":1}],
 "trades":[{"price":"185.30","quantity":4,"aggressor":"BUY"}],
 "bestBid":null,"bestAsk":{"price":"185.30","quantity":6,"orders":1}}
```

Subscribers check that `feedSequence` grows by 1 and reconnect for a fresh snapshot if it does not.
A connection that stops reading is closed with 1008 "slow consumer"; it never slows the venue.

### Binary feed and drop copy

Low-latency consumers read the [binary feed](docs/interfaces/market-data-binary.md): ITCH-style
messages on sequenced UDP packets (`127.0.0.1:9900` by default, or a multicast group), with a TCP
service on port 9901 that retransmits lost messages and serves snapshots.
`io.github.ahmedberrada.lob.marketdata.binary.BinaryFeedClient` is a reference consumer that follows
the recovery procedure of the specification.

Risk and back-office systems log on as a drop copy session (`RISK` by default) and receive a copy of
every ExecutionReport sent to any member, marked `CopyMsgIndicator=Y` and naming the member in
`OnBehalfOfCompID`.

### Replaying a journal

`lob-replay` rebuilds an instrument's book from its journal, at any command, and can check that the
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

### Trade file and fees

`lob-post-trade` turns an instrument's journals into the file a clearing house receives (one line per side of
every trade, the counterparty hidden) and the members' fee statements, with maker, taker and auction rates in
basis points. Auction trades are neither maker nor taker. Rules: [post-trade](docs/rulebook/post-trade.md);
format: [trade file](docs/interfaces/trade-file.md).

```bash
java -cp "$CP:post-trade/target/post-trade-0.1.0-SNAPSHOT.jar" io.github.ahmedberrada.lob.posttrade.PostTradeTool \
    trades data/AAPL --tick-size 0.01 --fees maker=-0.20,taker=0.30,auction=0.10
```

`transactions data/AAPL --tick-size 0.01 --reporting reporting.properties` writes the RTS 22 transaction reports
of the members that are not investment firms, from the venue's reference data (LEIs, MIC, ISIN, and who each trader
is, for the fields 57 to 60); `cancellations` and `corrections` cancel reports sent by their transaction reference
numbers, and report them anew from corrected reference data:
[transaction reports](docs/compliance/transaction-reports.md).

```
trade_id,trade_date,timestamp_utc,instrument,member_id,order_id,side,liquidity,price_ticks,price,quantity,notional,fee_rate_bps,fee
AAPL-4,2026-11-26,2026-11-26T09:00:00.000001Z,AAPL,2,2,BUY,TAKER,18550,185.50,100,18550.00,0.3,0.56
AAPL-4,2026-11-26,2026-11-26T09:00:00.000001Z,AAPL,1,1,SELL,MAKER,18550,185.50,100,18550.00,-0.2,-0.37
```

### Trade publications

Each trade is made public with its RTS 1 fields (MiFIR art. 6) on the feeds and on
`GET /api/v1/instruments/{symbol}/trades`; a trade at or above an instrument's large-in-scale thresholds
(`lob.transparency`) is flagged `LRGS` and published only 60 or 120 minutes later, or at the end of the trading day,
by the venue's clock, even across a restart. Thresholds and the trading day change by dated versions (ESMA's annual
recalibration), each trade keeping the settings in force at its time. `TransparencyTool publications` writes them from the journals, for
audit. Rules: [post-trade transparency](docs/rulebook/post-trade-transparency.md); formats:
[trade publications](docs/interfaces/trade-publications.md); design: [ADR-0029](docs/adr/0029-post-trade-transparency.md).

### Hidden large-in-scale orders

A member may ask for the large-in-scale waiver of pre-trade transparency (MiFIR art. 4(1)(c)) order by order: REST
`"hidden": true`, FIX `MaxFloor=0`. An order worth at least the instrument's configured threshold
(`lob.transparency.instruments[i].large-in-scale-order`) rests without being shown in the REST book or either feed,
behind the displayed orders at its price; anything smaller is refused `NOT_LARGE_IN_SCALE`. Its trades are published
as any trade. Rules: [pre-trade transparency waivers](docs/rulebook/pre-trade-transparency-waivers.md); design:
[ADR-0030](docs/adr/0030-pre-trade-transparency-waivers.md).

### Market analytics

`analytics/` reads the trade file and the order records and reports the day: VWAP, open, high, low and
close, auction share, the venue's fee revenue, trade-size percentiles, realized volatility, price impact
(Kyle's lambda) and each member's order-to-trade ratio (RTS 9). With `--alerts` it adds market-abuse indicators
for review: wash trades, spoofing and layering, excessive cancellation, marking the close, momentum ignition (MAR).
Definitions: [analytics](docs/analytics.md).

```bash
cd analytics && python3 -m lob_analytics --trades AAPL-trades.csv --records AAPL-records.csv
```

### Running it in production

The venue is packaged as a container image (`Dockerfile`) and a Helm chart (`deploy/helm/lob-engine`): one
replica with its journal on a persistent volume, startup, liveness and readiness probes, and a
`ServiceMonitor`. `docker compose -f deploy/docker-compose.yml up --build` starts it with Prometheus and Grafana (in the `dev`
profile, without authentication: local use only).

| Endpoint | What it says |
|---|---|
| `/actuator/health/liveness`, `/actuator/health/readiness` | `UP` or `DOWN`, without credentials. Readiness is `DOWN` while an instrument is halted |
| `/actuator/prometheus` | Command time, trades, rejections, interruptions, queue depth and halts per instrument (`READ` role) |

Every alert links to the [runbook](docs/operations/runbook.md); metrics are listed in
[observability](docs/operations/observability.md). Failover is designed but not built
([ADR-0018](docs/adr/0018-operations-and-high-availability.md)).

---

## Testing strategy

| Layer | Tooling | What it proves |
|---|---|---|
| Core scenarios | JUnit 5 + AssertJ | Exact event sequences for partial fills, multi-level sweeps, FIFO, market orders, cancels, rejections |
| Core invariants | jqwik (property-based) | Book never crossed, quantity conserved, no gaps in IDs or sequences, determinism |
| Reference model | jqwik + naive oracle in test sources | Random command streams give exactly the same events as a deliberately simple implementation |
| Architecture | ArchUnit | Core uses only the JDK: no clock, randomness, threads, I/O or floating point |
| Traceability | `RulebookTraceabilityTest` | Every rulebook rule is cited by a test (`@Rulebook("CT-xxx")`) |
| Crash recovery | Second JVM killed with SIGKILL | No acknowledged command lost; recovered state equals a fresh replay |
| Venue chaos | The whole venue in a second JVM, killed mid-trading or run out of disk | Every order a client saw acknowledged survives; a full disk halts only its instrument (RS-012) |
| Journal properties | jqwik | Cutting either journal at any byte recovers exactly the complete commands |
| Corruption | JUnit | Damaged records, sequence gaps, foreign or swapped files are refused |
| Concurrency | 8 concurrent clients, 2 instruments | Each instrument's acknowledgements equal sequential processing in sequence order |
| Overload, halt, shutdown | Worker held in a blocking test clock | Full queues refuse, failed writes halt, shutdown drains the queue |
| Quality gates | JaCoCo, PIT | ≥ 90 % line and branch coverage; ≥ 80 % mutation score on every engine module |
| REST API | Spring `MockMvcTester` on the real service | Every outcome's HTTP status and problem `reason`; strict JSON (a test fails if it is relaxed) |
| Refusal mapping | `@WebMvcTest` with a stubbed service | Overload (`Retry-After`), halt, shutdown and unknown-outcome responses |
| Contract | OpenAPI test | The published document lists exactly the implemented endpoints |
| End to end | Real port, `java.net.http`, two application starts | Concurrent orders over HTTP; the book survives a restart |
| FIX conformance | QuickFIX/J initiators over a socket, as in member certification | Logon, orders, fills on both sides, cancels, status, every reject code, resend after a disconnect |
| FIX + REST | The real application with both protocols | A FIX member's order filled and cancelled over REST is reported on its FIX session |
| Exact prices | ArchUnit | The gateway never touches QuickFIX/J's `double`-typed price and quantity fields |
| Market data | jqwik | After every command, the event-built book and a subscriber's rebuilt book equal the engine's depth |
| Feed under load | 20 subscribers, 4 concurrent traders | Every subscriber rebuilds the final book with no feed gap |
| Slow consumers | Stuck sink, mocked WebSocket session | A client that stops reading is disconnected without slowing order entry |
| Binary feed | Real UDP and TCP sockets | A consumer losing one packet in five rebuilds every book by retransmission alone; a refused retransmission falls back to a snapshot; updates are never split; every sequence number exists at the source |
| Drop copy | FIX sessions over sockets | Every ExecutionReport of every member is copied and marked; drop copy sessions cannot trade |
| Performance | JMH, HdrHistogram | Throughput and p50 / p99 / p99.9 latency, with published methodology ([results](docs/performance.md)) |

---|---|---|
| Core scenarios | JUnit 5 + AssertJ | Partial fills, multi-level sweeps, FIFO at equal price, cancels, rejections |
| Core invariants | jqwik (property-based) | Book is never crossed, quantity is conserved, FIFO holds, no negative quantity |
| Web layer | `@WebMvcTest` | Validation and HTTP status codes |
| End-to-end | one `@SpringBootTest` | Wiring |
| Performance | JMH | Throughput and p50 / p99 / p99.9 latency, with published methodology |

---

## Roadmap

The project is closed at the scope below. ✅ means built and tested; "Not built" names what each area leaves out.
The detail of each phase is in [`docs/ROADMAP.md`](docs/ROADMAP.md).

| # | Phase | Not built |
|---|---|---|
| 0 | **Foundations**: multi-module build, CI, enforced module boundary, ADR | |
| 1 | **Core engine**: rulebook, LIMIT / MARKET / cancel, property tests, reference model, quality gates | |
| 2 | **Durability & audit**: write-ahead journal, snapshots, crash recovery, replay | |
| 3 | **Connectivity**: service layer, REST API, FIX order entry, mass cancel, trading status and drop copy, WebSocket and binary market data | |
| 4 | **Venue functionality**: IOC / FOK / post-only / cancel-replace ✅, iceberg orders ✅, stop orders ✅, self-trade prevention ✅, trading phases and call auctions ✅, tick regime, DAY orders and volatility interruptions ✅; throttles and kill switch moved to phase 5 | |
| 5 | **Pre-trade risk & members**: members, limits and the kill switch ✅, message-rate and order-to-trade throttles ✅, mass cancel ✅, restricted instruments and a venue-wide credit limit ✅, traders under members with their own limits and kill switch ✅, RTS 22 decision and execution fields from the traders ✅, per-trader credit limits and throttles and a kill switch per FIX session ✅, cancel on disconnect and a trader per order on the member's FIX session ✅ | a session's block kept across a restart |
| 6 | **Performance**: JMH and HdrHistogram benchmarks ✅, O(1) cancel ✅, [published numbers](docs/performance.md) ✅, group commit ✅, end-to-end load tests over REST and FIX ✅ | GC study |
| 7 | **Regulatory evidence**: [rule matrix](docs/compliance/rule-matrix.md) ✅, [regulation mapping](docs/compliance/regulatory-mapping.md) ✅, [RTS 24 order records](docs/compliance/order-records.md) ✅; [surveillance alerts](docs/analytics.md#surveillance) ✅; [RTS 22 transaction reports](docs/compliance/transaction-reports.md) ✅ (from member LEIs and trader codes, with cancellations and corrections; client data later); marking the close and momentum ignition alerts ✅; [post-trade transparency](docs/rulebook/post-trade-transparency.md) with large-in-scale deferral ✅; [hidden large-in-scale orders](docs/rulebook/pre-trade-transparency-waivers.md) ✅ | real-time surveillance |
| 8 | **Security & supply chain**: REST and FIX authentication ✅, roles and member binding ✅, lockout of repeated failed logins ✅, CodeQL / SBOM / signed provenance ✅, [threat model](docs/security/threat-model.md) ✅, TLS and mutual TLS for FIX ✅, sealed journals ✅, certificates bound to CompIDs ✅, OIDC bearer tokens ✅ | operator console signing in through the identity provider |
| 9 | **Operations & resilience**: [Prometheus metrics, probes and alerts](docs/operations/observability.md) ✅, OpenTelemetry traces ✅, [runbook](docs/operations/runbook.md) ✅, one writer per journal ✅, soak test ✅, container image, compose stack and Helm chart ✅, [HA design](docs/adr/0018-operations-and-high-availability.md) ✅; chaos tests (kill -9, full disk) ✅, synchronous replication to a standby with manual failover ✅, replicated snapshots ✅ | automatic failover |
| 10 | **Post-trade & analytics** *(optional)*: [clearing trade file and maker/taker/auction fees](docs/interfaces/trade-file.md) ✅, [Python microstructure analytics](docs/analytics.md) ✅ | |

---

## Origins: the C++ prototype

This project started as [lob-engine](https://github.com/Ahmed-Berrada/lob-engine), a single-threaded matching engine
in C++17 (`std::map` price levels, intrusive FIFO lists, a pool allocator). It answered one question, how fast a book
can match, and its benchmark is documented there: a median of about 149 ns per operation (p99 460 ns, about 5.3 M operations per second) on an Intel Core i7-10510U, reproduced with the method in its README. The 163 ns / 3.46 M ops/s figure was first published without recording the hardware.

Order_Book is the same idea rebuilt as a venue core: determinism, durability, interfaces and rules first, then speed.
lob-engine is archived. Its latency figures are for the C++ code and say nothing about this Java engine, which
publishes its own numbers, with methodology, in [performance](docs/performance.md).

Write-up of both: [ahmedberrada.com/work/order-book](https://www.ahmedberrada.com/work/order-book).

---

## Project layout

```
Order_Book/
├── engine-core/        pure-Java matching engine (no Spring, no I/O, enforced)
├── engine-journal/     write-ahead journal, snapshots, recovery, replay tool
├── engine-service/     writer thread per instrument, routing, price conversion, event listeners
├── fix-gateway/        FIX 4.4 order entry (QuickFIX/J)
├── market-data/        level-2 feed built from the event stream; post-trade publications
├── post-trade/         clearing trade file and fees, computed from the journals
├── analytics/          Python market report from the post-trade files (standard library only)
├── api/                Spring Boot REST adapter, OpenAPI
├── docs/adr/           architecture decision records
├── docs/rulebook/      venue rules, cited by tests
├── docs/interfaces/    file and wire formats
├── docs/operations/    runbook, metrics and alerts
├── deploy/             compose stack, Helm chart, Prometheus alerts, Grafana dashboard
├── Dockerfile          container image (non-root, journal on a volume)
├── docs/ROADMAP.md     phased plan and exit criteria
├── .github/workflows/  CI
└── mvnw, mvnw.cmd      Maven wrapper
```

---

## License

© 2026 Ahmed Berrada. All rights reserved. See [LICENSE](LICENSE).
