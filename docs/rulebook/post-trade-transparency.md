# Rulebook: post-trade transparency

A trading venue makes public the price, volume and time of every transaction in shares it executes, as close to
real time as is technically possible (MiFIR art. 6, RTS 1 art. 14: within one minute for equities); a transaction
that is large compared with the instrument's normal market size may be published later (MiFIR art. 7, RTS 1
art. 15, Annex II Table 4). This chapter defines what the venue publishes of each trade, when, and where. Every rule
ID is cited by tests through `@Rulebook("TT-xxx")`. Design: [ADR-0029](../adr/0029-post-trade-transparency.md);
formats: [REST API](../interfaces/rest-api.md#get-apiv1instrumentssymboltradessince) and
[trade publications](../interfaces/trade-publications.md). Not legal advice: the
[regulatory mapping](../compliance/regulatory-mapping.md) says what is covered and what is not.

## What is published

**TT-001: Every trade, with the fields of RTS 1.** Each trade (each `TradeExecuted`, an uncross's included) is
published once, with: its transaction identification code (TT-002); the trading date and time, the journal
timestamp of the command that made it, in UTC to the microsecond (RS-006, RTS 25); the instrument's ISIN, or its
symbol if the venue has none for it, marked `SYMBOL` (RTS 1 accepts only an ISIN: a gap, said so); the price in
the instrument's currency, and that currency; the quantity, in shares; the venue's MIC; the publication date and
time; and the flags of TT-008. Nothing else: no member, trader, order or aggressor side.

**TT-002: Transaction identification code.** A trade is identified by its instrument's symbol followed by its event
sequence in 19 digits (`AAPL0000000000000000042`), the code its RTS 22 reports give as the venue's transaction ID
(TR-001). It is formed from the journal alone, so replaying the same journal gives the same code (RS-009), and the
publication of a trade and its transaction reports name it the same way.

**TT-003: At once, unless large in scale.** A trade below the instrument's large-in-scale thresholds is published
in the update of the command that made it, on the level-2 feeds (MD-002, BF-001), and on the trades endpoint, with
its trade time as publication time. It has no flag.

## Large in scale

**TT-004: Large-in-scale thresholds.** An instrument may have up to three thresholds, each a minimum value of a
trade in its currency with a deferral: 60 minutes, 120 minutes or the end of the trading day (RTS 1 Annex II
Table 4). The value of a trade is its price times its quantity, exactly. A trade worth at least a threshold (a value
equal to it reaches it) has the deferral of the highest threshold it reaches, and is flagged `LRGS`. The thresholds
are those of the instrument's band of average daily turnover, which the operator configures: the venue neither
computes the turnover nor carries Table 4. An instrument without thresholds has every trade published at once.

**TT-005: When a deferred trade is published.** From the trade's timestamp and the venue's calendar alone:

- `MINUTES_60`, `MINUTES_120`: 60 or 120 minutes after the trade, to the microsecond, even when that is after the end
  of the trading day (a deferral is the latest time allowed, never stretched);
- `END_OF_DAY`: the end of the trading day of the trade, in the venue's time zone; a trade less than two hours
  before that end, after it, or on a day that is not a trading day, at noon of the next trading day.

Trading days are Monday to Friday, each ending at the configured time in the venue's time zone. The calendar has no
public holidays: a holiday on a weekday counts as a trading day.

**TT-006: Never before its time.** A deferred trade is left out of the updates of the level-2 feeds, WebSocket and
binary alike; the change it makes to the book is published as any other (MD-006), since the book is pre-trade data
published in real time. The trades endpoint serves a publication only once the venue's time is past its publication
time, read from the venue's clock (the `TimeSource` that stamps commands), never computed from the time of a request
or of a restart. The venue's clock is one for every instrument and the endpoint, and never goes back: it is the
highest reading of the system clock so far, held while the system clock is stepped back (NTP) until it catches up. So
no command is stamped before a time the endpoint has already served, and a follower of `next` misses no trade. Nothing else the venue makes public shows a trade's price or quantity: books, instruments and
order status do not (ADR-0029 §4).

**TT-007: Kept across a restart, and across a change of settings.** The publications are derived from the event
journals: when the venue starts, it reads each instrument's event journal up to the commands its recovered state
includes, then follows new commands. A trade deferred before a restart is published at its time after it, with the
same content (TT-002). The thresholds and the calendar (time zone, end of the trading day) are versioned: the
settings configured first are in force since forever, and each dated change from the start of its date, in the
venue's time zone before it. A trade is published with the settings in force at its trade time, so a change, ESMA's
annual recalibration of the thresholds for one, applies to the trades from its date and leaves those before it as
they were published, or are due to be, across any restart. A change is added with a date after the last trade, never
by editing settings already in force: editing them would change what was published. The ISIN, the currency and the
MIC are not versioned.

## Flags

**TT-008: Flags the venue sets.** Of the flags of RTS 1 Annex I Table 3, the venue sets `LRGS` on a trade whose
publication was deferred (TT-004), and no other:

- `CANC` and `AMND`: a trade, once executed, is never cancelled or amended (the engine has no trade bust); a
  correction would be a new command and a new trade;
- `BENC`, `ACTX`, `NPFT`, `RFPT`, `NLIQ`, `OILQ`, `PRIC`, `SDIV`, `RPRI`, `DUPL`, `TNCP`: they describe negotiated,
  benchmark, agency-cross, non-price-forming or off-venue transactions, or publications by an APA or a systematic
  internaliser; every trade here is an on-book trade of an anonymous order book;
- `ALGO`: the venue does not know at the time of the trade whether a member's order came from an algorithm (the
  traders' reference data say so only for transaction reports, TR-005): a gap, said so.

## Audit and configuration

**TT-009: Audit file.** `TransparencyTool publications` writes every publication of an instrument from its journals,
as CSV, in the order they became public, optionally those of one date in the venue's time zone. It takes the same
settings as the venue, dated changes included (`--from`), so it shows what the venue published. It never writes to
a journal, and the same journals and options always give byte-identical output.

**TT-010: Settings checked.** The venue does not start if a transparency setting is wrong: a MIC that is not four
capital letters or digits (ISO 10383), an ISIN whose check digit fails (ISO 6166), a currency that is not three
capital letters (ISO 4217), an instrument that is not listed or is configured twice, a threshold that is not
positive, thresholds that do not increase with their deferrals, a trading day ending before 02:00, or dated changes
(TT-007) without a date, not in date order, on the same date twice, naming an instrument twice, or coming into force
before the change dated before them (changes a day apart, the time zone moved more than 24 hours east). The tool
refuses the same options as a usage error.
