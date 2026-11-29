package io.github.ahmedberrada.lob.core;

/** What a member has open in one place: how many orders and how much they could buy and sell (RK-002). */
final class Exposure {
    long orders;
    long buyQuantity;
    long sellQuantity;
    /** Price times open quantity, both sides, in ticks times lots (RK-008). */
    long notional;

    void add(Side side, long quantity, long priceTicks) {
        orders++;
        change(side, quantity, priceTicks);
    }

    void remove(Side side, long quantity, long priceTicks) {
        orders--;
        change(side, -quantity, priceTicks);
    }

    void change(Side side, long delta, long priceTicks) {
        // Plain long arithmetic: never throws mid-command, and adds and removes stay exactly consistent. Real values
        // (price times quantity summed over a member's orders) stay far below the range.
        notional += delta * priceTicks;
        if (side == Side.BUY) {
            buyQuantity += delta;
        } else {
            sellQuantity += delta;
        }
    }
}
