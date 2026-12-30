# Design

How the classes fit together. The reasons are in the [architecture decision records](adr/), the behaviour in the
[rulebook](rulebook/).

## Design patterns

| Pattern | Where | Why |
|---|---|---|
| **Single Writer** (LMAX-style) | `SymbolWorker`: one thread owns one `OrderBook` | No locks and no races on the critical path. The result is deterministic. |
| **Command → Events** | `MatchingEngine.process(Command) : List<Event>` | One input and one output, with no hidden side effects. Tests read as "given these orders, expect these events". Replay follows from it. |
| **Algebraic data types** (sealed interfaces + records) | `Command`, `Event` | Java 21 `switch` pattern matching is **exhaustive**: forgetting to handle a case is a compile error. |
| **Router** | `MatchingService` sends a command to the `SymbolWorker` that owns its symbol | Keeps concurrency out of the domain. |
| **Write-ahead log + snapshots** | `JournaledEngine`: journal the command, then process it | Crash recovery is a replay. The same mechanism serves audit and debugging. |
| **Observer** | `EventListener`: the FIX gateway, the market-data publisher and the throttles read each command's events on the instrument's publisher thread, after the flush | The matching thread waits for none of them; a listener that throws is logged and changes nothing. |
| **Adapter** (light hexagonal) | `api` and `fix-gateway` translate HTTP, FIX and decimal prices to and from core commands and ticks | The domain stays independent of the transport. |

**Left out on purpose:** a Strategy for the matching algorithm (there is only one: price-time), full hexagonal ports,
Kafka, a database, and the LMAX Disruptor. None has a benchmark or a requirement that justifies it
([ADR-0016](adr/0016-performance-and-the-queue.md)).

## Class diagram: the matching core

The main types only: [`Command`](../engine-core/src/main/java/io/github/ahmedberrada/lob/core/Command.java) and
[`Event`](../engine-core/src/main/java/io/github/ahmedberrada/lob/core/Event.java) also permit stop orders, replaces,
trading phases, member and trader controls, and their events.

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
        long displayedQuantity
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
        -TreeMap~Long, ParkedStop~ parkedStops
        -TradingPhase phase
        -long nextOrderId
        -long nextSequence
        +process(Command, memberId, traderId) List~Event~
        +snapshot() EngineSnapshot
    }
    class Instrument {
        <<record>>
        String symbol
        long maxOrderQuantity
        long maxPriceTicks
        List~TickBand~ tickBands
        long volatilityBandBps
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
        -Order head
        -Order tail
        -Order hiddenHead
        -Order hiddenTail
        -long totalQuantity
        -long displayedQuantity
    }
    class Order {
        -long orderId
        -Side side
        -long priceTicks
        -long remainingQuantity
        -long displayed
        -Order previous
        -Order next
    }

    MatchingEngine --> Instrument
    MatchingEngine --> OrderBook
    MatchingEngine ..> Command : consumes
    MatchingEngine ..> Event : emits
    OrderBook "1" *-- "*" PriceLevel
    PriceLevel "1" o-- "*" Order : FIFO, linked through previous and next
```

A price level is an intrusive doubly linked list: the links are fields of `Order`, so an order found by its ID unlinks
itself in constant time. A second list per level holds the orders hidden under the large-in-scale waiver, which trade
after the displayed ones.

## Sequence diagram: `POST /orders`

With the default `GROUP` policy: one flush for the commands waiting together, and nothing leaves the venue before it
([ADR-0020](adr/0020-group-commit.md)).

```mermaid
sequenceDiagram
    autonumber
    actor C as Client
    participant Ctl as OrderController
    participant Svc as MatchingService
    participant W as SymbolWorker (lob-AAPL thread)
    participant J as JournaledEngine
    participant P as Publisher (lob-AAPL-publish thread)

    C->>Ctl: POST /api/v1/instruments/AAPL/orders {side, type, price, quantity}
    Ctl->>Ctl: validate JSON, convert price to ticks (OE-002)
    Ctl->>Svc: submit("AAPL", LimitOrder)
    Svc->>W: enqueue : CompletableFuture
    Note over Ctl: servlet thread released
    loop each command waiting (up to 256)
        W->>J: process(command)
        J->>J: append to commands.journal, then match
    end
    W->>J: sync()
    J->>J: one fsync, copy to the standby if there is one, append events
    W->>P: outcomes of the group
    P->>P: listeners: FIX reports, market data, throttles
    P-->>Ctl: complete future
    Ctl-->>C: 201 Created {orderId, status, trades}
```

## Thread model

```mermaid
flowchart LR
    T1[Tomcat thread 1] --> R{MatchingService<br/>route by symbol}
    T2[Tomcat thread 2] --> R
    T3[Tomcat thread N] --> R
    R --> Q1[[queue AAPL]] --> W1[AAPL writer] --> B1[(Book AAPL)]
    R --> Q2[[queue MSFT]] --> W2[MSFT writer] --> B2[(Book MSFT)]
```

Many request threads feed one bounded queue per symbol. A queue has exactly one consumer, so each book is mutated by a
single thread and never needs a lock. Each instrument has a second thread that reports: it runs the listeners and
completes the futures, in order ([ADR-0026](adr/0026-publisher-thread.md)).
