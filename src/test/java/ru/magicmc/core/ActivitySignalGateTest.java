package ru.magicmc.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    @Test
    void freshMobTargetsAndPassivePistonMovementCannotFarmTicketsForHours() {
        ActivitySignalGate gate = new ActivitySignalGate(1.25, 3_000, 2_000, 600_000,
                600_000, 8, new ActivitySignalGate.Position("world", 0, 64, 0));
        ActivityTracker tracker = new ActivityTracker(3_600_000, 300_000, 3_600_000, 1);
        for (int second = 0; second <= 7_200; second += 4) {
            // Alternating piston displacement and entirely new mob UUIDs.
            gate.reanchor(new ActivitySignalGate.Position("world", second % 8 == 0 ? 0 : 2, 64, 0));
            boolean accepted = gate.acceptAction(ActivitySignalGate.Action.COMBAT, second * SECOND, "mob:" + second);
            assertEquals(second < 600, accepted);
            if (accepted) tracker.signal(second * SECOND);
            tracker.checkpoint(second * SECOND);
        }
        // The last accepted hit was at 596 seconds; only the ordinary AFK grace follows.
        ActivityTracker.Snapshot result = tracker.checkpoint(7_200 * SECOND);
        assertEquals(3_600_000 + 896_000, result.activeMillis());
        assertEquals(1, result.tickets()); // Existing tickets are preserved.
    }

    @Test
    void genuineMovementRearmsCombatAndOtherGameplayRemainsAvailable() {
        ActivitySignalGate gate = new ActivitySignalGate(1, 0, 0, 600_000, 600_000,
                8, new ActivitySignalGate.Position("world", 0, 64, 0));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.COMBAT, SECOND, "mob1"));
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.COMBAT, 601 * SECOND, "mob2"));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.BLOCK, 602 * SECOND, "block"));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.INTERACTION, 603 * SECOND, "craft"));
        // Reset and reanchor do not grant new combat credit, nor do short jitter and vertical jumps.
        gate.reset(new ActivitySignalGate.Position("world", 100, 64, 0));
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.COMBAT, 604 * SECOND, "mob3"));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 100, 80, 0), 605 * SECOND));
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.COMBAT, 606 * SECOND, "mob4"));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 104, 80, 0), 607 * SECOND));
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.COMBAT, 608 * SECOND, "mob5"));
        assertTrue(gate.acceptMovement(new ActivitySignalGate.Position("world", 108, 80, 0), 609 * SECOND));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.COMBAT, 610 * SECOND, "mob6"));
    }

    @Test
    void repeatedBackAndForthDoesNotRearmCombat() {
        ActivitySignalGate gate = new ActivitySignalGate(1, 0, 0, 600_000, 600_000,
                8, new ActivitySignalGate.Position("world", 0, 64, 0));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.COMBAT, SECOND, "mob1"));
        for (int second = 2; second <= 700; second++) {
            gate.acceptMovement(new ActivitySignalGate.Position("world", second % 2 == 0 ? 2 : 0, 64, 0), second * SECOND);
        }
        assertFalse(gate.acceptAction(ActivitySignalGate.Action.COMBAT, 701 * SECOND, "mob2"));
    }

    @Test
    void combatLimitCanBeDisabled() {
        ActivitySignalGate gate = new ActivitySignalGate(1, 0, 0, 600_000, 0,
                8, new ActivitySignalGate.Position("world", 0, 64, 0));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.COMBAT, SECOND, "mob1"));
        assertTrue(gate.acceptAction(ActivitySignalGate.Action.COMBAT, 10_000 * SECOND, "mob2"));
    }
}
