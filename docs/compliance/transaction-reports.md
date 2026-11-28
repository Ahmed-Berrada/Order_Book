# Transaction reports

Investment firms report each transaction to their regulator (MiFIR art. 26); a trading venue reports those of its
members that are not investment firms (art. 26(5)), in the form of RTS 22 (Delegated Regulation 2017/590), as an
ISO 20022 `auth.016.001.01` document. `lob-post-trade transactions` writes those reports from an instrument's
journals and the venue's reference data. This page says what they contain, and what they do not. Not legal advice;
see [the regulatory mapping](regulatory-mapping.md) and the rules TR-001 to TR-004 in
[post-trade](../rulebook/post-trade.md).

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
instrument.isin=US0378331005
instrument.currency=USD
member.1.lei=5299000MEMBER1AAAA33
member.2.lei=5299000MEMBER2BBBB58
member.2.investment-firm=true           # reports itself: the venue writes nothing for it
```

The XML goes to standard output only once every identifier has been checked and the trades balance (TR-002,
PT-008); exit code `1` otherwise, with the reason. Standard error lists the fields left out (TR-003).

## Fields

| RTS 22 field | In the report | From |
|---|---|---|
| 1 Report status | `New` | every report is a new one |
| 2 Transaction reference number | `TxId`: the trade ID and `-B` or `-S` | the journal (PT-001) |
| 3 Trading venue transaction ID | `TradPlcMtchgId`: the trade ID | the journal |
| 4 Executing entity | `ExctgPty`: the member's LEI | reference data |
| 5 Investment firm covered by MiFID | `InvstmtPtyInd`: `false` | only such members are reported |
| 6 Submitting entity | `SubmitgPty`: the venue's LEI | reference data |
| 7, 16 Buyer, seller | the member's LEI on its own side; on the other, the CCP's LEI if cleared, else the venue's MIC (an anonymous book) | reference data |
| 28 Trading date time | `TradDt`, UTC to the microsecond | the command's timestamp (RS-006) |
| 30 Quantity | `Qty/Unit`, in lots | the journal |
| 33, 34 Price, currency | `Pric/MntryVal/Amt` and its `Ccy` | the journal and the tick size; reference data |
| 36 Venue | `TradVn`: the venue's MIC | reference data |
| 41 Instrument | `FinInstrm/Id`: the ISIN | reference data |

## Not in the reports

The venue does not hold these, and the reports leave them out rather than guess (TR-003). A member must supply them
before the reports go to the regulator:

- the member's client, where it acts for one, and the buyer's and seller's decision makers (fields 7 to 24 beyond
  the LEI);
- its trading capacity (field 29: dealing on own account, matched principal, or any other);
- who decided and who executed within the firm (fields 57 to 60);
- the short-selling indicator and the waiver, OTC post-trade and commodity derivative indicators (fields 61 to 65).

## Known limits

- **Not validated against ESMA's schema here.** The document follows `auth.016.001.01` element names, but this
  repository does not carry the schema, and reports have not been sent to a regulator's test system. Validate them
  there before use.
- One lot is reported as one unit; an instrument traded in lots of several units needs its lot size applied.
- Reports are written per instrument and per run; cancelling or amending a report already sent (`Cxl`) is not
  supported.
