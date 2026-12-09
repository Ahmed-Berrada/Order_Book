package io.github.ahmedberrada.lob.core;

import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * All resting orders of one side at one price, in arrival order (CT-002): the orders that show something first, then
 * the hidden orders of the large-in-scale waiver, each queue in arrival order (PW-005).
 */
final class PriceLevel {

    private final long priceTicks;
    private Order head;
    private Order tail;
    private Order hiddenHead;
    private Order hiddenTail;
    private int size;
    private int hiddenCount;
    private long totalQuantity;
    private long displayedQuantity;

    PriceLevel(long priceTicks) {
        this.priceTicks = priceTicks;
    }

    long priceTicks() {
        return priceTicks;
    }

    /** All executable quantity, hidden included. */
    long totalQuantity() {
        return totalQuantity;
    }

    /** The quantity the market may see (IC-002). */
    long displayedQuantity() {
        return displayedQuantity;
    }

    int orderCount() {
        return size;
    }

    /** The orders the market may see: all but the hidden ones (PW-006). */
    int displayedOrderCount() {
        return size - hiddenCount;
    }

    boolean isEmpty() {
        return size == 0;
    }

    /**
     * The queue in priority order: the shown orders oldest first, then the hidden ones oldest first (PW-005).
     * Read-only: do not change the level while iterating.
     */
    Iterable<Order> orders() {
        return () -> new Iterator<>() {
            private Order cursor = head != null ? head : hiddenHead;

            @Override
            public boolean hasNext() {
                return cursor != null;
            }

            @Override
            public Order next() {
                if (cursor == null) {
                    throw new NoSuchElementException();
                }
                Order current = cursor;
                cursor = cursor.next != null || current.hidden ? cursor.next : hiddenHead;
                return current;
            }
        };
    }

    /** Whether any resting order here belongs to a self-trade prevention group (SP-006). */
    boolean holdsGroup(long group) {
        for (Order order : orders()) {
            if (order.selfTrade.group() == group) {
                return true;
            }
        }
        return false;
    }

    /** The order with priority at this price: the oldest shown order, or else the oldest hidden one (PW-005). */
    Order first() {
        return head != null ? head : hiddenHead;
    }

    /** Joins the back of its queue (CT-005, PW-005). */
    void add(Order order) {
        link(order);
        totalQuantity += order.remainingQuantity;
        displayedQuantity += order.displayed;
    }

    private void link(Order order) {
        Order last = order.hidden ? hiddenTail : tail;
        order.previous = last;
        order.next = null;
        if (last == null) {
            if (order.hidden) {
                hiddenHead = order;
            } else {
                head = order;
            }
        } else {
            last.next = order;
        }
        if (order.hidden) {
            hiddenTail = order;
            hiddenCount++;
        } else {
            tail = order;
        }
        size++;
    }

    private void unlink(Order order) {
        if (order.previous == null) {
            if (order.hidden) {
                hiddenHead = order.next;
            } else {
                head = order.next;
            }
        } else {
            order.previous.next = order.next;
        }
        if (order.next == null) {
            if (order.hidden) {
                hiddenTail = order.previous;
            } else {
                tail = order.previous;
            }
        } else {
            order.next.previous = order.previous;
        }
        order.previous = null;
        order.next = null;
        if (order.hidden) {
            hiddenCount--;
        }
        size--;
    }

    /**
     * Fills the first order, at most what it can trade now (IC-003, PW-005). A fully filled order leaves the
     * queue; a partly filled one keeps its place; an iceberg whose peak is gone shows a new peak at the
     * back of the queue (IC-004). A hidden order shows nothing before or after (PW-006).
     *
     * @return whether the first order was an iceberg that refilled its peak
     */
    boolean fillFirst(long quantity) {
        Order first = first();
        first.remainingQuantity -= quantity;
        totalQuantity -= quantity;
        if (!first.hidden) {
            first.displayed -= quantity;
            displayedQuantity -= quantity;
        }
        if (first.remainingQuantity == 0) {
            unlink(first);
            return false;
        }
        if (first.displayed == 0 && !first.hidden) {
            unlink(first);
            first.displayed = first.peak(first.remainingQuantity);
            displayedQuantity += first.displayed;
            link(first);
            return true;
        }
        return false;
    }

    /**
     * Lowers an order's quantity without moving it in the queue; hidden quantity goes first (IC-005).
     * A fully visible order shows its whole remainder, so the same formula keeps it fully visible.
     */
    void reduce(Order order, long newQuantity) {
        long newDisplayed = Math.min(order.displayed, newQuantity);
        totalQuantity -= order.remainingQuantity - newQuantity;
        displayedQuantity -= order.displayed - newDisplayed;
        order.remainingQuantity = newQuantity;
        order.displayed = newDisplayed;
    }

    /** Changes how much of an order is shown (TP-003, TP-008). */
    void show(Order order, long newDisplayed) {
        displayedQuantity += newDisplayed - order.displayed;
        order.displayed = newDisplayed;
    }

    /** Removes an order from anywhere in the queue, in constant time (ADR-0016). */
    void remove(Order order) {
        unlink(order);
        totalQuantity -= order.remainingQuantity;
        displayedQuantity -= order.displayed;
    }
}
