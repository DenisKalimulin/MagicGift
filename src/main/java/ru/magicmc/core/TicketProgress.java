package ru.magicmc.core;

/** Pure ticket arithmetic shared by runtime code and unit tests. */
public record TicketProgress(long activeMillis, long tickets, long remainderMillis, long millisUntilNext) {
    public static TicketProgress calculate(long activeMillis, long intervalMillis, long ticketsPerInterval) {
        if (activeMillis < 0 || intervalMillis <= 0 || ticketsPerInterval <= 0) {
            throw new IllegalArgumentException("Время и интервал должны быть положительными");
        }
        long intervals = activeMillis / intervalMillis;
        long tickets = Math.multiplyExact(intervals, ticketsPerInterval);
        long remainder = activeMillis % intervalMillis;
        return new TicketProgress(activeMillis, tickets, remainder, intervalMillis - remainder);
    }
}
