package ru.magicmc.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.random.RandomGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WeightedDrawTest {
    @Test
    void usesIntegerWeightIntervalsAtTheirBoundaries() {
        List<WeightedDraw.Candidate> candidates = List.of(
                new WeightedDraw.Candidate("a", "A", 2),
                new WeightedDraw.Candidate("b", "B", 3));
        assertEquals("A", WeightedDraw.choose(candidates, 1, fixed(1)).getFirst().name());
        assertEquals("B", WeightedDraw.choose(candidates, 1, fixed(2)).getFirst().name());
    }

    @Test
    void removesEveryTicketOfWinnerAndHandlesWeightsOverIntegerRange() {
        List<WeightedDraw.Candidate> candidates = List.of(
                new WeightedDraw.Candidate("heavy", "Heavy", Long.MAX_VALUE / 3),
                new WeightedDraw.Candidate("light", "Light", 7));
        List<WeightedDraw.Candidate> winners = WeightedDraw.choose(candidates, 2, fixed(0));
        assertEquals(2, winners.size());
        assertNotEquals(winners.get(0).uuid(), winners.get(1).uuid());
        assertEquals(1, WeightedDraw.choose(List.of(candidates.get(1)), 7, fixed(0)).size());
        assertEquals(0, WeightedDraw.choose(List.of(new WeightedDraw.Candidate("zero", "Zero", 0)), 1, fixed(0)).size());
        assertThrows(IllegalArgumentException.class,
                () -> WeightedDraw.choose(List.of(new WeightedDraw.Candidate("bad", "Bad", -1)), 1, fixed(0)));
    }

    private RandomGenerator fixed(long value) {
        return new RandomGenerator() {
            @Override public long nextLong() { return value; }
            @Override public long nextLong(long bound) { return Math.min(value, bound - 1); }
        };
    }
}
