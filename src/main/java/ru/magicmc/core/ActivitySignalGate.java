package ru.magicmc.core;

import java.util.EnumMap;
import java.util.Map;

/** Filters camera-only changes, tiny movement jitter and repeated action spam. */
public final class ActivitySignalGate {
    private final double minimumDistanceSquared;
    private final long movementCooldownNanos;
    private final long actionCooldownNanos;
    private final long repeatWindowNanos;
    private final long stationaryCombatLimitNanos;
    private final double combatResetDistanceSquared;
    private long combatStartedAt = Long.MIN_VALUE;
    private double combatTravelX;
    private double combatTravelZ;
    private final Map<Action, Long> lastActions = new EnumMap<>(Action.class);
    private final Map<String, Long> lastTargets = new java.util.HashMap<>();
    private Position movementAnchor;
    private long lastMovement = Long.MIN_VALUE;
    private int reversalsInWindow;
    private double lastDirectionX;
    private double lastDirectionY;
    private double lastDirectionZ;

    public ActivitySignalGate(double minimumDistance, long movementCooldownMillis, long actionCooldownMillis, Position initialPosition) {
        this(minimumDistance, movementCooldownMillis, actionCooldownMillis, 300_000, initialPosition);
    }

    public ActivitySignalGate(double minimumDistance, long movementCooldownMillis, long actionCooldownMillis,
                              long repeatWindowMillis, Position initialPosition) {
        this(minimumDistance, movementCooldownMillis, actionCooldownMillis, repeatWindowMillis,
                600_000, 8.0, initialPosition);
    }

    public ActivitySignalGate(double minimumDistance, long movementCooldownMillis, long actionCooldownMillis,
                              long repeatWindowMillis, long stationaryCombatLimitMillis,
                              double combatResetDistance, Position initialPosition) {
        if (minimumDistance <= 0 || movementCooldownMillis < 0 || actionCooldownMillis < 0 || repeatWindowMillis <= 0
                || stationaryCombatLimitMillis < 0 || !Double.isFinite(combatResetDistance) || combatResetDistance <= 0) {
            throw new IllegalArgumentException("Порог активности задан некорректно");
        }
        minimumDistanceSquared = minimumDistance * minimumDistance;
        movementCooldownNanos = Math.multiplyExact(movementCooldownMillis, 1_000_000L);
        actionCooldownNanos = Math.multiplyExact(actionCooldownMillis, 1_000_000L);
        repeatWindowNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(repeatWindowMillis);
        stationaryCombatLimitNanos = Math.multiplyExact(stationaryCombatLimitMillis, 1_000_000L);
        combatResetDistanceSquared = combatResetDistance * combatResetDistance;
        movementAnchor = initialPosition;
    }

    public boolean acceptMovement(Position position, long nowNanos) {
        if (movementAnchor == null || !movementAnchor.world().equals(position.world())) {
            movementAnchor = position;
            lastMovement = Long.MIN_VALUE;
            return false;
        }
        double dx = position.x() - movementAnchor.x();
        double dy = position.y() - movementAnchor.y();
        double dz = position.z() - movementAnchor.z();
        if (dx * dx + dy * dy + dz * dz < minimumDistanceSquared) return false;
        if (lastMovement != Long.MIN_VALUE && nowNanos - lastMovement < movementCooldownNanos) return false;
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double directionX = dx / length;
        double directionY = dy / length;
        double directionZ = dz / length;
        if (lastMovement != Long.MIN_VALUE) {
            double dot = directionX * lastDirectionX + directionY * lastDirectionY + directionZ * lastDirectionZ;
            if (dot < -0.85) {
                reversalsInWindow++;
                movementAnchor = position;
                lastMovement = nowNanos;
                lastDirectionX = directionX;
                lastDirectionY = directionY;
                lastDirectionZ = directionZ;
                if (reversalsInWindow >= 2) return false;
                recordActiveTravel(dx, dz);
                return true;
            }
        }
        reversalsInWindow = 0;
        movementAnchor = position;
        lastMovement = nowNanos;
        lastDirectionX = directionX;
        lastDirectionY = directionY;
        lastDirectionZ = directionZ;
        recordActiveTravel(dx, dz);
        return true;
    }

    // Only accepted input-driven horizontal movement may rearm combat. Passive
    // relocation and movement resets leave this budget intact; vertical jumps and
    // short back-and-forth motion cannot accumulate net displacement.
    private void recordActiveTravel(double dx, double dz) {
        if (combatStartedAt == Long.MIN_VALUE) return;
        combatTravelX += dx;
        combatTravelZ += dz;
        if (combatTravelX * combatTravelX + combatTravelZ * combatTravelZ >= combatResetDistanceSquared) {
            combatStartedAt = Long.MIN_VALUE;
            combatTravelX = combatTravelZ = 0;
        }
    }

    public boolean acceptAction(Action action, long nowNanos) {
        return acceptAction(action, nowNanos, "");
    }

    public boolean acceptAction(Action action, long nowNanos, String target) {
        Long previous = lastActions.get(action);
        if (previous != null && nowNanos - previous < actionCooldownNanos) return false;
        lastTargets.entrySet().removeIf(entry -> nowNanos - entry.getValue() >= repeatWindowNanos);
        String normalizedTarget = target == null ? "" : target;
        String key = action.name() + ":" + normalizedTarget;
        Long sameTarget = normalizedTarget.isBlank() ? null : lastTargets.get(key);
        if (sameTarget != null) return false;
        // A stream of new mob UUIDs is not evidence that the player is present.
        // Repeated combat alone has a bounded active window until actual travel.
        if (action == Action.COMBAT && stationaryCombatLimitNanos > 0) {
            if (combatStartedAt == Long.MIN_VALUE) combatStartedAt = nowNanos;
            else if (nowNanos - combatStartedAt >= stationaryCombatLimitNanos) return false;
        }
        lastActions.put(action, nowNanos);
        if (!normalizedTarget.isBlank()) lastTargets.put(key, nowNanos);
        return true;
    }

    /** A passive displacement should not accumulate toward the next active move. */
    public void reanchor(Position position) { movementAnchor = position; }

    public void reset(Position position) {
        movementAnchor = position;
        lastMovement = Long.MIN_VALUE;
        reversalsInWindow = 0;
        lastDirectionX = 0;
        lastDirectionY = 0;
        lastDirectionZ = 0;
    }

    public enum Action { BLOCK, INTERACTION, COMBAT }
    public record Position(String world, double x, double y, double z) {
        public Position { if (world == null) throw new IllegalArgumentException("Мир не задан"); }
    }
}
