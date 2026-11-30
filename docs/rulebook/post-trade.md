# Rulebook: post-trade

After the trading day, the venue hands its trades to clearing and charges its members. Both are computed
from the journals, never from the running engine: the journals are the record (RS-006, RS-007), and a
computation that only reads them can be rerun, checked and corrected without touching trading. This
chapter defines the clearing trade file and the fees. Every rule ID is cited by tests through
`@Rulebook("PT-xxx")`. Design: [ADR-0019](../adr/0019-post-trade.md). Tool and file format:
[trade file](../interfaces/trade-file.md).

## Trades

**PT-001: Trade identity.** A trade is identified by its instrument and the event sequence number of its
`TradeExecuted` (`AAPL-42`). The identifier never changes: replaying the same journal gives the same
trades with the same identifiers (RS-009).

**PT-002: Two sides.** Every trade gives two records, one for the buyer and one for the seller, each with
its own member and order. The buyer is the taker if the aggressor side is `BUY`, and the maker otherwise.
A trade between two orders of one member gives two records for that member.

**PT-003: Liquidity.** Each record is marked with how its order took part in the trade:

- `TAKER`: the order that arrived and traded against the book (the aggressor of CT-001), including a
  released stop and an order whose replace made it trade;
- `MAKER`: the resting order it traded with;
- `AUCTION`: both orders of a trade of an uncross. A trade is part of an uncross if it follows an
  `AuctionPriceDetermined` and precedes the `PhaseChanged` of the same command (TP-003, AU-002). Trades
  later in that command, from stops released when trading continues, are `TAKER` and `MAKER`.

The taker and maker fields of an auction trade only follow the convention of AU-002; they say nothing
about who provided liquidity, so neither side is charged as a taker.

**PT-004: Price and notional.** A record carries the price in ticks, as the journal holds it, and in
currency: the ticks times the instrument's tick size. Its notional is the price in currency times the
quantity, computed exactly (no rounding).

**PT-005: Trade date.** The trade date is the UTC calendar date of the timestamp of the command that made
the trade (RS-006). The engine reads no clock (CT-015 needs it to be deterministic); the timestamp is the journal's.

## Fees

**PT-006: Schedule.** A fee schedule gives one rate per liquidity (`MAKER`, `TAKER`, `AUCTION`), in basis
points of the notional, and the number of decimal places of the currency. A rate may be negative: the
member is paid a rebate. A rate is between -100 and 100 basis points. Rates that differ only in trailing
zeros (`0.30`, `0.3`) are the same schedule and give the same output.

**PT-007: Fee of a record.** The fee of a record is its notional times the rate of its liquidity divided
by 10,000, rounded to the currency's decimal places, half to even. Each record is rounded once, on its
own; totals are sums of rounded fees, so a statement always equals the sum of its records.

## Checks and statements

**PT-008: Consistency.** The output is produced only from journals that agree with each other and only if
it balances; otherwise nothing is printed and the tool reports why.

- Every event batch belongs to the command of its sequence number, with the same timestamp, member and trader, and
  there is one batch per command: an event journal copied from another day or directory, or one that has
  not yet recorded every command's events (RS-007), is refused.
- For each trade date, the quantity bought equals the quantity sold and the notional bought equals the
  notional sold. Each trade gives one buy and one sell record, so this holds by construction; it is checked
  before anything is written so that a defect in the tool itself can never reach clearing.

**PT-009: Statement.** A member's statement gives, per trade date and instrument: the number of records,
the quantity and notional bought and sold, and the total fee. It is computed from the same records as the
trade file.

**PT-010: Read-only and repeatable.** Producing the trade file or a statement never writes to a journal.
The same journals and the same schedule always give byte-identical output.

## Transaction reports

A trading venue reports the transactions of its members that are not investment firms (MiFIR art. 26(5)), in the
form of RTS 22 (Delegated Regulation 2017/590). `lob-post-trade transactions` produces them from the journals and the
venue's reference data, `cancellations` and `corrections` cancel and correct those sent
([transaction reports](../compliance/transaction-reports.md)).

**TR-001: One report per reported side.** Each side of a trade gives one report, identified by the trade and the
side in capital letters and digits only, as the field allows: the symbol, the trade's event sequence in 19 digits,
then `B` or `S` (`PTX0000000000000000004S`); the trade alone is the venue's transaction ID. One report is written
for a member whose reference data does not mark it as an investment firm. An
investment firm reports its own transactions; the venue writes none for it.

**TR-002: Identifiers checked, or no report.** The venue's LEI and MIC, the instrument's ISIN and currency, and the
LEI of every member that traded come from the reference data and are checked against their standards (the LEI's and
the ISIN's check digits, ISO 10383, ISO 4217). The reference data name the instrument they describe, which must be
the journal's, and its symbol must be capital letters and digits only. If anything is missing or malformed, or a
member that traded has no LEI, nothing is written and the tool says why: no report goes out with an identifier the
regulator would reject.

**TR-003: What the venue knows, and nothing else.** A report carries the executing member's LEI, the venue as
submitting entity, the counterparty of the anonymous order book (the central counterparty's LEI if trades are
cleared, otherwise the venue's MIC), the trade's date and time to the microsecond, its quantity, price and currency,
the venue, the venue's trade ID and the instrument's ISIN. The member is its own buyer or seller: it is taken to
deal for its own account, the usual case of a member that is not an investment firm. The fields only a member
knows (its client, its decision makers, its trading capacity, the transmission of order indicator, the
short-selling and securities financing indicators and the like) are left out rather than guessed, and the tool
lists them on every run. Some are mandatory in ESMA's schema: what the tool writes is a draft, which becomes a
report that can be sent once the member's data is added. With no trade to report, no document is written.

**TR-004: Repeatable.** The same journals and reference data give byte-identical reports, in the order of the
trades, and producing them never writes to a journal (PT-010).

**TR-005: Execution and decision within the firm.** Each side of a trade carries the trader who entered its order
(MB-005). A reported side entered by a trader other than `0` names who executed it within the firm (RTS 22 field
59, `ExctgPrsn`), from the trader's reference data: a person, identified by a `CONCAT` code (nationality, birth date,
then the first five letters of the first name and of the surname, padded with `#`), a national identifier (`NIDN`)
or a passport number (`CCPT`), with the country of its branch (field 60); or an algorithm, by its code. If the
reference data mark the trader as taking the investment decision, the same person or algorithm is also the decision
maker within the firm (fields 57 and 58, `InvstmtDcsnPrsn`). A side of trader `0`, the member itself, leaves fields
57 to 60 out, as one of a trader not so marked leaves out 57 and 58; the tool lists them with the other fields left
out (TR-003). If a trader other than `0` of a reported member has no reference data, or its data are not exactly one
person or one algorithm with each code checked against its standard, nothing is written and the tool says why, as
for TR-002. A person's code is personal data: messages name the member's and the trader's IDs, never the code.

**TR-006: Cancellation of a report sent.** A report sent is cancelled by a `Cxl` record (RTS 22 field 1, `CANC`)
naming its transaction reference number, its executing entity and its submitting entity as the report gave them
(RTS 22 art. 15). The reference is formed from the journal alone (TR-001), never from reference data, so the same
journals always give it, and a cancellation is computed from the journals and the reference data the report was sent
with, from a list of references. Only a reference of a report those data give can be cancelled: if a line of the list
names no such report, or names one already listed, or the list names none, nothing is written and the tool says why,
naming the line; it repeats the line only if it has the form of a reference, never anything else it was given. The
cancellations come in the order of the trades, whatever the order of the list (TR-004).

**TR-007: Correction.** A report found wrong after it was sent, through reference data corrected since, is corrected
by its cancellation followed by a new report under the same reference: for each listed reference, in the order of
the trades, the `Cxl` of the report as sent (TR-006), then the `New` the journals and the corrected reference data
give. The corrected data are checked as for a new report (TR-002, TR-005), and a member they mark as an investment
firm gets only the cancellation: it reports for itself (TR-001). A report never sent is not corrected; it is
reported (TR-001).
