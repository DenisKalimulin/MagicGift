package ru.magicmc.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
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
        UUID player = UUID.randomUUID();
        JdbcStorage.PrizeConfig prize = new JdbcStorage.PrizeConfig(1, "Тестовый приз", "PAPER", "Описание", false,
                List.of("say {player}"));
        String raffleId;
        String winner;
        try (JdbcStorage first = new JdbcStorage(temporaryDirectory, settings)) {
            first.initialize();
            JdbcStorage.Raffle raffle = first.getOrCreateCurrent("Тест", now - 1_000, now + Duration.ofDays(1).toMillis(),
                    3_600_000, 1, List.of(prize));
            raffleId = raffle.id();
            first.saveContact(raffleId, player, "Tester", "@tester");
            first.register(raffleId, player, "Tester");
            first.saveProgress(raffleId, player, "Tester", 3_600_000);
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

        try (JdbcStorage recovered = new JdbcStorage(temporaryDirectory, settings)) {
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
        UUID player = UUID.randomUUID();
        List<JdbcStorage.PrizeConfig> prizes = List.of(
                new JdbcStorage.PrizeConfig(1, "Первый приз", "PAPER", "Описание", true, List.of()),
                new JdbcStorage.PrizeConfig(2, "Второй приз", "PAPER", "Описание", true, List.of()));
        String raffleId;
        try (JdbcStorage first = new JdbcStorage(temporaryDirectory, settings)) {
            first.initialize();
            JdbcStorage.Raffle raffle = first.getOrCreateCurrent("Тест reverse", now - 1_000, now + Duration.ofDays(1).toMillis(),
                    3_600_000, 1, prizes);
            raffleId = raffle.id();
            first.saveContact(raffleId, player, "Tester", "@tester");
            first.register(raffleId, player, "Tester");
            first.saveProgress(raffleId, player, "Tester", 3_600_000);
            JdbcStorage.DrawState draw = first.startDraw(raffleId, true);
            assertEquals(2, draw.prizes().getFirst().place());
            assertEquals(1, draw.prizes().getLast().place());
        }

        try (JdbcStorage recovered = new JdbcStorage(temporaryDirectory, settings)) {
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
        UUID player = UUID.randomUUID();
        JdbcStorage.PrizeConfig prize = new JdbcStorage.PrizeConfig(1, "Игровая награда", "PAPER", "Описание", false,
                List.of("say {player}"));
        try (JdbcStorage first = new JdbcStorage(temporaryDirectory, settings)) {
            first.initialize();
            JdbcStorage.Raffle raffle = first.getOrCreateCurrent("Тест", now - 1_000, now + Duration.ofDays(1).toMillis(),
                    3_600_000, 1, List.of(prize));
            first.saveContact(raffle.id(), player, "Tester", "@tester");
            first.register(raffle.id(), player, "Tester");
            first.saveProgress(raffle.id(), player, "Tester", 3_600_000);
            first.startDraw(raffle.id());
            first.revealPrize(raffle.id(), 1);
            first.resetRaffle(raffle.id(), "Следующий раунд", now, now + Duration.ofDays(2).toMillis(),
                    3_600_000, 1, List.of(prize));
            assertEquals(List.of(new JdbcStorage.RewardRef(raffle.id(), 1)), first.pendingRevealedRewards());
        }
        try (JdbcStorage recovered = new JdbcStorage(temporaryDirectory, settings)) {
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
}
