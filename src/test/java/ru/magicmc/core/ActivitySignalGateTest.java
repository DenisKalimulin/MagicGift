package ru.magicmc.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ActivitySignalGateTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void ignoresRotationJitterAndFastMovementSpamButAcceptsNormalTravel() {
        ActivitySignalGate gate = new ActivitySignalGate(1.25, 3_000, 2_000,
                new ActivitySignalGate.Position("world", 0, 64, 0));
        assertFalse(gate.acceptMovement(new ActivitySignalGate.Position("world", 0, 64, 0), 1 * SECOND));
        assertFalse(gate.acceptMovement(new ActivitySignalGate.Position("world", 0.4, 64, 0.1), 2 * SECOND));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 1.3, 64, 0), 3 * SECOND));
        assertFalse(gate.acceptMovement(new ActivitySignalGate.Position("world", 2.8, 64, 0), 4 * SECOND));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 2.8, 64, 0), 6 * SECOND));
    }

    @Test
    void stopsARepeatedBackAndForthMovementPattern() {
        ActivitySignalGate gate = new ActivitySignalGate(1, 3_000, 2_000,
                new ActivitySignalGate.Position("world", 0, 64, 0));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 2, 64, 0), 1 * SECOND));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 0, 64, 0), 5 * SECOND));
        assertFalse(gate.acceptMovement(new ActivitySignalGate.Position("world", 2, 64, 0), 9 * SECOND));
        for (int second = 13; second <= 700; second += 4) {
            double x = ((second - 13) / 4) % 2 == 0 ? 0 : 2;
            assertFalse(gate.acceptMovement(new ActivitySignalGate.Position("world", x, 64, 0), second * SECOND));
        }
    }

    @Test
    void passiveDisplacementDoesNotAccumulateIntoAnActiveMovement() {
        ActivitySignalGate gate = new ActivitySignalGate(1.25, 3_000, 2_000,
                new ActivitySignalGate.Position("world", 0, 64, 0));
        gate.reanchor(new ActivitySignalGate.Position("world", 30, 64, 0));
        assertFalse(gate.acceptMovement(new ActivitySignalGate.Position("world", 30.3, 64, 0), SECOND));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 32, 64, 0), 4 * SECOND));
    }

    @Test
    void rejectsActionsSpammedInsideConfiguredCooldownAndResetsForWorldChange() {
        ActivitySignalGate gate = new ActivitySignalGate(1, 1_000, 2_000,
                new ActivitySignalGate.Position("world", 0, 64, 0));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 1 * SECOND));
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 2 * SECOND));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 3 * SECOND));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 5 * SECOND, "lever@10,64,10"));
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 7 * SECOND, "lever@10,64,10"));
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 100 * SECOND, "lever@10,64,10"));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 306 * SECOND, "lever@10,64,10"));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 607 * SECOND, "lever@10,64,10"));
        assertFalse(gate.acceptMovement(new ActivitySignalGate.Position("nether", 100, 64, 100), 4 * SECOND));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("nether", 102, 64, 100), 5 * SECOND));
    }
}
