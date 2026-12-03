# Trade publications

What the venue publishes of each trade after it happens (MiFIR art. 6 and 7, RTS 1), where, and the audit file of
those publications. Rules: [post-trade transparency](../rulebook/post-trade-transparency.md) (TT-001 to TT-010);
design: [ADR-0029](../adr/0029-post-trade-transparency.md).

## Where

| Channel | What it carries | When |
|---|---|---|
| [WebSocket](market-data-websocket.md) and [binary](market-data-binary.md) feeds | each trade's price, quantity and aggressor side, in the update of its command | at once; a large-in-scale trade never (TT-006) |
| [`GET /api/v1/instruments/{symbol}/trades`](rest-api.md#get-apiv1instrumentssymboltradessince) | every field below | from its publication time (TT-003, TT-005) |
| `TransparencyTool publications` | every field below, as CSV | after the fact, from the journals (TT-009) |

## Fields (RTS 1 Annex I Table 2)

| RTS 1 field | Here | Source |
|---|---|---|
| Trading date and time | `tradeTime` / `trade_time_utc`, UTC to the microsecond | the command's journal timestamp (RS-006) |
| Instrument identification code type | `instrumentIdType`: `ISIN`, or `SYMBOL` when the venue has no ISIN (not accepted by RTS 1) | configuration |
| Instrument identification code | `instrumentId` | configuration, or the symbol |
| Price | `price`, a decimal | the journal's ticks times the tick size |
| Price currency | `currency` (ISO 4217) | configuration (default `EUR`) |
| Quantity | `quantity`, in shares | the journal |
| Venue of execution | `venue`: the venue's MIC | configuration |
| Publication date and time | `publicationTime` / `publication_time_utc` | the trade time, or the end of its deferral (TT-005) |
| Transaction identification code | `transactionId`: symbol and 19-digit event sequence, as in RTS 22 (TR-001) | the journal |
| Flags (Table 3) | `flags`: `LRGS` for a deferred trade, otherwise none (TT-008) | thresholds |

Not given: the price notation (always a monetary value) and the notional of other asset classes; the venue
publishes shares only.

## The audit file

```bash
./mvnw -q install -DskipTests
CP=engine-core/target/engine-core-0.1.0-SNAPSHOT.jar:engine-journal/target/engine-journal-0.1.0-SNAPSHOT.jar:engine-service/target/engine-service-0.1.0-SNAPSHOT.jar:market-data/target/market-data-0.1.0-SNAPSHOT.jar
java -cp "$CP" io.github.ahmedberrada.lob.marketdata.transparency.TransparencyTool publications data/AAPL \
  --tick-size 0.01 --mic XLOB --isin US0378331005 --currency EUR \
  --large-in-scale 400000:MINUTES_60,800000:MINUTES_120,1500000:END_OF_DAY \
  --time-zone UTC --trading-day-end 16:30 --date 2026-12-03 \
  --from 2027-04-01 --large-in-scale 500000:MINUTES_60,1000000:MINUTES_120,2000000:END_OF_DAY
```

The options are those of the venue's `lob.transparency` for the instrument; `--date` keeps the trades made public
on that date in the venue's time zone, deferred trades of the day before included. Without `--isin`, the symbol;
without `--large-in-scale`, every trade at once. Each of the venue's dated changes (`lob.transparency.changes`,
TT-007) is a `--from <date>`, followed by what it changes: `--large-in-scale`, `--time-zone`, `--trading-day-end`;
what it leaves out stays as before it. A trade is written with the settings in force at its trade time, as the venue
published it. `--tick-size`, `--mic`, `--isin`, `--currency` and `--date` hold for every date, so come before the
first `--from`.

```
publication_time_utc,trade_time_utc,transaction_id,instrument_id_type,instrument_id,price,currency,quantity,venue,flags
2026-12-02T15:00:00.000007Z,2026-12-02T15:00:00.000007Z,AAPL0000000000000000004,ISIN,US0378331005,100.00,EUR,10,XLOB,
2026-12-03T12:00:00.000000Z,2026-12-02T15:00:00.000008Z,AAPL0000000000000000006,ISIN,US0378331005,100.00,EUR,15000,XLOB,LRGS
```

Rows are in the order the trades became public, then by trade; `flags` holds the flags separated by spaces. The
same journals and options give byte-identical output; the tool never writes to a journal. Exit codes: `0`; `1` an
unreadable or incomplete journal (RS-007); `2` a usage error, a malformed MIC, ISIN, currency or thresholds
included, and changes out of date order (TT-010).
