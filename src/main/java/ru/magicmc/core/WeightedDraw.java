package ru.magicmc.core;

import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;

/** Weighted draws without replacement of winners. A selected player's full weight is removed. */
public final class WeightedDraw {
    private WeightedDraw() {}

    public static List<Candidate> choose(List<Candidate> source, int count, RandomGenerator random) {
        if (count < 0) throw new IllegalArgumentException("Число призов не может быть отрицательным");
        List<Candidate> remaining = new ArrayList<>();
        for (Candidate candidate : source) {
            if (candidate.tickets() < 0) throw new IllegalArgumentException("Число билетов не может быть отрицательным");
            if (candidate.tickets() > 0) remaining.add(candidate);
        }
        List<Candidate> selected = new ArrayList<>();
        int limit = Math.min(count, remaining.size());
        while (selected.size() < limit) {
            long total = 0;
            for (Candidate candidate : remaining) total = Math.addExact(total, candidate.tickets());
            if (total <= 0) break;
            long point = random.nextLong(total);
            long boundary = 0;
            int winnerIndex = -1;
            for (int i = 0; i < remaining.size(); i++) {
                boundary = Math.addExact(boundary, remaining.get(i).tickets());
                if (point < boundary) {
                    winnerIndex = i;
                    break;
                }
            }
            if (winnerIndex < 0) throw new IllegalStateException("Не удалось определить победителя по весам");
            selected.add(remaining.remove(winnerIndex));
        }
        return List.copyOf(selected);
    }

    public record Candidate(String uuid, String name, long tickets) {
        public Candidate {
            if (uuid == null || uuid.isBlank() || name == null || name.isBlank()) {
                throw new IllegalArgumentException("UUID и имя участника обязательны");
            }
        }
    }
}
