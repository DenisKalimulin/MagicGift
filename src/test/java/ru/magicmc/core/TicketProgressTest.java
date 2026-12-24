package ru.magicmc.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TicketProgressTest {
    @Test
    void awardsOnlyAtWholeIntervalBoundaries() {
        assertEquals(0, TicketProgress.calculate(3_599_999, 3_600_000, 1).tickets());
        assertEquals(3_599_999, TicketProgress.calculate(3_599_999, 3_600_000, 1).activeMillis());
        assertEquals(1, TicketProgress.calculate(3_600_000, 3_600_000, 1).tickets());
        assertEquals(3_600_000, TicketProgress.calculate(3_600_000, 3_600_000, 1).millisUntilNext());
    }

    @Test
    void supportsSeveralTicketsPerIntervalAndRejectsInvalidValues() {
        TicketProgress progress = TicketProgress.calculate(7_200_000, 3_600_000, 2);
        assertEquals(4, progress.tickets());
        assertEquals(0, progress.remainderMillis());
        assertThrows(IllegalArgumentException.class, () -> TicketProgress.calculate(-1, 1000, 1));
        assertThrows(IllegalArgumentException.class, () -> TicketProgress.calculate(1, 0, 1));
    }
}
