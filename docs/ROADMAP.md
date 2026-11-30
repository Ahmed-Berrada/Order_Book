# Roadmap

The goal is a matching engine built to the technical standards a regulated trading venue must meet,
with every claim backed by code, a test and a document.

A personal project cannot be an authorised venue: that requires an MTF licence under MiFID II, or a
Regulation ATS filing in the US. What it can do is **implement the technical controls those regimes
require and document them against the actual rules**, the way exchange-technology vendors do. The
reference regime is **EU MiFID II / MiFIR**; a US mapping follows in phase 7.

Principles: correctness before speed; determinism (same input journal, same output); every control
traceable to a rule; every performance number measured and reproducible.

> This roadmap replaces the original step numbering of ADR-0001. The persistence work moved before the
> API, because nothing in a trading system is real until it survives a crash.

## Phases

| # | Phase | Content | Status |
|---|---|---|---|
| 0 | Foundations | Maven multi-module, wrapper, CI, enforced module boundary, ADR-0001 | ✅ |
| 1 | Core engine | Rulebook, LIMIT / MARKET / cancel, scenario tests, jqwik invariants, reference model, JaCoCo / PIT / ArchUnit gates | ✅ |
| 2 | Durability & audit | Write-ahead command journal (CRC, sequence), snapshots, crash recovery proof, event store, µs timestamps (RTS 25), replay tool | ✅ |
| 3 | Connectivity | Single writer per symbol service (`engine-service`); REST API + OpenAPI; FIX 4.4 order entry (QuickFIX/J) with conformance suite and drop copy, mass cancel (`35=q`) and each instrument's trading status (`35=h`, FS-001, FS-002); WebSocket level-2 market data; ITCH-style binary feed over UDP with TCP retransmission and snapshots | ✅ |
| 4 | Venue functionality | **4a ✅** IOC, FOK, post-only; cancel/replace priority rules ([order types](rulebook/order-types.md)). **4b ✅** iceberg orders ([iceberg orders](rulebook/iceberg-orders.md)). **4c ✅** stop and stop-limit orders ([stop orders](rulebook/stop-orders.md)). **4d ✅** self-trade prevention ([self-trade prevention](rulebook/self-trade-prevention.md)). **4e ✅** trading phases and call auctions ([trading phases](rulebook/trading-phases.md)). **4f ✅** tick-size regime (RTS 11, [tick sizes](rulebook/tick-size-regime.md)), [DAY orders](rulebook/day-orders.md), [volatility interruptions](rulebook/volatility-interruptions.md) (RTS 7); order-to-trade ratio, throttles and the kill switch (RTS 9) move to phase 5, with members | ✅ |
| 5 | Pre-trade risk & members | **5a ✅** members in the engine and journal, per-instrument limits (quantity, notional, price collar, open orders, position), kill switch, ownership of cancels ([members and risk](rulebook/members-and-risk.md)). **5b ✅** ingress throttles: a message rate per member and a live order-to-trade limit per member, instrument and UTC day, with cancels never refused (OE-008, OE-009, ADR-0021). **5c ✅** mass cancel by the member, one instrument or all, REST and FIX `35=q` (RK-006, ADR-0022). **5d ✅** a member's own message-rate and order-to-trade limits, value by value over the venue's (OE-010). **5e ✅** instruments a member is restricted from: orders and replaces refused before the instrument, cancels accepted (RK-007). **5f ✅** a venue-wide credit limit per member: open orders, parked stops and positions across every instrument, checked before the instrument at the prices of the moment, with reservations so concurrent orders are checked against each other (RK-008). **5g ✅** traders under members: a trader is a second argument of the engine next to the member, trader `0` being the member itself; its own limits after the member's, its own position and kill switch, its mass cancel and ownership of its orders; journal format 10 and the order records name it; REST users, tokens and `X-Trader-Id`, one FIX session per trader, all of a member's sessions in its self-trade group (MB-005 to MB-008, RK-009 to RK-013, AC-016, ADR-0027). **5h ✅** the RTS 22 fields 57 to 60 from the traders' long codes: each side's trader in the trade records, a person (`CONCAT`, `NIDN` or `CCPT`, with the country of its branch) or an algorithm per trader in the reporting data, checked, never in a message; execution within the firm for every trader other than `0`, the investment decision where the trader takes it; no report while a trader that traded has no data (TR-005, [transaction reports](compliance/transaction-reports.md)). Later: a kill switch per session, per-trader credit limits and throttles | ⏳ |
| 6 | Performance | **6a ✅** `engine-bench` (JMH and an HdrHistogram latency run), O(1) cancel, [`docs/performance.md`](performance.md), Disruptor / Aeron evaluated and deferred ([ADR-0016](adr/0016-performance-and-the-queue.md)). **6b ✅** group commit: one device flush for the commands waiting together, the venue's default, about 11 times the durable throughput at 64 clients (ADR-0020). **6c ✅** end-to-end load test over REST, open loop: about 3,000 requests a second on 4 vCPUs, the limit in HTTP handling; with authentication, the same once verified credentials are remembered (AC-012; about 50 a second with bcrypt on every request) ([performance](performance.md)). **6d ✅** end-to-end load test over FIX, two sessions, open loop: about 12,000 requests a second with a p99 under 0.1 s, the limit now the instrument's thread, which sheds load with `OVERLOADED` beyond about 16,000 ([performance](performance.md)). **6e ✅** reports on a publisher thread per instrument: the instrument's thread only journals and matches, about 20% more per instrument for about a third more CPU (ADR-0026). Later: primitive maps, GC comparison | ⏳ |
| 7 | Regulatory evidence | **7a ✅** generated [rule matrix](compliance/rule-matrix.md) (rule → chapter → tests, checked by the build), [regulation-to-rules mapping](compliance/regulatory-mapping.md) with honest gaps, order-record export ([RTS 24 fields](compliance/order-records.md)). **7b ✅** surveillance alerts (MAR art. 16): wash trades, spoofing and layering, excessive cancellation, from the order records ([analytics](analytics.md#surveillance)). **7c ✅** RTS 22 transaction reports drafted as ISO 20022 `auth.016`, for members that are not investment firms, from the journals and the venue's reference data, identifiers checked, member-only fields left out rather than guessed (TR-001 to TR-004, [transaction reports](compliance/transaction-reports.md)). Fields 57 to 60 from the traders' reference data came with 5h (TR-005). Later: the member's client and decision-maker data, report cancellations, post-trade transparency deferrals, real-time surveillance and more patterns (marking the close, momentum ignition), US mapping depth | ⏳ |
| 8 | Security & supply chain | **8a ✅** access control for REST (HTTP Basic, roles, member binding) and FIX (Logon password), fail-closed start-up ([access control](rulebook/access-control.md), ADR-0017); CodeQL, dependency review, Dependabot, CycloneDX SBOM, release workflow with signed provenance ([supply chain](security/supply-chain.md)); [STRIDE threat model](security/threat-model.md), [ASVS self-assessment](security/asvs.md). **8b ✅** lockout of repeated failed logins, REST and FIX, per name and source address (AC-009). **8c ✅** TLS for REST and FIX, mutual TLS for FIX, and a venue that will not start with a port open beyond loopback in clear (AC-010, AC-011). **8d ✅** verified REST credentials remembered as a keyed HMAC, so bcrypt runs once per user, not once per request (AC-012). **8e ✅** sealed command journals: Ed25519 signatures over the journal's SHA-256, checked at start-up and by `JournalVerify` (RS-013, ADR-0024). **8f ✅** with mutual TLS, a member's certificate must name its CompID, so one member cannot log on as another (AC-013). **8g ✅** bearer tokens from an OpenID Connect provider for REST, beside Basic users: signature (asymmetric only), issuer, audience and expiry checked, roles and member from the token's claims (AC-014). **8h ✅** a REST caller acts only for a member configured in `lob.members`: users, tokens and `X-Member-Id` alike (AC-015). Later: an operator console signing in through the provider | ⏳ |
| 9 | Operations & resilience | **9c ✅** OpenTelemetry traces, one span per REST command with its journal sequence, and `lob_request_seconds` (ADR-0023). **9a ✅** Micrometer / Prometheus metrics, health probes (readiness down while an instrument is halted), alerts and a Grafana dashboard ([observability](operations/observability.md)); [runbook](operations/runbook.md); one writer per journal directory (RS-011); restart-and-compare soak test; container image, compose stack and Helm chart; primary/standby design with replicated journal, group commit, RPO 0 and RTO target (ADR-0018). **9b ✅** chaos tests of the whole venue in a second JVM: `kill -9` while clients trade loses no acknowledged order, a full journal disk halts only its instrument (RS-012). **9e ✅** synchronous replication of the command journal to a standby before any acknowledgement (RPO 0), halt without it, manual promotion with term fencing (RS-014 to RS-016, ADR-0025). **9f ✅** the replication link over mutual TLS, the standby's certificate checked for its host; a clear link beyond loopback only when stated (RS-017). Later: automatic failover with a consensus lease, replicated snapshots | ⏳ |
| 10 | Post-trade & analytics *(optional)* | **10a ✅** clearing trade file and maker/taker/auction fees computed from the journals, with member statements and a balance check ([post-trade](rulebook/post-trade.md), ADR-0019, [trade file](interfaces/trade-file.md)). **10b ✅** Python market-microstructure analytics: daily summary, fee revenue, trade sizes, realized volatility, price impact, order-to-trade ratio ([analytics](analytics.md)). Out of scope: option chains (a new product type, ADR-0019) | ✅ |

## Phase exit criteria

- **1:** every rulebook rule cited by a test; property tests at 1,000 tries; JaCoCo ≥ 90 %; PIT ≥ 80 %.
- **2:** `kill -9` at any point loses no acknowledged order; replay rebuilds the book at any sequence number.
- **3:** an external FIX client connects, trades, and recovers after a disconnect.
- **4:** the rulebook covers auctions and trading phases, with rule IDs traced to tests.
- **5:** no order breaching a limit ever reaches the book (property-tested).
- **6:** published, reproducible latency and throughput with a CI regression gate.
- **7:** compliance matrix complete for the targeted RTS articles.
- **8:** signed release with SBOM and provenance; no high-severity findings open.
- **9:** tested failover within the RTO; 24 h soak with no memory growth or latency drift.

## Documentation set (target)

```
docs/
├── adr/            one record per significant decision
├── rulebook/       matching rules, auctions, trading phases, order types (rule IDs)
├── interfaces/     FIX rules of engagement, market data spec, OpenAPI
├── compliance/     EU and US matrices, record formats, report samples
├── security/       threat model, access control, SBOM policy
├── operations/     runbooks, SLOs, DR plan
└── performance.md  methodology and results
```
