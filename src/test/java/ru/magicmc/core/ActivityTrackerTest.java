package ru.magicmc.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ActivityTrackerTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void countsOnlyUntilAfkDeadlineThenResumesOnNewAction() {
        ActivityTracker tracker = new ActivityTracker(0, 300_000, 3_600_000, 1);
        tracker.signal(0);
        assertEquals(120_000, tracker.checkpoint(120 * SECOND).activeMillis());
        assertEquals(300_000, tracker.checkpoint(600 * SECOND).activeMillis());
        tracker.signal(600 * SECOND);
        assertEquals(360_000, tracker.checkpoint(660 * SECOND).activeMillis());
    }

    @Test
    void reconnectDoesNotCreditTimeUntilARealSignal() {
        ActivityTracker tracker = new ActivityTracker(3_590_000, 300_000, 3_600_000, 1);
        assertEquals(3_590_000, tracker.checkpoint(10 * SECOND).activeMillis());
        tracker.signal(10 * SECOND);
        assertEquals(3_600_000, tracker.checkpoint(20 * SECOND).activeMillis());
        assertEquals(1, tracker.checkpoint(20 * SECOND).tickets());
    }

    @Test
    void pauseStopsCountingInAWorldWhereActivityIsDisabled() {
        ActivityTracker tracker = new ActivityTracker(0, 300_000, 3_600_000, 1);
        tracker.signal(0);
        assertEquals(5_000, tracker.pause(5 * SECOND).activeMillis());
        assertEquals(5_000, tracker.checkpoint(60 * SECOND).activeMillis());
        tracker.signal(60 * SECOND);
        assertEquals(10_000, tracker.checkpoint(65 * SECOND).activeMillis());
    }
}
