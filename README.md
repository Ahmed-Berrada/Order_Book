# Order Book

[![CI](../../actions/workflows/ci.yml/badge.svg)](../../actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21-orange)
![Spring Boot 4.2](https://img.shields.io/badge/Spring%20Boot-4.2-green)
![License: all rights reserved](https://img.shields.io/badge/License-All%20rights%20reserved-lightgrey)

**A stock-exchange matching engine in Java 21: it matches orders by price then arrival time, journals each one to
disk before acknowledging it, and recovers the exact same book after a `kill -9`.**

Members trade over FIX 4.4 or a REST API (Spring Boot); the book is published over WebSocket and a binary UDP feed.
The engine itself is a plain Java library with no framework in it.

[Run it](#run-it) · [Crash it](#crash-it) · [Java worth reading](#java-worth-reading) · [Limits](#limits) ·
[Numbers](#numbers) · [Architecture](#architecture) · [Tests](#tests) · [Documentation](#documentation)

---

## Run it

With Docker, from a clone (the venue, Prometheus and Grafana):

```bash
docker compose -f deploy/docker-compose.yml up --build
```

Or with a JDK 21 or later (the Maven wrapper is included):

```bash
./mvnw -q -pl api -am package -DskipTests && java -jar api/target/api-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev
```

Then open the Swagger UI at <http://localhost:8080/swagger-ui.html>, or trade:

```bash
curl -s -X POST localhost:8080/api/v1/instruments/AAPL/orders -H 'Content-Type: application/json' \
     -d '{"side":"SELL","type":"LIMIT","price":"185.30","quantity":10}'
curl -s -X POST localhost:8080/api/v1/instruments/AAPL/orders -H 'Content-Type: application/json' \
     -d '{"side":"BUY","type":"LIMIT","price":"185.35","quantity":4}'
curl -s localhost:8080/api/v1/instruments/AAPL/book
```

The second order trades 4 at 185.30, the resting order's price, and 6 stay on the book.

Both commands use the `dev` profile, which switches authentication off and listens on this machine only. Without it,
the venue refuses to start until users are configured ([security](docs/usage.md#security)).

## Crash it

[`VenueCrashTest`](api/src/test/java/io/github/ahmedberrada/lob/api/VenueCrashTest.java) starts the whole venue in a
second JVM, has four HTTP clients trade, and kills it with SIGKILL while requests are in flight. After the restart,
every order a client saw acknowledged must be on the book. It then kills the venue three more times, each time right
after an acknowledgement. A second test makes the disk refuse one instrument's writes (a file size limit) and checks that the others keep trading.

```bash
./mvnw -pl api -am test -Dtest=VenueCrashTest -Dsurefire.failIfNoSpecifiedTests=false
```

To do it by hand: place an order, `kill -9` the `java` process, start it again, and read the book. The journals are in
`data/`, one directory per instrument.

## Java worth reading

| What | Where |
|---|---|
| Sealed interfaces and records; `switch` without `default`, so a forgotten case does not compile | [`Command`](engine-core/src/main/java/io/github/ahmedberrada/lob/core/Command.java), [`Event`](engine-core/src/main/java/io/github/ahmedberrada/lob/core/Event.java), [`MatchingEngine.process`](engine-core/src/main/java/io/github/ahmedberrada/lob/core/MatchingEngine.java) |
| An intrusive doubly linked list per price level: a cancel is O(1) wherever the order is in the queue | [`PriceLevel`](engine-core/src/main/java/io/github/ahmedberrada/lob/core/PriceLevel.java), [`Order`](engine-core/src/main/java/io/github/ahmedberrada/lob/core/Order.java) |
| One writer thread per instrument, a bounded queue, group commit, and a second thread for reports: no lock around the book | [`SymbolWorker`](engine-service/src/main/java/io/github/ahmedberrada/lob/service/SymbolWorker.java) |
| A write-ahead journal over `FileChannel`: checksummed frames, torn tail or corruption, snapshots, replay | [`JournaledEngine`](engine-journal/src/main/java/io/github/ahmedberrada/lob/journal/JournaledEngine.java), [`FrameReader`](engine-journal/src/main/java/io/github/ahmedberrada/lob/journal/FrameReader.java) |
| Synchronous replication over TCP: a deadline on every exchange, an authenticated protocol, fencing of a deposed primary | [`ReplicationClient`](engine-journal/src/main/java/io/github/ahmedberrada/lob/journal/ReplicationClient.java), [`ReplicaServer`](engine-journal/src/main/java/io/github/ahmedberrada/lob/journal/ReplicaServer.java) |
| Property tests against a second, deliberately naive engine: random commands must give exactly the same events | [`MatchingEnginePropertyTest`](engine-core/src/test/java/io/github/ahmedberrada/lob/core/MatchingEnginePropertyTest.java), [`ReferenceEngine`](engine-core/src/test/java/io/github/ahmedberrada/lob/core/ReferenceEngine.java) |
| Architecture rules as tests: no clock, randomness, thread, I/O or floating point in the core | [`ArchitectureTest`](engine-core/src/test/java/io/github/ahmedberrada/lob/core/ArchitectureTest.java) |

## Limits

- **Not a production venue.** It has never carried real orders, has had no external audit, and is not authorised as a
  trading venue. The [regulatory mapping](docs/compliance/regulatory-mapping.md) says which requirements have a control
  here and which do not.
- **Failover is manual.** Each command can be copied to a standby before it is acknowledged, and an operator promotes
  the standby with one command ([runbook](docs/operations/runbook.md#failing-over-to-the-standby)). Nothing promotes it
  automatically: that needs a consensus service, which is not built.
- **With a standby configured, losing it stops trading:** the venue halts rather than acknowledge with a single copy.
- **The journals are never split.** A restart reads them whole, so it takes longer as they grow, even though a snapshot
  spares replaying the commands before it.
- **Not tuned for low latency.** Commands and events are allocated on the heap, on the JVM's default collector, and
  there is no speed gate in CI.
- The performance figures come from one small shared cloud machine. They are orders of magnitude.

## Numbers

On 4 vCPUs of a shared cloud machine (Intel Xeon, 2.3 GHz), OpenJDK 21. Method, commands and caveats:
[performance](docs/performance.md).

| Measured | Result |
|---|---|
| Matching alone, one thread | 2.2 million commands/s, p50 191 ns, p99 1.8 µs, p99.9 3.3 µs |
| Cancel from the middle of a 10,000-order level, then re-entry | 150 ns (2,015 ns before the linked list) |
| Every command on disk before its acknowledgement, 64 clients | 63,797 commands/s with group commit, 5,855 with one flush per command |
| Whole venue over FIX, open loop | 12,000 requests/s, p99 87 ms |
| Whole venue over REST, open loop | 3,000 requests/s, p99 57 ms |

Matching is not the bottleneck: the disk is, then HTTP.

---

## Architecture

**The engine is a plain Java library. Spring Boot is only the access layer around it.**

```mermaid
flowchart LR
    client([HTTP client])
    member([FIX member])
    viewer([market data subscriber])

    subgraph api ["api (Spring Boot)"]
        ctrl[REST controllers]
    end

    subgraph fix ["fix-gateway (QuickFIX/J)"]
        gw[FixApplication]
    end

    subgraph md ["market-data"]
        pub[MarketDataPublisher]
    end

    subgraph service ["engine-service"]
        svc[MatchingService<br/>routes by symbol]
        w1[SymbolWorker AAPL<br/>one thread]
        w2[SymbolWorker MSFT<br/>one thread]
    end

    subgraph journal ["engine-journal"]
        j1[(journal AAPL)]
        j2[(journal MSFT)]
    end

    subgraph core ["engine-core (JDK only, no I/O)"]
        b1[(OrderBook AAPL)]
        b2[(OrderBook MSFT)]
    end

    standby([standby])

    client -->|JSON| ctrl --> svc
    member -->|FIX 4.4| gw --> svc
    svc --> w1
    svc --> w2
    w1 -->|1. append| j1
    w1 -->|2. match| b1
    w2 -->|1. append| j2
    w2 -->|2. match| b2
    j1 -.->|before the ack| standby
    j2 -.->|before the ack| standby
    w1 -.->|events, after the flush| gw
    w1 -.->|events, after the flush| pub
    pub -->|WebSocket, UDP| viewer
```

| Module | Responsibility | Depends on |
|---|---|---|
| `engine-core` | Order book, matching, commands and events, snapshots | the JDK |
| `engine-journal` | Write-ahead journal, recovery, replay tool, seals, replication | `engine-core` |
| `engine-service` | One writer thread and bounded queue per instrument, routing, throttles, credit limits | `engine-journal` |
| `fix-gateway` | FIX 4.4 order entry and drop copy | `engine-service`, QuickFIX/J |
| `market-data` | Level-2 feed built from the events, binary feed, trade publications | `engine-service` |
| `post-trade` | Clearing file, fees and transaction reports, computed from the journals | `engine-journal` |
| `api` | REST, OpenAPI, WebSocket, security, metrics; hosts the FIX gateway | the above, Spring Boot |
| `engine-bench` | JMH benchmarks and load tests | the engine modules, JMH, HdrHistogram |
| `analytics` | Python report on the post-trade files (standard library only) | |

The build fails if Spring reaches any module but `api` and `engine-bench` (`maven-enforcer`).

**Concurrency.** Two threads matching one book could break arrival order or fill the same quantity twice, so each
instrument has a single writer thread. Instruments never interact, so they run in parallel.

| Decision | Choice | Why |
|---|---|---|
| Prices | `long` ticks | `double` rounds and `BigDecimal` allocates on the hot path; conversion happens at the edge |
| Book sides | `TreeMap<Long, PriceLevel>` | Best price first, simple; no profile shows it above the journal |
| Order IDs and sequences | Assigned by the engine, per instrument | A replay gives the same IDs ([ADR-0002](docs/adr/0002-core-engine-model.md)) |
| Time | One UTC timestamp per command, taken at ingress and journaled | The engine reads no clock, so it is deterministic ([ADR-0003](docs/adr/0003-journal-and-recovery.md)) |
| Durability | One flush for the commands waiting together, before any acknowledgement | Same promise as one flush each, about 11 times the throughput at 64 clients ([ADR-0020](docs/adr/0020-group-commit.md)) |
| Overload | A full queue refuses at once | Predictable latency instead of unbounded queuing ([ADR-0004](docs/adr/0004-service-layer.md)) |
| Refusals | Typed events, not exceptions | A rejected order is a business outcome |

Class, sequence and thread diagrams: [design](docs/design.md). The 30 decision records are in [`docs/adr`](docs/adr/).

## What it does

- **Orders:** limit, market, stop, iceberg, hidden large-in-scale; GTC, DAY, IOC, FOK, post-only; cancel, replace and
  mass cancel; self-trade prevention.
- **Market phases:** continuous trading, call auctions, tick sizes, volatility interruptions.
- **Risk:** members and their traders, limits per order and position, credit limits, message throttles, kill switches.
- **Connectivity:** FIX 4.4 with drop copy, REST with OpenAPI, WebSocket and binary UDP market data.
- **Operations:** journal replay and audit, Prometheus metrics, traces, health probes, Helm chart, replication.
- **Regulation:** MiFID II controls mapped to the rules, order records, transaction report drafts, trade publications.

What each area leaves out is in the [roadmap](docs/ROADMAP.md). **Status: closed, December 2026.** Fixes and
dependency updates may still land.

## Tests

```bash
./mvnw verify       # build, tests and quality gates
./mvnw -pl engine-core,engine-journal,engine-service,market-data,post-trade -am -Pmutation verify   # mutation tests, slower
```

| What is tested | How |
|---|---|
| Matching | Exact event sequences (JUnit); random commands against the reference engine (jqwik) |
| Recovery | Either journal cut at any byte recovers exactly the complete commands; a separate JVM killed with SIGKILL; damaged files refused |
| Replication | A proxy that cuts, delays or stalls the link; a deposed primary refused; promotion from the standby's files |
| Concurrency | Concurrent clients on several instruments; full queues; failed writes; shutdown with commands queued |
| FIX | QuickFIX/J initiators over a socket: logon, fills on both sides, every reject code, resend after a disconnect |
| Market data | Subscribers joining under load rebuild the book with no gap; a UDP consumer losing one packet in five recovers |
| REST | Every outcome's status and reason; the OpenAPI document lists exactly the implemented endpoints |
| Rulebook | The 195 rules of the [rulebook](docs/rulebook/) are each cited by a test ([matrix](docs/compliance/rule-matrix.md)); the build fails otherwise |

The build requires 90% line and branch coverage in every module but `engine-bench` (JaCoCo), and CI an 80% mutation
score in the engine, market-data and post-trade modules (PIT).

## Documentation

| | |
|---|---|
| [Using the venue](docs/usage.md) | REST, FIX, security, feeds, journal replay, trade files, with commands |
| [Design](docs/design.md), [ADRs](docs/adr/) | Diagrams and the reasons for each decision |
| [Rulebook](docs/rulebook/) | What the venue does, rule by rule |
| [Interfaces](docs/interfaces/) | FIX, REST, feeds and file formats |
| [Operations](docs/operations/runbook.md) | Runbook, [metrics and alerts](docs/operations/observability.md) |
| [Security](docs/security/threat-model.md) | Threat model, [ASVS checklist](docs/security/asvs.md), [supply chain](docs/security/supply-chain.md) |
| [Performance](docs/performance.md) | Method, results, what they do not say |

Presentation of the project: [ahmedberrada.com/work/order-book](https://www.ahmedberrada.com/work/order-book).

## License

© 2026 Ahmed Berrada. All rights reserved. See [LICENSE](LICENSE).
