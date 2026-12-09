package io.github.ahmedberrada.lob.fix;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** A scheduler whose time moves only when a test says so: a task runs, on the test's thread, once it is due. */
final class ManualScheduler implements DisconnectGuard.Scheduler {

    private record Task(long due, Runnable task) {
    }

    private long now;
    private final List<Task> tasks = new ArrayList<>();

    @Override
    public synchronized Runnable schedule(Runnable task, Duration delay) {
        Task scheduled = new Task(now + delay.toNanos(), task);
        tasks.add(scheduled);
        return () -> {
            synchronized (this) {
                tasks.remove(scheduled);
            }
        };
    }

    /** Moves time on, running every task due by then. */
    void advance(Duration duration) {
        List<Task> due;
        synchronized (this) {
            now += duration.toNanos();
            due = tasks.stream().filter(t -> t.due() <= now).toList();
            tasks.removeAll(due);
        }
        due.forEach(t -> t.task().run());
    }

    /** Tasks not yet run nor cancelled. */
    synchronized int scheduled() {
        return tasks.size();
    }
}
