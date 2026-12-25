package ru.magicmc.core;

/** Keeps the rendered participation control and its click eligibility in sync. */
public enum ParticipationSlot {
    JOIN, REGISTRATION_CLOSED, PARTICIPATING, DELETE_CONTACT;

    public static ParticipationSlot select(boolean participating, boolean raffleOpen, boolean registrationOpen) {
        if (participating) return raffleOpen ? PARTICIPATING : DELETE_CONTACT;
        return registrationOpen ? JOIN : REGISTRATION_CLOSED;
    }

    /** Never treat an informational or stale button as a destructive action. */
    public boolean canClick(ParticipationSlot current) {
        return this == current && (this == JOIN || this == DELETE_CONTACT);
    }
}
