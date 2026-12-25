package ru.magicmc.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ParticipationSlotTest {
    @Test
    void openRoundShowsNonClickableParticipationStatusEvenAfterCutoff() {
        assertEquals(ParticipationSlot.PARTICIPATING, ParticipationSlot.select(true, true, true));
        assertEquals(ParticipationSlot.PARTICIPATING, ParticipationSlot.select(true, true, false));
        assertFalse(ParticipationSlot.PARTICIPATING.canClick(ParticipationSlot.PARTICIPATING));
        // A stale green indicator must not delete contact if the draw has since started.
        assertFalse(ParticipationSlot.PARTICIPATING.canClick(ParticipationSlot.DELETE_CONTACT));
    }

    @Test
    void joiningAndPostDrawContactDeletionRemainDistinctActions() {
        assertEquals(ParticipationSlot.JOIN, ParticipationSlot.select(false, true, true));
        assertEquals(ParticipationSlot.REGISTRATION_CLOSED, ParticipationSlot.select(false, true, false));
        assertEquals(ParticipationSlot.DELETE_CONTACT, ParticipationSlot.select(true, false, false));
        assertTrue(ParticipationSlot.JOIN.canClick(ParticipationSlot.JOIN));
        assertTrue(ParticipationSlot.DELETE_CONTACT.canClick(ParticipationSlot.DELETE_CONTACT));
        assertFalse(ParticipationSlot.JOIN.canClick(ParticipationSlot.DELETE_CONTACT));
        assertFalse(ParticipationSlot.DELETE_CONTACT.canClick(ParticipationSlot.JOIN));
        assertFalse(ParticipationSlot.REGISTRATION_CLOSED.canClick(ParticipationSlot.JOIN));
    }
}
