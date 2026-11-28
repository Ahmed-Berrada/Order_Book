# Transaction reports

Investment firms report each transaction to their regulator (MiFIR art. 26); a trading venue reports those of its
members that are not investment firms (art. 26(5)), in the form of RTS 22 (Delegated Regulation 2017/590), as an
ISO 20022 `auth.016.001.01` document. `lob-post-trade transactions` drafts those reports from an instrument's
journals and the venue's reference data: everything the venue holds, checked, with the fields only the member
knows left out, some of which ESMA's schema requires. A draft becomes a report that can be sent once the member's
data is added. This page says what they contain, and what they do not. Not legal advice;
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
instrument.symbol=AAPL                  # the journal must be this instrument's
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

## Not in the reports

The venue does not hold these, and the reports leave them out rather than guess (TR-003). A member must supply them
before the reports go to the regulator:

- the member's client, where it acts for one: the buyer or seller is then the client, not the member (fields 7 to 11,
  16 to 20);
- the buyer's and seller's decision makers (fields 12 to 15, 21 to 24);
- the transmission of order indicator and the transmitting firms (fields 25 to 27; field 25 is mandatory);
- its trading capacity (field 29, mandatory: dealing on own account, matched principal, or any other);
- the country of the branch membership (field 37);
- who decided and who executed within the firm (fields 57 to 60);
- the waiver, short-selling, OTC post-trade and commodity derivative indicators (fields 61 to 64);
- the securities financing transaction indicator (field 65, mandatory).

## Known limits

- **A draft, not yet valid against ESMA's schema.** The document follows `auth.016.001.01` element names and order,
  but fields 25, 29 and 65 are mandatory there and only the member can fill them. This repository does not carry
  the schema, and no report has been sent to a regulator's test system: validate the completed reports there before
  use. The submission envelope (business application header) a regulator requires is not written either.
- A symbol with other characters than capital letters and digits is refused (`BRK.B`): transaction reference numbers
  cannot carry them.
- One lot is reported as one unit; an instrument traded in lots of several units needs its lot size applied.
- Reports are written per instrument and per run; cancelling or amending a report already sent (`Cxl`) is not
  supported.
