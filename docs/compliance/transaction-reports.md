# Transaction reports

Investment firms report each transaction to their regulator (MiFIR art. 26); a trading venue reports those of its
members that are not investment firms (art. 26(5)), in the form of RTS 22 (Delegated Regulation 2017/590), as an
ISO 20022 `auth.016.001.01` document. `lob-post-trade transactions` drafts those reports from an instrument's
journals and the venue's reference data: everything the venue holds, checked, with the fields only the member
knows left out, some of which ESMA's schema requires. A draft becomes a report that can be sent once the member's
data is added. `cancellations` and `corrections` cancel reports already sent, and correct them. This page says what
they contain, and what they do not. Not legal advice; see [the regulatory mapping](regulatory-mapping.md) and the
rules TR-001 to TR-007 in [post-trade](../rulebook/post-trade.md).

## Running it

```bash
./mvnw -q install -DskipTests
CP=engine-core/target/engine-core-0.1.0-SNAPSHOT.jar:engine-journal/target/engine-journal-0.1.0-SNAPSHOT.jar:post-trade/target/post-trade-0.1.0-SNAPSHOT.jar
java -cp "$CP" io.github.ahmedberrada.lob.posttrade.PostTradeTool \
  transactions <data-directory>/AAPL --tick-size 0.01 --reporting reporting.properties > AAPL-rts22.xml
```

`reporting.properties` holds the reference data the journals do not:

```properties
venue.lei=5299000VENUE0000LB98          # the venue: submitting entity
venue.mic=XLOB                          # the venue's MIC
# venue.ccp-lei=...                     # if trades are cleared: the counterparty of every member
instrument.symbol=AAPL                  # the journal must be this instrument's
instrument.isin=US0378331005
instrument.currency=USD
member.1.lei=5299000MEMBER1AAAA33
member.2.lei=5299000MEMBER2BBBB58
member.2.investment-firm=true           # reports itself: the venue writes nothing for it
# member.1.trader.7.person=FR19800913JEAN#DUPON   # trader 7 of member 1 is a person (field 59) ...
# member.1.trader.7.scheme=CONCAT       # ... under this scheme: CONCAT, NIDN or CCPT
# member.1.trader.7.country=FR          # ... in a branch in this country (field 60)
# member.1.trader.7.investment-decision=true      # ... who also takes the investment decision (fields 57, 58)
# member.1.trader.8.algo=VWAP2          # trader 8 of member 1 is an algorithm
```

A trader other than `0` that trades for a member reported here needs its line: a person (`person`, `scheme`,
`country`) or an algorithm (`algo`), exactly one; `investment-decision` is `false` unless given. Trader `0` is the
member itself and has none (TR-005). Person codes are personal data: keep the file as such, and the tool's
messages never repeat them.

The XML goes to standard output only once every identifier has been checked, every trader that traded has its
reference data, and the trades balance (TR-002, TR-005, PT-008); exit code `1` otherwise, with the reason. Standard error lists the fields left out (TR-003).

## Cancelling and correcting a report sent

A report is cancelled by its transaction reference number (field 2) and executing entity (field 4), which must be
those of the report sent (RTS 22 art. 15). The reference is formed from the journal alone, the symbol, the trade's
event sequence and the side (TR-001), so the same journals give the same references on every run, and the tool
recomputes the reports sent from the journals and the reference data they were sent with:

```bash
# references.txt (UTF-8, with or without a byte order mark): one transaction reference number per line;
# blank lines and lines starting with # are ignored
java -cp "$CP" io.github.ahmedberrada.lob.posttrade.PostTradeTool cancellations <data-directory>/AAPL \
  --tick-size 0.01 --reporting reporting-as-sent.properties --references references.txt > AAPL-cancel.xml
java -cp "$CP" io.github.ahmedberrada.lob.posttrade.PostTradeTool corrections <data-directory>/AAPL \
  --tick-size 0.01 --reporting reporting.properties --submitted reporting-as-sent.properties \
  --references references.txt > AAPL-correct.xml
```

- `cancellations` writes one `Cxl` per listed reference, with the executing and submitting entities of the report
  as sent (TR-006).
- `corrections` writes, per listed reference, the `Cxl` of the report as sent with `--submitted` (by default the
  `--reporting` data), then the `New` from the corrected `--reporting` data, under the same reference (TR-007). A
  member that the corrected data mark as an investment firm gets only the `Cxl`. This is how a report is corrected
  once reference data are fixed: a wrong LEI, a trader's code, a trader newly marked as the decision maker.
  Standard error lists the fields left out of the listed reports reported anew, not of the journal's other trades
  (TR-003).

Both come in the order of the trades, whatever the order of the list, so the same journals, data and list give the
same bytes (TR-004). A reference that names no report of the data as sent (another instrument's, a side of an
investment firm, a mistyped one), a reference listed twice, or an empty list writes nothing and exits `1`, naming the
line. The tool repeats a listed line only if it has the form of a reference: a line pasted by mistake, a person's
code for one, is never echoed (TR-005).

## Fields

| RTS 22 field | In the report | From |
|---|---|---|
| 1 Report status | `New`; `Cxl` to cancel a report sent, with fields 2, 4 and 6 only | `transactions`, `corrections`; `cancellations`, `corrections` (TR-006, TR-007) |
| 2 Transaction reference number | `TxId`: the symbol, the trade's sequence in 19 digits, `B` or `S` (capitals and digits only) | the journal (PT-001) |
| 3 Trading venue transaction ID | `TradPlcMtchgId`: the symbol and the trade's sequence in 19 digits | the journal |
| 4 Executing entity | `ExctgPty`: the member's LEI | reference data |
| 5 Investment firm covered by MiFID | `InvstmtPtyInd`: `false` | only such members are reported |
| 6 Submitting entity | `SubmitgPty`: the venue's LEI | reference data |
| 7, 16 Buyer, seller | the member's LEI on its own side, as dealing for its own account; on the other, the CCP's LEI if cleared, else the venue's MIC (an anonymous book) | reference data |
| 28 Trading date time | `TradDt`, UTC to the microsecond | the command's timestamp (RS-006) |
| 30 Quantity | `Qty/Unit`, in lots | the journal |
| 33, 34 Price, currency | `Pric/Pric/MntryVal/Amt` and its `Ccy` | the journal and the tick size; reference data |
| 36 Venue | `TradVn`: the venue's MIC | reference data |
| 41 Instrument | `FinInstrm/Id`: the ISIN | reference data |
| 57 Investment decision within firm | `InvstmtDcsnPrsn`: the trader's `Prsn/Othr` (`Id`, `SchmeNm`) or `Algo`, only if it is marked `investment-decision=true`; else left out | the journal (the side's trader) and the trader's reference data (TR-005) |
| 58 Country of the branch of the decision maker | `InvstmtDcsnPrsn/Prsn/CtryOfBrnch`, for a person | the trader's reference data |
| 59 Execution within firm | `ExctgPrsn`: the trader's `Prsn/Othr` (`Id`, `SchmeNm`: `Prtry` `CONCAT`, or `Cd` `NIDN` or `CCPT`) or `Algo`; left out for trader `0` | the journal and the trader's reference data (TR-005) |
| 60 Country of the branch of the executor | `ExctgPrsn/Prsn/CtryOfBrnch`, for a person | the trader's reference data |

## Not in the reports

The venue does not hold these, and the reports leave them out rather than guess (TR-003). A member must supply them
before the reports go to the regulator:

- the member's client, where it acts for one: the buyer or seller is then the client, not the member (fields 7 to 11,
  16 to 20);
- the buyer's and seller's decision makers (fields 12 to 15, 21 to 24);
- the transmission of order indicator and the transmitting firms (fields 25 to 27; field 25 is mandatory);
- its trading capacity (field 29, mandatory: dealing on own account, matched principal, or any other);
- the country of the branch membership (field 37);
- who decided and who executed within the firm (fields 57 to 60) for the sides entered by the member itself
  (trader `0`), and who decided (57, 58) for those of a trader not marked `investment-decision=true` (TR-005);
- the waiver, short-selling, OTC post-trade and commodity derivative indicators (fields 61 to 64);
- the securities financing transaction indicator (field 65, mandatory).

## Known limits

- **A draft, not yet valid against ESMA's schema.** The document follows `auth.016.001.01` element names and order,
  but fields 25, 29 and 65 are mandatory there and only the member can fill them. This repository does not carry
  the schema, and no report has been sent to a regulator's test system: validate the completed reports there before
  use. The submission envelope (business application header) a regulator requires is not written either.
- A symbol with other characters than capital letters and digits is refused (`BRK.B`): transaction reference numbers
  cannot carry them.
- Fields 57 and 58 name the trader itself or nothing: a decision taken by another person or algorithm of the firm than
  the one that executed cannot be given. A `CONCAT` code is checked for its form (an assigned country, a real
  date, letters padded with `#` at their end), not against the person: the member removes prefixes, accents and
  punctuation from the names before giving it, as RTS 22 art. 6 asks. `NIDN` and `CCPT` codes are checked as 1 to
  35 capital letters and digits, not against each country's format, nor against the priority of identifiers
  RTS 22 Annex II sets per nationality. Countries are those the JDK knows (`Locale.getISOCountries`).
- One lot is reported as one unit; an instrument traded in lots of several units needs its lot size applied.
- Reports are written per instrument and per run. A cancellation is computed again from the journals and the data
  the reports were sent with: the tool keeps no record of what was sent, nor of what the regulator accepted, so the
  venue keeps the reference data files it sent with, and its list of the references it cancels. A correction's
  `Cxl` and `New` are in one document, the cancellation first; for a regulator that wants them in separate files,
  the output of `cancellations` is sent first, then the `New` records of `corrections`: the tool does not split them.
- A correction changes only what reference data change: a trade itself (its price, its quantity) is the journal's
  and is never corrected by the tool. A report never sent, such as one of a member newly found not to be an
  investment firm, is a late report, not a correction: `transactions` writes it.
