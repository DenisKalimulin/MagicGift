package ru.magicmc.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcStorageRecoveryTest {
    @TempDir Path temporaryDirectory;

    @Test
    void freezesWinnersAndDoesNotRepeatClaimedCommandAfterRestart() throws Exception {
        JdbcStorage.DatabaseSettings settings = new JdbcStorage.DatabaseSettings(
                "sqlite", "gift.db", "localhost", 3306, "magicgift", "", "", false, 5_000);
        long now = System.currentTimeMillis();
        MutableClock clock = new MutableClock(now);
        UUID player = UUID.randomUUID();
        JdbcStorage.PrizeConfig prize = new JdbcStorage.PrizeConfig(1, "Тестовый приз", "PAPER", "Описание", false,
                List.of("say {player}"));
        String raffleId;
        String winner;
        try (JdbcStorage first = new JdbcStorage(temporaryDirectory, settings, clock)) {
            first.initialize();
            JdbcStorage.Raffle raffle = first.getOrCreateCurrent("Тест", now - 1_000, now + Duration.ofDays(1).toMillis(),
                    3_600_000, 1, List.of(prize));
            raffleId = raffle.id();
            first.saveContact(raffleId, player, "Tester", "@tester");
            first.register(raffleId, player, "Tester");
            first.saveProgress(raffleId, player, "Tester", 3_600_000);
            clock.set(raffle.endsAt());
            JdbcStorage.DrawState draw = first.startDraw(raffleId);
            winner = draw.prizes().getFirst().winnerUuid();
            assertNotNull(winner);
            assertEquals(winner, first.startDraw(raffleId).prizes().getFirst().winnerUuid());
            assertEquals(List.of("Tester"), draw.entrantNames());
            assertThrows(IllegalStateException.class, () -> first.resetRaffle(raffleId, "Новый", now, now + 60_000,
                    3_600_000, 1, List.of(prize)));
            assertEquals(true, first.revealPrize(raffleId, 1));
            assertEquals("COMPLETED", first.getRaffle(raffleId).status());
            assertNotNull(first.claimNextCommand(raffleId, 1));
        }

        try (JdbcStorage recovered = new JdbcStorage(temporaryDirectory, settings, clock)) {
            recovered.initialize();
            assertEquals(1, recovered.recoverClaimedCommands());
            JdbcStorage.DrawState draw = recovered.startDraw(raffleId);
            assertEquals(winner, draw.prizes().getFirst().winnerUuid());
            assertNull(recovered.claimNextCommand(raffleId, 1));
            assertEquals("NEEDS_REVIEW", recovered.results(10).getFirst().deliveryState());
        }
    }

    @Test
    void preservesConfiguredReverseRevealOrderAfterRestart() throws Exception {
        JdbcStorage.DatabaseSettings settings = new JdbcStorage.DatabaseSettings(
                "sqlite", "reverse.db", "localhost", 3306, "magicgift", "", "", false, 5_000);
        long now = System.currentTimeMillis();
        MutableClock clock = new MutableClock(now);
        UUID player = UUID.randomUUID();
        List<JdbcStorage.PrizeConfig> prizes = List.of(
                new JdbcStorage.PrizeConfig(1, "Первый приз", "PAPER", "Описание", true, List.of()),
                new JdbcStorage.PrizeConfig(2, "Второй приз", "PAPER", "Описание", true, List.of()));
        String raffleId;
        try (JdbcStorage first = new JdbcStorage(temporaryDirectory, settings, clock)) {
            first.initialize();
            JdbcStorage.Raffle raffle = first.getOrCreateCurrent("Тест reverse", now - 1_000, now + Duration.ofDays(1).toMillis(),
                    3_600_000, 1, prizes);
            raffleId = raffle.id();
            first.saveContact(raffleId, player, "Tester", "@tester");
            first.register(raffleId, player, "Tester");
            first.saveProgress(raffleId, player, "Tester", 3_600_000);
            clock.set(raffle.endsAt());
            JdbcStorage.DrawState draw = first.startDraw(raffleId, true);
            assertEquals(2, draw.prizes().getFirst().place());
            assertEquals(1, draw.prizes().getLast().place());
            assertEquals(player.toString(), draw.prizes().getLast().winnerUuid());
            assertNull(draw.prizes().getFirst().winnerUuid());
        }

        try (JdbcStorage recovered = new JdbcStorage(temporaryDirectory, settings, clock)) {
            recovered.initialize();
            JdbcStorage.DrawState draw = recovered.startDraw(raffleId, false);
            assertEquals(List.of(2, 1), draw.prizes().stream().map(JdbcStorage.Prize::place).toList());
        }
    }

    @Test
    void resumesPendingAutomaticRewardEvenAfterItsRaffleWasArchived() throws Exception {
        JdbcStorage.DatabaseSettings settings = new JdbcStorage.DatabaseSettings(
                "sqlite", "archived-reward.db", "localhost", 3306, "magicgift", "", "", false, 5_000);
        long now = System.currentTimeMillis();
        MutableClock clock = new MutableClock(now);
        UUID player = UUID.randomUUID();
        JdbcStorage.PrizeConfig prize = new JdbcStorage.PrizeConfig(1, "Игровая награда", "PAPER", "Описание", false,
                List.of("say {player}"));
        try (JdbcStorage first = new JdbcStorage(temporaryDirectory, settings, clock)) {
            first.initialize();
            JdbcStorage.Raffle raffle = first.getOrCreateCurrent("Тест", now - 1_000, now + Duration.ofDays(1).toMillis(),
                    3_600_000, 1, List.of(prize));
            first.saveContact(raffle.id(), player, "Tester", "@tester");
            first.register(raffle.id(), player, "Tester");
            first.saveProgress(raffle.id(), player, "Tester", 3_600_000);
            clock.set(raffle.endsAt());
            first.startDraw(raffle.id());
            first.revealPrize(raffle.id(), 1);
            first.resetRaffle(raffle.id(), "Следующий раунд", now, now + Duration.ofDays(2).toMillis(),
                    3_600_000, 1, List.of(prize));
            assertEquals(List.of(new JdbcStorage.RewardRef(raffle.id(), 1)), first.pendingRevealedRewards());
        }
        try (JdbcStorage recovered = new JdbcStorage(temporaryDirectory, settings, clock)) {
            recovered.initialize();
            List<JdbcStorage.RewardRef> pending = recovered.pendingRevealedRewards();
            assertEquals(1, pending.size());
            JdbcStorage.CommandClaim claim = recovered.claimNextCommand(pending.getFirst().raffleId(), pending.getFirst().place());
            assertNotNull(claim);
            recovered.finishCommand(claim, true);
            assertTrue(recovered.pendingRevealedRewards().isEmpty());
            assertNull(recovered.claimNextCommand(claim.raffleId(), claim.place()));
        }
    }

    @Test
    void refusesEarlyDrawAndPrioritizesTopThreePrizesInReversePresentation() throws Exception {
        long now = 1_000_000_000L;
        MutableClock clock = new MutableClock(now);
        var settings = settings("fairness.db");
        List<JdbcStorage.PrizeConfig> prizes = java.util.stream.IntStream.rangeClosed(1, 7)
                .mapToObj(i -> new JdbcStorage.PrizeConfig(i, "Prize " + i, "PAPER", "Description", true, List.of()))
                .toList();
        try (JdbcStorage storage = new JdbcStorage(temporaryDirectory, settings, clock)) {
            storage.initialize();
            var raffle = storage.getOrCreateCurrent("Fair", now - 1, now + 1000, 1000, 1, prizes);
            for (int i = 0; i < 3; i++) {
                UUID uuid = UUID.randomUUID();
                storage.saveContact(raffle.id(), uuid, "Tester" + i, "@tester" + i);
                assertTrue(storage.register(raffle.id(), uuid, "Tester" + i));
                storage.saveProgress(raffle.id(), uuid, "Tester" + i, 1000);
            }
            assertThrows(IllegalStateException.class, () -> storage.startDraw(raffle.id(), true));
            assertEquals("OPEN", storage.getRaffle(raffle.id()).status());
            assertThrows(IllegalStateException.class, () -> storage.resetRaffle(raffle.id(), "New", now, now + 2000, 1000, 1, prizes));
            assertEquals("OPEN", storage.getRaffle(raffle.id()).status());
            clock.set(raffle.endsAt());
            var drawing = storage.startDraw(raffle.id(), true);
            assertEquals(List.of(7,6,5,4,3,2,1), drawing.prizes().stream().map(JdbcStorage.Prize::place).toList());
            assertEquals(List.of(3,2,1), drawing.prizes().stream().filter(p -> p.winnerUuid() != null).map(JdbcStorage.Prize::place).toList());
            assertEquals(3L, drawing.prizes().stream().filter(p -> p.winnerUuid() != null).map(JdbcStorage.Prize::winnerUuid).distinct().count());
            assertEquals(drawing.prizes(), storage.startDraw(raffle.id(), false).prizes());
        }
    }

    @Test
    void failedRewardCommandBlocksFollowingCommandsUntilManuallyReconciled() throws Exception {
        long now = 1_000_000_000L;
        MutableClock clock = new MutableClock(now);
        var settings = settings("review-command.db");
        var prize = new JdbcStorage.PrizeConfig(1, "Prize", "PAPER", "Description", false, List.of("say first", "say second"));
        String raffleId;
        try (JdbcStorage storage = new JdbcStorage(temporaryDirectory, settings, clock)) {
            storage.initialize();
            var raffle = storage.getOrCreateCurrent("Review", now - 1, now + 1000, 1000, 1, List.of(prize));
            raffleId = raffle.id();
            UUID uuid = UUID.randomUUID();
            storage.saveContact(raffleId, uuid, "Tester", "@tester");
            assertTrue(storage.register(raffleId, uuid, "Tester"));
            storage.saveProgress(raffleId, uuid, "Tester", 1000);
            clock.set(raffle.endsAt());
            storage.startDraw(raffleId);
            storage.revealPrize(raffleId, 1);
            var claim = storage.claimNextCommand(raffleId, 1);
            assertEquals(0, claim.commandIndex());
            assertNull(storage.claimNextCommand(raffleId, 1));
            storage.finishCommand(claim, false);
            assertTrue(storage.pendingRevealedRewards().isEmpty());
        }
        try (JdbcStorage recovered = new JdbcStorage(temporaryDirectory, settings, clock)) {
            recovered.initialize();
            recovered.recoverClaimedCommands();
            assertNull(recovered.claimNextCommand(raffleId, 1));
            assertTrue(recovered.confirmReviewedCommand(raffleId, 1, 0));
            assertEquals(1, recovered.claimNextCommand(raffleId, 1).commandIndex());
            assertEquals(false, recovered.confirmReviewedCommand(raffleId, 1, 0));
        }
    }

    @Test
    void archivedManualPrizeRemainsAddressableAndCanBeMarkedDelivered() throws Exception {
        long now = 1_000_000_000L;
        var clock = new MutableClock(now);
        var prize = new JdbcStorage.PrizeConfig(1, "Prize", "PAPER", "Description", true, List.of());
        try (JdbcStorage storage = new JdbcStorage(temporaryDirectory, settings("manual.db"), clock)) {
            storage.initialize();
            var old = storage.getOrCreateCurrent("Old", now - 1, now + 1000, 1000, 1, List.of(prize));
            UUID uuid = UUID.randomUUID();
            storage.saveContact(old.id(), uuid, "Tester", "@tester");
            assertTrue(storage.register(old.id(), uuid, "Tester"));
            storage.saveProgress(old.id(), uuid, "Tester", 1000);
            clock.set(old.endsAt());
            storage.startDraw(old.id());
            storage.revealPrize(old.id(), 1);
            var newRound = storage.resetRaffle(old.id(), "New", now, now + 10000, 1000, 1, List.of(prize));
            assertNull(storage.getContact(newRound.id(), "Tester"));
            assertEquals("@tester", storage.getContact(old.id(), "Tester"));
            assertTrue(storage.markManualDelivered(old.id(), 1));
            assertEquals(false, storage.markManualDelivered(old.id(), 1));
        }
    }

    private static JdbcStorage.DatabaseSettings settings(String file) {
        return new JdbcStorage.DatabaseSettings("sqlite", file, "localhost", 3306, "magicgift", "", "", false, 5000);
    }

    private static final class MutableClock extends Clock {
        private long now;
        MutableClock(long now) { this.now = now; }
        void set(long now) { this.now = now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) throw new UnsupportedOperationException("test UTC only");
            return this;
        }
        @Override public Instant instant() { return Instant.ofEpochMilli(now); }
        @Override public long millis() { return now; }
    }
}
