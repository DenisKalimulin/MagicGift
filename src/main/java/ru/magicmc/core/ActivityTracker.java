package ru.magicmc.core;

/**
 * Tracks capped active-time windows. A meaningful signal starts or refreshes a window;
 * checkpoint credits time only up to AFK timeout and never counts idle gaps.
 */
public final class ActivityTracker {
    private static final long NO_SIGNAL = Long.MIN_VALUE;
    private final long afkTimeoutNanos;
    private final long intervalMillis;
    private final long ticketsPerInterval;
    private final long baseActiveMillis;
    private long lastSignalNanos = NO_SIGNAL;
    private long creditedThroughNanos = NO_SIGNAL;
    private long creditedNanos;

    public ActivityTracker(long existingActiveMillis, long afkTimeoutMillis, long intervalMillis, long ticketsPerInterval) {
        if (existingActiveMillis < 0 || afkTimeoutMillis <= 0 || intervalMillis <= 0 || ticketsPerInterval <= 0) {
            throw new IllegalArgumentException("Параметры активности должны быть положительными");
        }
        this.baseActiveMillis = existingActiveMillis;
        this.afkTimeoutNanos = Math.multiplyExact(afkTimeoutMillis, 1_000_000L);
        this.intervalMillis = intervalMillis;
        this.ticketsPerInterval = ticketsPerInterval;
    }

    public synchronized void signal(long nowNanos) {
        if (lastSignalNanos == NO_SIGNAL) {
            lastSignalNanos = nowNanos;
            creditedThroughNanos = nowNanos;
            return;
        }
        creditUntil(nowNanos);
        if (nowNanos - lastSignalNanos > afkTimeoutNanos) {
            creditedThroughNanos = nowNanos;
        }
        lastSignalNanos = nowNanos;
    }

    public synchronized Snapshot checkpoint(long nowNanos) {
        creditUntil(nowNanos);
        long millis = baseActiveMillis + creditedNanos / 1_000_000L;
        TicketProgress progress = TicketProgress.calculate(millis, intervalMillis, ticketsPerInterval);
        return new Snapshot(millis, progress.tickets(), progress.remainderMillis(), progress.millisUntilNext());
    }

    public synchronized Snapshot pause(long nowNanos) {
        Snapshot snapshot = checkpoint(nowNanos);
        lastSignalNanos = NO_SIGNAL;
        creditedThroughNanos = NO_SIGNAL;
        return snapshot;
    }

    private void creditUntil(long nowNanos) {
        if (lastSignalNanos == NO_SIGNAL) return;
        long activeDeadline = lastSignalNanos + afkTimeoutNanos;
        long end = nowNanos - activeDeadline >= 0 ? activeDeadline : nowNanos;
        if (creditedThroughNanos == NO_SIGNAL) creditedThroughNanos = lastSignalNanos;
        long delta = end - creditedThroughNanos;
        if (delta > 0) {
            creditedNanos = Math.addExact(creditedNanos, delta);
            creditedThroughNanos = end;
        }
    }

    public record Snapshot(long activeMillis, long tickets, long progressMillis, long millisUntilNext) {}
}
