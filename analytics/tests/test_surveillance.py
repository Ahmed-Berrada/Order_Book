import io
import unittest
from datetime import datetime, timedelta, timezone

from lob_analytics import surveillance
from lob_analytics.files import OrderRecord
from lob_analytics.surveillance import Thresholds

T0 = datetime(2026, 11, 26, 9, 0, tzinfo=timezone.utc)


def at(seconds):
    return T0 + timedelta(seconds=seconds)


def new(t, member, order, side, quantity, price=10_000):
    return OrderRecord(at(t), "PTX", member, str(order), "NEW_ORDER", side, str(quantity), "", "", str(price), "")


def cancel(t, member, order, quantity, reason="CLIENT_REQUEST"):
    return OrderRecord(at(t), "PTX", member, str(order), "ORDER_CANCELLED", "", str(quantity), "", reason, "", "")


def trade(t, taker, taker_order, aggressor_side, quantity, maker, maker_order):
    return OrderRecord(at(t), "PTX", taker, str(taker_order), "TRADE", aggressor_side, str(quantity), str(maker), "",
                       "10000", str(maker_order))


def background(start_order, members=(1, 2, 3, 4), count=20):
    """Ordinary orders of 10 lots that set the day's median order size."""
    return [new(i, members[i % len(members)], start_order + i, "BUY" if i % 2 else "SELL", 10) for i in range(count)]


class WashTradeTest(unittest.TestCase):

    def test_a_trade_between_two_orders_of_one_member_is_flagged_once_per_day(self):
        records = [trade(1, 7, 2, "BUY", 5, 7, 1), trade(2, 7, 4, "SELL", 3, 7, 3), trade(3, 7, 6, "BUY", 2, 8, 5)]
        (alert,) = surveillance.wash_trades(records)
        self.assertEqual((alert.kind, alert.member_id, alert.evidence["trades"], alert.evidence["quantity"]),
                         ("WASH_TRADE", 7, 2, 8))
        self.assertEqual(alert.evidence["orders"], [1, 2, 3, 4])

    def test_trades_between_members_are_not(self):
        self.assertEqual(surveillance.wash_trades([trade(1, 7, 2, "BUY", 5, 8, 1)]), [])


class SpoofingTest(unittest.TestCase):

    def scenario(self, *, size=100, cancelled_after=10, filled=0, other_side=True, reason="CLIENT_REQUEST",
                 maker_on_other_side=False):
        records = background(100)
        records.append(new(30, 5, 1, "BUY", size, 9_990))          # the large bid
        if filled:
            records.append(trade(31, 6, 50, "SELL", filled, 5, 1))  # part of it traded
        if other_side and maker_on_other_side:
            records.append(new(32, 5, 2, "SELL", 20, 10_010))
            records.append(trade(33, 6, 51, "BUY", 20, 5, 2))       # member 5 sells as the maker
        elif other_side:
            records.append(trade(33, 5, 3, "SELL", 20, 6, 52))      # member 5 sells as the taker
        records.append(cancel(30 + cancelled_after, 5, 1, size - filled, reason))
        return surveillance.spoofing(records)

    def test_a_large_order_cancelled_soon_after_its_member_traded_on_the_other_side(self):
        (alert,) = self.scenario()
        self.assertEqual((alert.kind, alert.member_id), ("SPOOFING", 5))
        self.assertEqual(alert.evidence["order_id"], 1)
        self.assertEqual(alert.evidence["quantity"], 100)
        self.assertEqual((alert.evidence["other_side_trades"], alert.evidence["other_side_quantity"]), (1, 20))
        self.assertIn("x10.0 the median", alert.summary)

    def test_trading_on_the_other_side_as_the_maker_counts_too(self):
        self.assertEqual(len(self.scenario(maker_on_other_side=True)), 1)

    def test_near_misses_are_not_flagged(self):
        self.assertEqual(self.scenario(size=40), [], "not large: x4 the median")
        self.assertEqual(self.scenario(cancelled_after=61), [], "held longer than the window")
        self.assertEqual(self.scenario(filled=20), [], "a fifth of it traded")
        self.assertEqual(self.scenario(other_side=False), [], "no trade on the other side")
        self.assertEqual(self.scenario(reason="KILL_SWITCH"), [], "cancelled by the venue, not the member")

    def test_thresholds_can_be_calibrated(self):
        records = background(100)
        records += [new(30, 5, 1, "BUY", 40), trade(33, 5, 3, "SELL", 20, 6, 52), cancel(40, 5, 1, 40)]
        self.assertEqual(surveillance.spoofing(records), [])
        self.assertEqual(len(surveillance.spoofing(records, Thresholds(spoof_size_multiple=3.0))), 1)


class ExcessiveCancellationTest(unittest.TestCase):

    def day(self, orders, cancels):
        records = [new(i, 9, i + 1, "BUY", 1) for i in range(orders)]
        records += [cancel(1_000 + i, 9, i + 1, 1) for i in range(cancels)]
        return surveillance.excessive_cancellation(records)

    def test_a_member_who_cancels_nearly_everything(self):
        (alert,) = self.day(50, 45)
        self.assertEqual((alert.kind, alert.member_id, alert.evidence), ("EXCESSIVE_CANCELLATION", 9,
                                                                         {"orders": 50, "cancelled": 45}))
        self.assertIn("90%", alert.summary)

    def test_a_mass_cancel_is_the_members_own_cancel(self):
        records = [new(i, 9, i + 1, "BUY", 1) for i in range(50)]
        records += [cancel(1_000, 9, i + 1, 1, reason="MASS_CANCEL") for i in range(45)]
        (alert,) = surveillance.excessive_cancellation(records)
        self.assertEqual(alert.evidence, {"orders": 50, "cancelled": 45})
        venue = [new(i, 9, i + 1, "BUY", 1) for i in range(50)] + [
            cancel(1_000, 9, i + 1, 1, reason="KILL_SWITCH") for i in range(50)]
        self.assertEqual(surveillance.excessive_cancellation(venue), [], "the operator's kill switch is not")
        operator = [new(i, 9, i + 1, "BUY", 1) for i in range(50)] + [new(100 + i, 0, 100 + i, "BUY", 1) for i in range(50)]
        operator += [cancel(1_000, 0, i + 1, 1, reason="MASS_CANCEL") for i in range(50)]
        operator += [cancel(1_000, 0, 100 + i, 1, reason="MASS_CANCEL") for i in range(45)]
        (alert,) = surveillance.excessive_cancellation(operator)
        self.assertEqual((alert.member_id, alert.evidence), (0, {"orders": 50, "cancelled": 45}),
                         "the operator's mass cancel of member 9's orders is not member 9's, nor counted for the operator")

    def test_below_either_threshold_nothing(self):
        self.assertEqual(self.day(49, 49), [], "too few orders to judge")
        self.assertEqual(self.day(50, 44), [], "88% cancelled")


def priced(t, taker, taker_order, aggressor_side, quantity, maker, maker_order, price, trader=0):
    """A trade at a price in ticks, by a taker's trader."""
    return OrderRecord(at(t), "PTX", taker, str(taker_order), "TRADE", aggressor_side, str(quantity), str(maker), "",
                       str(price), str(maker_order), trader, "0")


def venue(t, record, detail="", price=""):
    return OrderRecord(at(t), "PTX", 0, "", record, "", "", "", detail, str(price), "")


def quiet_morning():
    """Members 1 and 2 trade 10 lots at 10,000 ticks for the first 50 seconds: the price before anything happens."""
    return [priced(i * 10, 1 + i % 2, 100 + i, "BUY" if i % 2 else "SELL", 10, 2 - i % 2, 200 + i, 10_000)
            for i in range(6)]


class MarkingTheCloseTest(unittest.TestCase):
    """Continuous trading ends at 1,000 s; the window is the 300 s before."""

    def scenario(self, *, prices=(10_002, 10_004, 10_006), first=900, others=10, earlier=0, close=True,
                 thresholds=Thresholds()):
        records = quiet_morning()
        if earlier:
            records.append(priced(200, 5, 300, "BUY", earlier, 6, 301, 10_000))     # member 5's earlier buying
        times = (first, 950, 990)
        for i, (t, price) in enumerate(zip(times, prices)):
            records.append(priced(t, 5, 10 + i, "BUY", 10, 6, 20 + i, price, trader=3))
        if others:
            records.append(priced(960, 1, 30, "SELL", others, 2, 31, prices[1]))
        records.sort(key=lambda r: r.timestamp)
        if close:
            records.append(venue(1_000, "PHASE_CHANGED", "CONTINUOUS to CALL"))
        return surveillance.marking_the_close(records, thresholds)

    def test_a_member_buying_up_the_last_price_before_the_close(self):
        (alert,) = self.scenario()
        self.assertEqual((alert.kind, alert.member_id, alert.trade_date), ("MARKING_THE_CLOSE", 5, "2026-11-26"))
        e = alert.evidence
        self.assertEqual((e["side"], e["price_before_ticks"], e["close_price_ticks"], e["move_ticks"]),
                         ("BUY", 10_000, 10_006, 6))
        self.assertEqual((e["member_quantity"], e["window_quantity"], e["day_aggressive_quantity"], e["trades"]),
                         (30, 40, 30, 3))
        self.assertEqual((e["close_kind"], e["close"], e["sets_the_close"]),
                         ("CONTINUOUS to CALL", at(1_000).isoformat(), True))
        self.assertEqual((e["orders"], e["traders"]), ([10, 11, 12], [3]))
        self.assertIn("BUY 30 of 40 lots in the 300 s before the close (CONTINUOUS to CALL)", alert.summary)

    def test_selling_down_is_marking_too(self):
        records = quiet_morning() + [priced(900 + i, 5, 10 + i, "SELL", 10, 6, 20 + i, 9_998 - 2 * i)
                                     for i in range(3)]
        (alert,) = surveillance.marking_the_close(records)
        self.assertEqual((alert.evidence["side"], alert.evidence["move_ticks"]), ("SELL", -6))

    def test_the_end_of_the_day_is_a_close_without_a_phase_change(self):
        (alert,) = self.scenario(close=False)
        self.assertEqual((alert.evidence["close_kind"], alert.evidence["close"]), ("end of day", at(990).isoformat()))

    def test_boundaries(self):
        self.assertEqual(len(self.scenario(prices=(10_001, 10_003, 10_005))), 1, "a move of exactly 5 ticks")
        self.assertEqual(self.scenario(prices=(10_001, 10_002, 10_004)), [], "4 ticks")
        self.assertEqual(len(self.scenario(others=30)), 1, "exactly half the window's lots")
        self.assertEqual(self.scenario(others=31), [], "less than half")
        self.assertEqual(len(self.scenario(earlier=30)), 1, "exactly half of its day's buying")
        self.assertEqual(self.scenario(earlier=31), [], "buying all day, not only at the close")
        self.assertEqual(len(self.scenario(first=700)), 1, "300 s before the close is in the window")
        (alert,) = self.scenario(first=699, prices=(10_001, 10_004, 10_007))
        self.assertEqual((alert.evidence["member_quantity"], alert.evidence["price_before_ticks"]), (20, 10_001),
                         "699 s is before the window: its trade sets the price before")

    def test_thresholds_can_be_calibrated(self):
        self.assertEqual(self.scenario(prices=(10_001, 10_002, 10_004)), [])
        self.assertEqual(len(self.scenario(prices=(10_001, 10_002, 10_004),
                                           thresholds=Thresholds(close_min_move_ticks=4))), 1)
        self.assertEqual(self.scenario(thresholds=Thresholds(close_window_seconds=30)), [],
                         "in the last 30 s, member 5 bought 10 of 10 lots but the price before was 10,004")

    def test_not_aggression(self):
        records = quiet_morning() + [priced(900 + i, 6, 20 + i, "SELL", 10, 5, 10 + i, 10_002 + 2 * i)
                                     for i in range(3)]
        self.assertEqual(surveillance.marking_the_close(records), [], "member 5 bought as the maker")
        records = quiet_morning() + [priced(900 + i, 5, 10 + i, "BUY", 10, 5, 20 + i, 10_002 + 2 * i)
                                     for i in range(3)]
        self.assertEqual(surveillance.marking_the_close(records), [], "trades with itself: a wash trade alert")

    def test_an_uncross_is_not_aggression(self):
        records = quiet_morning() + [venue(1_000, "PHASE_CHANGED", "CONTINUOUS to CALL"),
                                     venue(1_060, "AUCTION_PRICE", price=10_010),
                                     priced(1_060, 5, 10, "BUY", 30, 6, 20, 10_010),
                                     venue(1_060, "PHASE_CHANGED", "CALL to CLOSED")]
        self.assertEqual(surveillance.marking_the_close(records), [],
                         "the uncross's taker is a convention (AU-002), and the day ended with the phase change")

    def test_a_late_cancel_does_not_move_the_end_of_day_close(self):
        records = quiet_morning() + [priced(900 + i, 5, 10 + i, "BUY", 10, 6, 20 + i, 10_002 + 2 * i) for i in range(3)]
        records.append(OrderRecord(at(2_000), "PTX", 6, "99", "ORDER_CANCELLED", "BUY", "1", "", "CLIENT_REQUEST"))
        (alert,) = surveillance.marking_the_close(records)
        self.assertEqual((alert.evidence["close_kind"], alert.evidence["close"]), ("end of day", at(902).isoformat()),
                         "the close is the day's last continuous trade, not its last record")

    def test_a_volatility_interruption_is_not_a_close(self):
        records = quiet_morning() + [priced(5_000, 5, 10, "BUY", 5, 6, 20, 10_002),
                                     priced(5_000, 5, 10, "BUY", 5, 7, 21, 10_006),
                                     venue(5_000, "PHASE_CHANGED", "CONTINUOUS to CALL"),
                                     venue(5_300, "AUCTION_PRICE", price=10_006),
                                     priced(5_300, 8, 50, "BUY", 10, 9, 51, 10_006),
                                     venue(5_300, "PHASE_CHANGED", "CALL to CONTINUOUS"),
                                     priced(6_000, 1, 60, "BUY", 10, 2, 61, 10_006),
                                     venue(20_000, "PHASE_CHANGED", "CONTINUOUS to CALL")]
        self.assertEqual(surveillance.marking_the_close(records), [],
                         "a sweep that trips an interruption is not marking: continuous trading resumed after it")

    def test_an_interruptions_uncross_is_not_in_a_later_closes_window(self):
        records = quiet_morning() + [priced(900, 5, 10, "BUY", 10, 6, 20, 10_002, trader=3),
                                     priced(950, 5, 11, "BUY", 10, 6, 21, 10_004, trader=3),
                                     venue(951, "PHASE_CHANGED", "CONTINUOUS to CALL"),
                                     venue(960, "AUCTION_PRICE", price=10_020),
                                     priced(960, 8, 50, "BUY", 100, 9, 51, 10_020),
                                     venue(960, "PHASE_CHANGED", "CALL to CONTINUOUS"),
                                     priced(990, 5, 12, "BUY", 10, 6, 22, 10_006, trader=3),
                                     venue(1_000, "PHASE_CHANGED", "CONTINUOUS to CALL")]
        (alert,) = surveillance.marking_the_close(records)
        e = alert.evidence
        self.assertEqual((e["close"], e["member_quantity"], e["window_quantity"], e["close_price_ticks"]),
                         (at(1_000).isoformat(), 30, 30, 10_006),
                         "the uncross's 100 lots and price are neither in the window's lots nor its move")

    def test_no_price_before_the_window_nothing_to_compare(self):
        records = [priced(900 + i, 5, 10 + i, "BUY", 10, 6, 20 + i, 10_002 + 2 * i) for i in range(3)]
        self.assertEqual(surveillance.marking_the_close(records), [])


class MomentumIgnitionTest(unittest.TestCase):
    """Member 5 buys from 100 s, then sells to member 7, which buys from it."""

    def scenario(self, *, times=(100, 102, 104), prices=(10_002, 10_004, 10_006), back=20, back_at=130,
                 back_price=10_007, orders=None, thresholds=Thresholds()):
        records = quiet_morning()
        for i, (t, price) in enumerate(zip(times, prices)):
            order = orders[i] if orders else 10 + i
            records.append(priced(t, 5, order, "BUY", 10, 6, 20 + i, price, trader=4))
        if back:
            records.append(priced(back_at, 7, 40, "BUY", back, 5, 50, back_price))      # member 5 sells as maker
        return surveillance.momentum_ignition(records, thresholds)

    def test_a_burst_that_moves_the_price_then_trading_back_into_it(self):
        (alert,) = self.scenario()
        self.assertEqual((alert.kind, alert.member_id), ("MOMENTUM_IGNITION", 5))
        e = alert.evidence
        self.assertEqual((e["side"], e["orders"], e["burst_quantity"], e["traders"]), ("BUY", [10, 11, 12], 30, [4]))
        self.assertEqual((e["price_before_ticks"], e["price_after_ticks"], e["move_ticks"]), (10_000, 10_006, 6))
        self.assertEqual((e["burst_average_ticks"], e["unwind_quantity"], e["unwind_average_ticks"]),
                         (10_004, 20, 10_007))
        self.assertEqual((e["burst_start"], e["burst_end"], e["unwind_end"]),
                         (at(100).isoformat(), at(104).isoformat(), at(130).isoformat()))
        self.assertIn("3 aggressive BUY orders in 4.0 s moved the price 6 ticks, then 20 of 30 lots traded back",
                      alert.summary)

    def test_selling_down_then_buying_back(self):
        records = quiet_morning() + [priced(100 + i, 5, 10 + i, "SELL", 10, 6, 20 + i, 9_998 - 2 * i)
                                     for i in range(3)]
        records.append(priced(120, 5, 14, "BUY", 30, 8, 41, 9_995))                   # member 5 buys as taker
        (alert,) = surveillance.momentum_ignition(records)
        self.assertEqual((alert.evidence["side"], alert.evidence["move_ticks"], alert.evidence["unwind_quantity"]),
                         ("SELL", 6, 30))

    def test_boundaries(self):
        self.assertEqual(len(self.scenario(times=(100, 105, 110))), 1, "three orders in exactly 10 s")
        self.assertEqual(self.scenario(times=(100, 105, 110.5)), [], "the third after the window")
        self.assertEqual(self.scenario(times=(100, 102)), [], "two orders")
        self.assertEqual(self.scenario(orders=(10, 10, 10)), [], "one order sweeping three levels")
        self.assertEqual(len(self.scenario(prices=(10_001, 10_003, 10_005))), 1, "exactly 5 ticks")
        self.assertEqual(self.scenario(prices=(10_001, 10_002, 10_004)), [], "4 ticks")
        self.assertEqual(len(self.scenario(back_at=164)), 1, "exactly 60 s after the burst")
        self.assertEqual(self.scenario(back_at=165), [], "too late")
        self.assertEqual(len(self.scenario(back=15)), 1, "exactly half the burst traded back")
        self.assertEqual(self.scenario(back=14), [], "less than half")
        self.assertEqual(self.scenario(back=0), [], "no trading back: a buyer, not an igniter")
        self.assertEqual(self.scenario(back_price=10_004), [], "at the burst's average: no profit")
        self.assertEqual(self.scenario(back_price=10_003), [], "at a loss")

    def test_a_later_small_order_does_not_hide_a_burst_already_traded_into(self):
        records = quiet_morning() + [priced(100, 5, 10, "BUY", 10, 6, 20, 10_002),
                                     priced(101, 5, 11, "BUY", 10, 6, 21, 10_004),
                                     priced(102, 5, 12, "BUY", 10, 6, 22, 10_006),
                                     priced(103, 7, 40, "BUY", 20, 5, 41, 10_008),    # member 5 sells as maker
                                     priced(109, 5, 13, "BUY", 1, 6, 23, 10_006)]     # then buys 1 lot, in 10 s
        (alert,) = surveillance.momentum_ignition(records)
        self.assertEqual((alert.evidence["orders"], alert.evidence["burst_end"], alert.evidence["unwind_quantity"]),
                         ([10, 11, 12], at(102).isoformat(), 20), "the burst ends where the member traded back")

    def test_the_longest_prefix_of_the_window_that_meets_the_thresholds(self):
        (alert,) = self.scenario(times=(100, 102, 104, 109), prices=(10_002, 10_004, 10_006, 10_000), back=15)
        self.assertEqual((alert.evidence["orders"], alert.evidence["move_ticks"]), ([10, 11, 12], 6),
                         "a fourth buy back at the price before: the whole window moved nothing, its first three did")

    def test_the_days_first_trades_have_no_price_before(self):
        records = [priced(100 + i, 5, 10 + i, "BUY", 10, 6, 20 + i, 10_002 + 2 * i) for i in range(3)]
        records.append(priced(130, 7, 40, "BUY", 20, 5, 14, 10_007))
        self.assertEqual(surveillance.momentum_ignition(records), [])

    def test_trades_with_itself_are_not_trading_back(self):
        records = quiet_morning() + [priced(100 + i, 5, 10 + i, "BUY", 10, 6, 20 + i, 10_002 + 2 * i)
                                     for i in range(3)]
        records.append(priced(130, 5, 15, "BUY", 20, 5, 14, 10_007))
        self.assertEqual(surveillance.momentum_ignition(records), [])

    def test_thresholds_can_be_calibrated(self):
        self.assertEqual(self.scenario(times=(100, 102)), [])
        self.assertEqual(len(self.scenario(times=(100, 102), prices=(10_003, 10_006),
                                           thresholds=Thresholds(ignition_min_orders=2))), 1)
        self.assertEqual(self.scenario(thresholds=Thresholds(ignition_reversal_seconds=20)), [])

    def test_one_alert_per_burst(self):
        (alert,) = self.scenario(times=(100, 101, 102, 103, 104), prices=(10_001, 10_002, 10_003, 10_004, 10_006),
                                 back=25)
        self.assertEqual(alert.evidence["orders"], [10, 11, 12, 13, 14])


class AllAlertsTest(unittest.TestCase):

    def test_the_kinds_come_in_order(self):
        records = background(100) + [trade(1, 7, 2, "BUY", 5, 7, 1)]
        records += [new(30, 5, 1, "BUY", 100), trade(33, 5, 3, "SELL", 20, 6, 52), cancel(40, 5, 1, 100)]
        self.assertEqual([a.kind for a in surveillance.alerts(records)], ["WASH_TRADE", "SPOOFING"])
        later = quiet_morning() + [priced(100 + i, 5, 10 + i, "BUY", 10, 6, 20 + i, 10_002 + 2 * i) for i in range(3)]
        later += [priced(130, 7, 40, "BUY", 20, 5, 50, 10_007)]
        later += [priced(900 + 45 * i, 5, 60 + i, "BUY", 10, 6, 70 + i, 10_008 + 2 * i) for i in range(3)]
        self.assertEqual([a.kind for a in surveillance.alerts(later)], ["MARKING_THE_CLOSE", "MOMENTUM_IGNITION"])


if __name__ == "__main__":
    unittest.main()
