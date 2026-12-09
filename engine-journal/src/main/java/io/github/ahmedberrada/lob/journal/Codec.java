package io.github.ahmedberrada.lob.journal;

import io.github.ahmedberrada.lob.core.AuctionPriceDetermined;
import io.github.ahmedberrada.lob.core.CancelOrder;
import io.github.ahmedberrada.lob.core.CancelReason;
import io.github.ahmedberrada.lob.core.CancelRejected;
import io.github.ahmedberrada.lob.core.Command;
import io.github.ahmedberrada.lob.core.EngineSnapshot;
import io.github.ahmedberrada.lob.core.Event;
import io.github.ahmedberrada.lob.core.Instrument;
import io.github.ahmedberrada.lob.core.LimitOrder;
import io.github.ahmedberrada.lob.core.MarketOrder;
import io.github.ahmedberrada.lob.core.MemberCommandRejected;
import io.github.ahmedberrada.lob.core.MemberLimits;
import io.github.ahmedberrada.lob.core.MemberLimitsChanged;
import io.github.ahmedberrada.lob.core.MassCancel;
import io.github.ahmedberrada.lob.core.MassCancelled;
import io.github.ahmedberrada.lob.core.MemberResumed;
import io.github.ahmedberrada.lob.core.MemberState;
import io.github.ahmedberrada.lob.core.MemberSuspended;
import io.github.ahmedberrada.lob.core.OrderAccepted;
import io.github.ahmedberrada.lob.core.OrderCancelled;
import io.github.ahmedberrada.lob.core.OrderParked;
import io.github.ahmedberrada.lob.core.OrderRejected;
import io.github.ahmedberrada.lob.core.OrderReplaced;
import io.github.ahmedberrada.lob.core.OrderReplenished;
import io.github.ahmedberrada.lob.core.OrderRested;
import io.github.ahmedberrada.lob.core.ParkedStop;
import io.github.ahmedberrada.lob.core.PhaseChangeRejected;
import io.github.ahmedberrada.lob.core.PhaseChanged;
import io.github.ahmedberrada.lob.core.RejectReason;
import io.github.ahmedberrada.lob.core.ReplaceOrder;
import io.github.ahmedberrada.lob.core.ReplaceRejected;
import io.github.ahmedberrada.lob.core.RestingOrder;
import io.github.ahmedberrada.lob.core.ResumeMember;
import io.github.ahmedberrada.lob.core.ResumeTrader;
import io.github.ahmedberrada.lob.core.SelfTradeInstruction;
import io.github.ahmedberrada.lob.core.SelfTradeMode;
import io.github.ahmedberrada.lob.core.SetMemberLimits;
import io.github.ahmedberrada.lob.core.SetPhase;
import io.github.ahmedberrada.lob.core.SetTraderLimits;
import io.github.ahmedberrada.lob.core.Side;
import io.github.ahmedberrada.lob.core.StopOrder;
import io.github.ahmedberrada.lob.core.StopTriggered;
import io.github.ahmedberrada.lob.core.SuspendMember;
import io.github.ahmedberrada.lob.core.SuspendTrader;
import io.github.ahmedberrada.lob.core.TickBand;
import io.github.ahmedberrada.lob.core.TimeInForce;
import io.github.ahmedberrada.lob.core.TradeExecuted;
import io.github.ahmedberrada.lob.core.TraderCommandRejected;
import io.github.ahmedberrada.lob.core.TraderLimitsChanged;
import io.github.ahmedberrada.lob.core.TraderResumed;
import io.github.ahmedberrada.lob.core.TraderState;
import io.github.ahmedberrada.lob.core.TraderSuspended;
import io.github.ahmedberrada.lob.core.TradingPhase;
import io.github.ahmedberrada.lob.core.VolatilityInterruption;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Binary encoding of journal payloads, specified in {@code docs/interfaces/journal-format.md}.
 *
 * <p>Big-endian, as written by {@link DataOutputStream}. Enumerations use explicit codes, never
 * {@code ordinal()}, so that reordering a Java enum cannot silently change the meaning of old journals.
 */
final class Codec {

    static final int MAGIC = 0x4C4F424A;            // "LOBJ"
    static final short FORMAT_VERSION = 11;
    /**
     * The oldest version this reader reads: 9 only adds codes to 8, 10 adds codes and a trailing trader to records,
     * which a record without one, in a file created before version 10, reads as trader 0, and 11 only adds a code
     * (the hidden limit order, PW-001). Snapshots are read by their own version.
     */
    static final short OLDEST_READABLE_VERSION = 8;
    /** The first version with traders (MB-005). */
    static final short TRADERS_VERSION = 10;

    enum Kind {
        COMMANDS(1), EVENTS(2), SNAPSHOT(3);

        final byte code;

        Kind(int code) {
            this.code = (byte) code;
        }
    }

    record Header(Kind kind, Instrument instrument) {
    }

    record StoredSnapshot(long lastCommandSequence, EngineSnapshot state) {
    }

    /**
     * A header and the version it was written with: a snapshot's layout depends on it, and so does how strictly a
     * journal's records are read (a file begun at version 10 has traders in every record).
     */
    record VersionedHeader(Header header, short version) {
    }

    private Codec() {
    }

    // ---- headers ----------------------------------------------------------------------------------

    static byte[] encodeHeader(Header header) {
        return encode(out -> writeHeader(out, header));
    }

    static Header decodeHeader(byte[] payload) throws JournalCorruptedException {
        return decode(payload, Codec::readHeader);
    }

    static VersionedHeader decodeVersionedHeader(byte[] payload) throws JournalCorruptedException {
        return decode(payload, Codec::readHeaderWithVersion);
    }

    private static void writeHeader(DataOutputStream out, Header header) throws IOException {
        out.writeInt(MAGIC);
        out.writeShort(FORMAT_VERSION);
        out.writeByte(header.kind().code);
        out.writeUTF(header.instrument().symbol());
        out.writeLong(header.instrument().maxOrderQuantity());
        out.writeLong(header.instrument().maxPriceTicks());
        out.writeInt(header.instrument().tickBands().size());
        for (TickBand band : header.instrument().tickBands()) {
            out.writeLong(band.fromPriceTicks());
            out.writeLong(band.stepTicks());
        }
        out.writeLong(header.instrument().volatilityBandBps());
    }

    private static Header readHeader(DataInputStream in) throws IOException {
        return readHeaderWithVersion(in).header();
    }

    private static VersionedHeader readHeaderWithVersion(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) {
            throw new JournalCorruptedException("not a journal file: bad magic number");
        }
        short version = in.readShort();
        if (version < OLDEST_READABLE_VERSION || version > FORMAT_VERSION) {
            throw new JournalCorruptedException("unsupported format version " + version);
        }
        byte code = in.readByte();
        Kind kind = switch (code) {
            case 1 -> Kind.COMMANDS;
            case 2 -> Kind.EVENTS;
            case 3 -> Kind.SNAPSHOT;
            default -> throw new JournalCorruptedException("unknown file kind " + code);
        };
        Instrument instrument;
        try {
            String symbol = in.readUTF();
            long maxQuantity = in.readLong();
            long maxPrice = in.readLong();
            int bandCount = in.readInt();
            if (bandCount < 0 || bandCount > 1 << 16) {
                throw new JournalCorruptedException("invalid tick band count " + bandCount);
            }
            List<TickBand> bands = new ArrayList<>(bandCount);
            for (int i = 0; i < bandCount; i++) {
                bands.add(new TickBand(in.readLong(), in.readLong()));
            }
            instrument = new Instrument(symbol, maxQuantity, maxPrice, bands, in.readLong());
        } catch (IllegalArgumentException e) {
            throw new JournalCorruptedException("invalid instrument in header: " + e.getMessage());
        }
        return new VersionedHeader(new Header(kind, instrument), version);
    }

    // ---- commands ---------------------------------------------------------------------------------

    static byte[] encodeEntry(JournalEntry entry) {
        return encode(out -> {
            out.writeLong(entry.sequence());
            out.writeLong(entry.timestampMicros());
            out.writeLong(entry.memberId());
            switch (entry.command()) {
                case LimitOrder order -> {
                    out.writeByte(order.hidden() ? 14 : 1);             // the same fields; 14 since version 11
                    out.writeByte(sideCode(order.side()));
                    out.writeLong(order.priceTicks());
                    out.writeLong(order.quantity());
                    out.writeByte(tifCode(order.timeInForce()));
                    out.writeBoolean(order.postOnly());
                    out.writeLong(order.displayQuantity());
                    writeSelfTrade(out, order.selfTrade());
                }
                case MarketOrder order -> {
                    out.writeByte(2);
                    out.writeByte(sideCode(order.side()));
                    out.writeLong(order.quantity());
                    out.writeByte(tifCode(order.timeInForce()));
                    writeSelfTrade(out, order.selfTrade());
                }
                case CancelOrder cancel -> {
                    out.writeByte(3);
                    out.writeLong(cancel.orderId());
                }
                case ReplaceOrder replace -> {
                    out.writeByte(4);
                    out.writeLong(replace.orderId());
                    out.writeLong(replace.priceTicks());
                    out.writeLong(replace.quantity());
                }
                case StopOrder stop -> {
                    out.writeByte(5);
                    out.writeByte(sideCode(stop.side()));
                    out.writeLong(stop.stopPriceTicks());
                    out.writeLong(stop.limitPriceTicks());
                    out.writeLong(stop.quantity());
                    writeSelfTrade(out, stop.selfTrade());
                }
                case SetPhase setPhase -> {
                    out.writeByte(6);
                    out.writeByte(phaseCode(setPhase.phase()));
                }
                case SetMemberLimits set -> {
                    out.writeByte(7);
                    out.writeLong(set.memberId());
                    out.writeLong(set.limits().maxOrderQuantity());
                    out.writeLong(set.limits().maxOrderNotional());
                    out.writeLong(set.limits().priceCollarBps());
                    out.writeLong(set.limits().maxOpenOrders());
                    out.writeLong(set.limits().maxNetPosition());
                }
                case SuspendMember suspend -> {
                    out.writeByte(8);
                    out.writeLong(suspend.memberId());
                }
                case ResumeMember resume -> {
                    out.writeByte(9);
                    out.writeLong(resume.memberId());
                }
                case MassCancel massCancel -> {
                    out.writeByte(10);
                    out.writeByte(massCancel.side() == null ? 0 : sideCode(massCancel.side()));
                }
                case SetTraderLimits set -> {
                    out.writeByte(11);
                    out.writeLong(set.memberId());
                    out.writeLong(set.traderId());
                    writeLimits(out, set.limits());
                }
                case SuspendTrader suspend -> {
                    out.writeByte(12);
                    out.writeLong(suspend.memberId());
                    out.writeLong(suspend.traderId());
                }
                case ResumeTrader resume -> {
                    out.writeByte(13);
                    out.writeLong(resume.memberId());
                    out.writeLong(resume.traderId());
                }
            }
            out.writeLong(entry.traderId());
        });
    }

    /** A command record of a file of the current version. */
    static JournalEntry decodeEntry(byte[] payload) throws JournalCorruptedException {
        return decodeEntry(payload, FORMAT_VERSION);
    }

    /** A command record of a file whose header has {@code fileVersion}: since version 10 it must end with a trader. */
    static JournalEntry decodeEntry(byte[] payload, short fileVersion) throws JournalCorruptedException {
        return decode(payload, in -> {
            long sequence = in.readLong();
            long timestamp = in.readLong();
            long memberId = in.readLong();
            byte type = in.readByte();
            Command command = switch (type) {
                case 1, 14 -> new LimitOrder(readSide(in), in.readLong(), in.readLong(), readTif(in), readBoolean(in),
                        in.readLong(), readSelfTrade(in), type == 14);
                case 2 -> new MarketOrder(readSide(in), in.readLong(), readTif(in), readSelfTrade(in));
                case 3 -> new CancelOrder(in.readLong());
                case 4 -> new ReplaceOrder(in.readLong(), in.readLong(), in.readLong());
                case 5 -> new StopOrder(readSide(in), in.readLong(), in.readLong(), in.readLong(), readSelfTrade(in));
                case 6 -> new SetPhase(readPhase(in));
                case 7 -> new SetMemberLimits(in.readLong(), new MemberLimits(
                        in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong()));
                case 8 -> new SuspendMember(in.readLong());
                case 9 -> new ResumeMember(in.readLong());
                case 10 -> new MassCancel(readOptionalSide(in));
                case 11 -> new SetTraderLimits(in.readLong(), in.readLong(), readLimits(in));
                case 12 -> new SuspendTrader(in.readLong(), in.readLong());
                case 13 -> new ResumeTrader(in.readLong(), in.readLong());
                default -> throw new JournalCorruptedException("unknown command type " + type);
            };
            if (memberId < 0) {
                throw new JournalCorruptedException("negative member ID " + memberId);
            }
            long traderId = readTrader(in, memberId, fileVersion);
            return new JournalEntry(sequence, timestamp, command, memberId, traderId);
        });
    }

    // ---- events -----------------------------------------------------------------------------------

    static byte[] encodeBatch(EventBatch batch) {
        return encode(out -> {
            out.writeLong(batch.commandSequence());
            out.writeLong(batch.timestampMicros());
            out.writeLong(batch.memberId());
            out.writeInt(batch.events().size());
            for (Event event : batch.events()) {
                writeEvent(out, event);
            }
            out.writeLong(batch.traderId());
        });
    }

    /** An event batch of a file of the current version. */
    static EventBatch decodeBatch(byte[] payload) throws JournalCorruptedException {
        return decodeBatch(payload, FORMAT_VERSION);
    }

    /**
     * An event batch of a file whose header has {@code fileVersion}: since version 10 it must end with a trader, and
     * the event types without traders (3 and 20) are refused.
     */
    static EventBatch decodeBatch(byte[] payload, short fileVersion) throws JournalCorruptedException {
        return decode(payload, in -> {
            long commandSequence = in.readLong();
            long timestamp = in.readLong();
            long memberId = in.readLong();
            int count = in.readInt();
            if (count < 0) {
                throw new JournalCorruptedException("negative event count " + count);
            }
            List<Event> events = new ArrayList<>(Math.min(count, 64));
            for (int i = 0; i < count; i++) {
                events.add(readEvent(in, fileVersion));
            }
            long traderId = readTrader(in, memberId, fileVersion);
            return new EventBatch(commandSequence, timestamp, events, memberId, traderId);
        });
    }

    private static void writeEvent(DataOutputStream out, Event event) throws IOException {
        switch (event) {
            case OrderAccepted e -> {
                out.writeByte(1);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
            }
            case OrderRejected e -> {
                out.writeByte(2);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeByte(rejectCode(e.reason()));
            }
            case TradeExecuted e -> {
                out.writeByte(21);
                out.writeLong(e.sequence());
                out.writeLong(e.takerOrderId());
                out.writeLong(e.makerOrderId());
                out.writeByte(sideCode(e.aggressorSide()));
                out.writeLong(e.priceTicks());
                out.writeLong(e.quantity());
                out.writeLong(e.takerRemainingQuantity());
                out.writeLong(e.makerRemainingQuantity());
                out.writeLong(e.takerMemberId());
                out.writeLong(e.makerMemberId());
                out.writeLong(e.takerTraderId());
                out.writeLong(e.makerTraderId());
            }
            case OrderRested e -> {
                out.writeByte(4);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeByte(sideCode(e.side()));
                out.writeLong(e.priceTicks());
                out.writeLong(e.quantity());
                out.writeLong(e.displayedQuantity());
            }
            case OrderCancelled e -> {
                out.writeByte(5);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeLong(e.cancelledQuantity());
                out.writeByte(cancelCode(e.reason()));
            }
            case CancelRejected e -> {
                out.writeByte(6);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeByte(rejectCode(e.reason()));
            }
            case OrderReplaced e -> {
                out.writeByte(7);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeByte(sideCode(e.side()));
                out.writeLong(e.priceTicks());
                out.writeLong(e.quantity());
                out.writeBoolean(e.priorityKept());
            }
            case ReplaceRejected e -> {
                out.writeByte(8);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeByte(rejectCode(e.reason()));
            }
            case OrderParked e -> {
                out.writeByte(10);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeByte(sideCode(e.side()));
                out.writeLong(e.stopPriceTicks());
                out.writeLong(e.quantity());
            }
            case PhaseChanged e -> {
                out.writeByte(12);
                out.writeLong(e.sequence());
                out.writeByte(phaseCode(e.from()));
                out.writeByte(phaseCode(e.to()));
            }
            case PhaseChangeRejected e -> {
                out.writeByte(13);
                out.writeLong(e.sequence());
                out.writeByte(rejectCode(e.reason()));
            }
            case MemberLimitsChanged e -> {
                out.writeByte(16);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeLong(e.limits().maxOrderQuantity());
                out.writeLong(e.limits().maxOrderNotional());
                out.writeLong(e.limits().priceCollarBps());
                out.writeLong(e.limits().maxOpenOrders());
                out.writeLong(e.limits().maxNetPosition());
            }
            case MemberSuspended e -> {
                out.writeByte(17);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeLong(e.cancelledOrders());
            }
            case MassCancelled e -> {
                out.writeByte(26);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeByte(e.side() == null ? 0 : sideCode(e.side()));
                out.writeLong(e.cancelledOrders());
                out.writeLong(e.traderId());
            }
            case MemberResumed e -> {
                out.writeByte(18);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
            }
            case MemberCommandRejected e -> {
                out.writeByte(19);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeByte(rejectCode(e.reason()));
            }
            case TraderLimitsChanged e -> {
                out.writeByte(22);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeLong(e.traderId());
                writeLimits(out, e.limits());
            }
            case TraderSuspended e -> {
                out.writeByte(23);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeLong(e.traderId());
                out.writeLong(e.cancelledOrders());
            }
            case TraderResumed e -> {
                out.writeByte(24);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeLong(e.traderId());
            }
            case TraderCommandRejected e -> {
                out.writeByte(25);
                out.writeLong(e.sequence());
                out.writeLong(e.memberId());
                out.writeLong(e.traderId());
                out.writeByte(rejectCode(e.reason()));
            }
            case VolatilityInterruption e -> {
                out.writeByte(15);
                out.writeLong(e.sequence());
                out.writeLong(e.referencePriceTicks());
                out.writeLong(e.priceTicks());
            }
            case AuctionPriceDetermined e -> {
                out.writeByte(14);
                out.writeLong(e.sequence());
                out.writeLong(e.priceTicks());
                out.writeLong(e.volume());
            }
            case StopTriggered e -> {
                out.writeByte(11);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
            }
            case OrderReplenished e -> {
                out.writeByte(9);
                out.writeLong(e.sequence());
                out.writeLong(e.orderId());
                out.writeByte(sideCode(e.side()));
                out.writeLong(e.priceTicks());
                out.writeLong(e.displayedQuantity());
            }
        }
    }

    private static Event readEvent(DataInputStream in, short fileVersion) throws IOException {
        byte type = in.readByte();
        if (fileVersion >= TRADERS_VERSION && (type == 3 || type == 20)) {
            throw new JournalCorruptedException("event type " + type + " without traders in a version "
                    + fileVersion + " file");
        }
        return switch (type) {
            case 1 -> new OrderAccepted(in.readLong(), in.readLong());
            case 2 -> new OrderRejected(in.readLong(), in.readLong(), readRejectReason(in));
            case 3 -> new TradeExecuted(in.readLong(), in.readLong(), in.readLong(), readSide(in),
                    in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong());
            case 4 -> new OrderRested(in.readLong(), in.readLong(), readSide(in), in.readLong(), in.readLong(),
                    in.readLong());
            case 5 -> new OrderCancelled(in.readLong(), in.readLong(), in.readLong(), readCancelReason(in));
            case 6 -> new CancelRejected(in.readLong(), in.readLong(), readRejectReason(in));
            case 7 -> new OrderReplaced(in.readLong(), in.readLong(), readSide(in), in.readLong(), in.readLong(),
                    readBoolean(in));
            case 8 -> new ReplaceRejected(in.readLong(), in.readLong(), readRejectReason(in));
            case 9 -> new OrderReplenished(in.readLong(), in.readLong(), readSide(in), in.readLong(), in.readLong());
            case 10 -> new OrderParked(in.readLong(), in.readLong(), readSide(in), in.readLong(), in.readLong());
            case 11 -> new StopTriggered(in.readLong(), in.readLong());
            case 12 -> new PhaseChanged(in.readLong(), readPhase(in), readPhase(in));
            case 13 -> new PhaseChangeRejected(in.readLong(), readRejectReason(in));
            case 14 -> new AuctionPriceDetermined(in.readLong(), in.readLong(), in.readLong());
            case 15 -> new VolatilityInterruption(in.readLong(), in.readLong(), in.readLong());
            case 16 -> new MemberLimitsChanged(in.readLong(), in.readLong(), new MemberLimits(
                    in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong()));
            case 17 -> new MemberSuspended(in.readLong(), in.readLong(), in.readLong());
            case 18 -> new MemberResumed(in.readLong(), in.readLong());
            case 19 -> new MemberCommandRejected(in.readLong(), in.readLong(), readRejectReason(in));
            case 20 -> new MassCancelled(in.readLong(), in.readLong(), readOptionalSide(in), in.readLong());
            case 21 -> new TradeExecuted(in.readLong(), in.readLong(), in.readLong(), readSide(in),
                    in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong(),
                    in.readLong(), in.readLong());
            case 22 -> new TraderLimitsChanged(in.readLong(), in.readLong(), in.readLong(), readLimits(in));
            case 23 -> new TraderSuspended(in.readLong(), in.readLong(), in.readLong(), in.readLong());
            case 24 -> new TraderResumed(in.readLong(), in.readLong(), in.readLong());
            case 25 -> new TraderCommandRejected(in.readLong(), in.readLong(), in.readLong(), readRejectReason(in));
            case 26 -> new MassCancelled(in.readLong(), in.readLong(), readOptionalSide(in), in.readLong(),
                    in.readLong());
            default -> throw new JournalCorruptedException("unknown event type " + type);
        };
    }

    // ---- snapshots --------------------------------------------------------------------------------

    static byte[] encodeSnapshot(StoredSnapshot snapshot) {
        return encode(out -> {
            EngineSnapshot state = snapshot.state();
            writeHeader(out, new Header(Kind.SNAPSHOT, state.instrument()));
            out.writeLong(snapshot.lastCommandSequence());
            out.writeLong(state.nextOrderId());
            out.writeLong(state.nextSequence());
            out.writeInt(state.restingOrders().size());
            for (RestingOrder order : state.restingOrders()) {
                out.writeLong(order.orderId());
                out.writeByte(sideCode(order.side()));
                out.writeLong(order.priceTicks());
                out.writeLong(order.remainingQuantity());
                out.writeBoolean(order.postOnly());
                out.writeLong(order.displayQuantity());
                out.writeLong(order.displayedQuantity());
                writeSelfTrade(out, order.selfTrade());
                out.writeBoolean(order.day());
                out.writeLong(order.memberId());
                out.writeLong(order.traderId());
            }
            out.writeLong(state.lastTradePriceTicks());
            out.writeInt(state.parkedStops().size());
            for (ParkedStop stop : state.parkedStops()) {
                out.writeLong(stop.orderId());
                out.writeByte(sideCode(stop.side()));
                out.writeLong(stop.stopPriceTicks());
                out.writeLong(stop.limitPriceTicks());
                out.writeLong(stop.quantity());
                writeSelfTrade(out, stop.selfTrade());
                out.writeLong(stop.memberId());
                out.writeLong(stop.traderId());
            }
            out.writeByte(phaseCode(state.phase()));
            out.writeLong(state.referencePriceTicks());
            out.writeInt(state.members().size());
            for (MemberState member : state.members()) {
                out.writeLong(member.memberId());
                out.writeLong(member.limits().maxOrderQuantity());
                out.writeLong(member.limits().maxOrderNotional());
                out.writeLong(member.limits().priceCollarBps());
                out.writeLong(member.limits().maxOpenOrders());
                out.writeLong(member.limits().maxNetPosition());
                out.writeBoolean(member.suspended());
                out.writeLong(member.netPosition());
            }
            out.writeInt(state.traders().size());
            for (TraderState trader : state.traders()) {
                out.writeLong(trader.memberId());
                out.writeLong(trader.traderId());
                writeLimits(out, trader.limits());
                out.writeBoolean(trader.suspended());
                out.writeLong(trader.netPosition());
            }
        });
    }

    static StoredSnapshot decodeSnapshot(byte[] payload) throws JournalCorruptedException {
        return decode(payload, in -> {
            VersionedHeader versioned = readHeaderWithVersion(in);
            Header header = versioned.header();
            boolean withTraders = versioned.version() >= TRADERS_VERSION;
            if (header.kind() != Kind.SNAPSHOT) {
                throw new JournalCorruptedException("not a snapshot: " + header.kind());
            }
            long lastCommandSequence = in.readLong();
            long nextOrderId = in.readLong();
            long nextSequence = in.readLong();
            int count = in.readInt();
            if (count < 0) {
                throw new JournalCorruptedException("negative order count " + count);
            }
            List<RestingOrder> orders = new ArrayList<>(Math.min(count, 1 << 16));
            for (int i = 0; i < count; i++) {
                orders.add(new RestingOrder(in.readLong(), readSide(in), in.readLong(), in.readLong(), readBoolean(in),
                        in.readLong(), in.readLong(), readSelfTrade(in), readBoolean(in), in.readLong(),
                        withTraders ? in.readLong() : 0));
            }
            long lastTradePrice = in.readLong();
            int stopCount = in.readInt();
            if (stopCount < 0) {
                throw new JournalCorruptedException("negative stop count " + stopCount);
            }
            List<ParkedStop> stops = new ArrayList<>(Math.min(stopCount, 1 << 16));
            for (int i = 0; i < stopCount; i++) {
                stops.add(new ParkedStop(in.readLong(), readSide(in), in.readLong(), in.readLong(), in.readLong(),
                        readSelfTrade(in), in.readLong(), withTraders ? in.readLong() : 0));
            }
            TradingPhase phase = readPhase(in);
            long referencePrice = in.readLong();
            int memberCount = in.readInt();
            if (memberCount < 0) {
                throw new JournalCorruptedException("negative member count " + memberCount);
            }
            List<MemberState> members = new ArrayList<>(Math.min(memberCount, 1 << 16));
            for (int i = 0; i < memberCount; i++) {
                members.add(new MemberState(in.readLong(), new MemberLimits(
                        in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong()),
                        readBoolean(in), in.readLong()));
            }
            int traderCount = withTraders ? in.readInt() : 0;
            if (traderCount < 0) {
                throw new JournalCorruptedException("negative trader count " + traderCount);
            }
            List<TraderState> traders = new ArrayList<>(Math.min(traderCount, 1 << 16));
            for (int i = 0; i < traderCount; i++) {
                traders.add(new TraderState(in.readLong(), in.readLong(), readLimits(in), readBoolean(in),
                        in.readLong()));
            }
            return new StoredSnapshot(lastCommandSequence, new EngineSnapshot(header.instrument(), nextOrderId,
                    nextSequence, orders, lastTradePrice, stops, phase, referencePrice, members, traders));
        });
    }

    /**
     * The trader that ends a version 10 record (MB-005). In a file begun before version 10, which may go on with
     * version 10 records, a record without one is trader 0 and a remainder of 1 to 7 bytes is left for the
     * trailing-bytes check; in a file begun at version 10 it is required. A negative trader, or a trader other than
     * 0 of member 0, is corruption.
     */
    private static long readTrader(DataInputStream in, long memberId, short fileVersion) throws IOException {
        long traderId = fileVersion >= TRADERS_VERSION || in.available() >= Long.BYTES ? in.readLong() : 0;
        if (traderId < 0 || (memberId == 0 && traderId != 0)) {
            throw new JournalCorruptedException("invalid trader " + traderId + " of member " + memberId);
        }
        return traderId;
    }

    /** The five limits of RK-001, as a trader's limits are written (RK-009). */
    private static void writeLimits(DataOutputStream out, MemberLimits limits) throws IOException {
        out.writeLong(limits.maxOrderQuantity());
        out.writeLong(limits.maxOrderNotional());
        out.writeLong(limits.priceCollarBps());
        out.writeLong(limits.maxOpenOrders());
        out.writeLong(limits.maxNetPosition());
    }

    private static MemberLimits readLimits(DataInputStream in) throws IOException {
        return new MemberLimits(in.readLong(), in.readLong(), in.readLong(), in.readLong(), in.readLong());
    }

    // ---- enumeration codes ------------------------------------------------------------------------

    private static int sideCode(Side side) {
        return switch (side) {
            case BUY -> 1;
            case SELL -> 2;
        };
    }

    /** A side, or {@code 0} for both (RK-006). */
    private static Side readOptionalSide(DataInputStream in) throws IOException {
        byte code = in.readByte();
        return switch (code) {
            case 0 -> null;
            case 1 -> Side.BUY;
            case 2 -> Side.SELL;
            default -> throw new JournalCorruptedException("unknown side " + code);
        };
    }

    private static Side readSide(DataInputStream in) throws IOException {
        byte code = in.readByte();
        return switch (code) {
            case 1 -> Side.BUY;
            case 2 -> Side.SELL;
            default -> throw new JournalCorruptedException("unknown side " + code);
        };
    }

    private static int phaseCode(TradingPhase phase) {
        return switch (phase) {
            case CONTINUOUS -> 1;
            case CALL -> 2;
            case CLOSED -> 3;
        };
    }

    private static TradingPhase readPhase(DataInputStream in) throws IOException {
        byte code = in.readByte();
        return switch (code) {
            case 1 -> TradingPhase.CONTINUOUS;
            case 2 -> TradingPhase.CALL;
            case 3 -> TradingPhase.CLOSED;
            default -> throw new JournalCorruptedException("unknown trading phase " + code);
        };
    }

    private static int rejectCode(RejectReason reason) {
        return switch (reason) {
            case INVALID_QUANTITY -> 1;
            case QUANTITY_ABOVE_MAXIMUM -> 2;
            case INVALID_PRICE -> 3;
            case PRICE_ABOVE_MAXIMUM -> 4;
            case NO_LIQUIDITY -> 5;
            case UNKNOWN_ORDER -> 6;
            case INVALID_TIME_IN_FORCE -> 7;
            case POST_ONLY_WOULD_TRADE -> 8;
            case INVALID_DISPLAY_QUANTITY -> 9;
            case STOP_PRICE_ALREADY_REACHED -> 10;
            case INVALID_SELF_TRADE_GROUP -> 11;
            case NOT_ALLOWED_IN_PHASE -> 12;
            case INVALID_PHASE_TRANSITION -> 13;
            case INVALID_TICK_SIZE -> 14;
            case MEMBER_SUSPENDED -> 15;
            case RISK_ORDER_QUANTITY -> 16;
            case RISK_ORDER_NOTIONAL -> 17;
            case RISK_PRICE_COLLAR -> 18;
            case RISK_OPEN_ORDERS -> 19;
            case RISK_POSITION -> 20;
            case INVALID_MEMBER_LIMITS -> 21;
            case INVALID_MEMBER -> 22;
            case TRADER_SUSPENDED -> 23;
            case INVALID_TRADER_LIMITS -> 24;
            case INVALID_TRADER -> 25;
        };
    }

    private static RejectReason readRejectReason(DataInputStream in) throws IOException {
        byte code = in.readByte();
        return switch (code) {
            case 1 -> RejectReason.INVALID_QUANTITY;
            case 2 -> RejectReason.QUANTITY_ABOVE_MAXIMUM;
            case 3 -> RejectReason.INVALID_PRICE;
            case 4 -> RejectReason.PRICE_ABOVE_MAXIMUM;
            case 5 -> RejectReason.NO_LIQUIDITY;
            case 6 -> RejectReason.UNKNOWN_ORDER;
            case 7 -> RejectReason.INVALID_TIME_IN_FORCE;
            case 8 -> RejectReason.POST_ONLY_WOULD_TRADE;
            case 9 -> RejectReason.INVALID_DISPLAY_QUANTITY;
            case 10 -> RejectReason.STOP_PRICE_ALREADY_REACHED;
            case 11 -> RejectReason.INVALID_SELF_TRADE_GROUP;
            case 12 -> RejectReason.NOT_ALLOWED_IN_PHASE;
            case 13 -> RejectReason.INVALID_PHASE_TRANSITION;
            case 14 -> RejectReason.INVALID_TICK_SIZE;
            case 15 -> RejectReason.MEMBER_SUSPENDED;
            case 16 -> RejectReason.RISK_ORDER_QUANTITY;
            case 17 -> RejectReason.RISK_ORDER_NOTIONAL;
            case 18 -> RejectReason.RISK_PRICE_COLLAR;
            case 19 -> RejectReason.RISK_OPEN_ORDERS;
            case 20 -> RejectReason.RISK_POSITION;
            case 21 -> RejectReason.INVALID_MEMBER_LIMITS;
            case 22 -> RejectReason.INVALID_MEMBER;
            case 23 -> RejectReason.TRADER_SUSPENDED;
            case 24 -> RejectReason.INVALID_TRADER_LIMITS;
            case 25 -> RejectReason.INVALID_TRADER;
            default -> throw new JournalCorruptedException("unknown reject reason " + code);
        };
    }

    private static int cancelCode(CancelReason reason) {
        return switch (reason) {
            case CLIENT_REQUEST -> 1;
            case UNFILLED_MARKET_REMAINDER -> 2;
            case IMMEDIATE_OR_CANCEL -> 3;
            case FILL_OR_KILL -> 4;
            case SELF_TRADE_PREVENTION -> 5;
            case DAY_EXPIRED -> 6;
            case VOLATILITY_INTERRUPTION -> 7;
            case KILL_SWITCH -> 8;
            case MASS_CANCEL -> 9;
        };
    }

    private static CancelReason readCancelReason(DataInputStream in) throws IOException {
        byte code = in.readByte();
        return switch (code) {
            case 1 -> CancelReason.CLIENT_REQUEST;
            case 2 -> CancelReason.UNFILLED_MARKET_REMAINDER;
            case 3 -> CancelReason.IMMEDIATE_OR_CANCEL;
            case 4 -> CancelReason.FILL_OR_KILL;
            case 5 -> CancelReason.SELF_TRADE_PREVENTION;
            case 6 -> CancelReason.DAY_EXPIRED;
            case 7 -> CancelReason.VOLATILITY_INTERRUPTION;
            case 8 -> CancelReason.KILL_SWITCH;
            case 9 -> CancelReason.MASS_CANCEL;
            default -> throw new JournalCorruptedException("unknown cancel reason " + code);
        };
    }

    private static int tifCode(TimeInForce timeInForce) {
        return switch (timeInForce) {
            case GTC -> 1;
            case IOC -> 2;
            case FOK -> 3;
            case DAY -> 4;
        };
    }

    private static TimeInForce readTif(DataInputStream in) throws IOException {
        byte code = in.readByte();
        return switch (code) {
            case 1 -> TimeInForce.GTC;
            case 2 -> TimeInForce.IOC;
            case 3 -> TimeInForce.FOK;
            case 4 -> TimeInForce.DAY;
            default -> throw new JournalCorruptedException("unknown time in force " + code);
        };
    }

    private static void writeSelfTrade(DataOutputStream out, SelfTradeInstruction instruction) throws IOException {
        out.writeLong(instruction.group());
        out.writeByte(selfTradeModeCode(instruction.mode()));
    }

    private static SelfTradeInstruction readSelfTrade(DataInputStream in) throws IOException {
        long group = in.readLong();
        byte code = in.readByte();
        SelfTradeMode mode = switch (code) {
            case 1 -> SelfTradeMode.CANCEL_NEWEST;
            case 2 -> SelfTradeMode.CANCEL_OLDEST;
            case 3 -> SelfTradeMode.CANCEL_BOTH;
            default -> throw new JournalCorruptedException("unknown self-trade mode " + code);
        };
        return new SelfTradeInstruction(group, mode);
    }

    private static int selfTradeModeCode(SelfTradeMode mode) {
        return switch (mode) {
            case CANCEL_NEWEST -> 1;
            case CANCEL_OLDEST -> 2;
            case CANCEL_BOTH -> 3;
        };
    }

    /** A boolean is one byte, 0 or 1; anything else is corruption. */
    private static boolean readBoolean(DataInputStream in) throws IOException {
        byte code = in.readByte();
        return switch (code) {
            case 0 -> false;
            case 1 -> true;
            default -> throw new JournalCorruptedException("invalid boolean " + code);
        };
    }

    // ---- plumbing ---------------------------------------------------------------------------------

    @FunctionalInterface
    private interface Writer {
        void write(DataOutputStream out) throws IOException;
    }

    @FunctionalInterface
    private interface Reader<T> {
        T read(DataInputStream in) throws IOException;
    }

    private static byte[] encode(Writer writer) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            writer.write(out);
        } catch (IOException e) {
            throw new UncheckedIOException("in-memory encoding cannot fail", e);
        }
        return bytes.toByteArray();
    }

    /** Decodes a whole payload: a short payload, an invalid value or trailing bytes are corruption. */
    private static <T> T decode(byte[] payload, Reader<T> reader) throws JournalCorruptedException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            T value = reader.read(in);
            if (in.available() > 0) {
                throw new JournalCorruptedException(in.available() + " unexpected trailing bytes");
            }
            return value;
        } catch (JournalCorruptedException e) {
            throw e;
        } catch (EOFException e) {
            throw new JournalCorruptedException("record shorter than its type requires");
        } catch (IOException e) {
            throw new JournalCorruptedException("unreadable record: " + e.getMessage());
        }
    }
}
