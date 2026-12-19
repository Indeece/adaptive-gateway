package ru.indeece.gateway.adaptive;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.indeece.gateway.config.AdaptivePolicyProperties;

/** Проверяет численные границы политики и переходы между окнами на искусственных наблюдениях. */
class AdaptivePolicyTest {
    private final AdaptivePolicy policy = new AdaptivePolicy(new AdaptivePolicyProperties(2, 8, 10, 10000,
            Duration.ofMillis(40), Duration.ofMillis(80), 5, 20, 80, 70, 2, Duration.ofSeconds(2), Path.of("test.jsonl")));

    @ParameterizedTest
    @CsvSource({
            // Успехи availability, p90 в нс, ошибки availability, успехи/ошибки quotes, отказы, пик, действие.
            "10, 40000000, 0, 10, 0, 0, 4, INCREASE",
            "10, 40000001, 0, 10, 0, 0, 4, HOLD",
            "10, 79999999, 0, 10, 0, 0, 4, HOLD",
            "10, 80000000, 0,  0, 0, 0, 0, DECREASE",
            " 9, 80000000, 0, 10, 0, 0, 4, HOLD",
            "19, 10000000, 1, 19, 1, 1, 0, INCREASE",
            "18, 10000000, 1, 19, 1, 1, 0, HOLD",
            "19, 10000000, 1, 18, 1, 1, 0, HOLD",
            " 8, 10000000, 2,  0, 0, 0, 0, DECREASE",
            "17, 10000000, 4,  0, 0, 0, 0, HOLD",
            " 0, 10000000, 0,  8, 2, 0, 0, DECREASE",
            " 0, 10000000, 0, 17, 4, 0, 0, HOLD",
            " 0, 10000000, 9,  0, 0, 0, 0, HOLD",
            " 0, 10000000,10,  0, 0, 0, 0, DECREASE",
            " 0, 10000000, 0,  0,10, 0, 0, DECREASE",
            "10, 10000000, 0,  9, 0,99, 0, HOLD",
            "10, 10000000, 0, 10, 0,99, 0, INCREASE",
            "10, 10000000, 0, 10, 0, 0, 3, HOLD",
            " 0,        0, 0,  0, 0,99, 4, HOLD"
    })
    void classifiesTwoIdenticalWindows(int successes, long nanos, int failures, int quotes, int quoteFailures,
            int rejections, int active, LimitAction expected) {
        var stats = new WindowStats(Collections.nCopies(successes, nanos), failures, quotes, quoteFailures,
                rejections, active, false, false);
        var first = policy.evaluate(PolicyDecision.initial(4), stats);
        assertEquals(LimitAction.HOLD, first.action());
        assertEquals(expected, policy.evaluate(first, stats).action());
    }

    @Test
    void nearestRankUsesTheNinthOfTenAndTenthOfEleven() {
        var latencies = new ArrayList<>(Collections.nCopies(9, 40_000_000L));
        latencies.addFirst(80_000_000L);
        var ten = new WindowStats(latencies, 0, 10, 0, 1, 0, false, false);
        latencies.addFirst(80_000_000L);
        var eleven = new WindowStats(latencies, 0, 10, 0, 1, 0, false, false);
        assertEquals(40_000_000L, ten.availabilityP90Nanos());
        assertEquals(80_000_000L, eleven.availabilityP90Nanos());
    }

    @Test
    void decreasesThenRecoversAfterTwoHealthyWindows() {
        var bad = new WindowStats(List.of(), 10, 0, 0, 0, 0, false, false);
        var healthy = new WindowStats(Collections.nCopies(10, 1L), 0, 10, 0, 0, 4, false, false);
        var reduced = twice(8, bad);
        assertEquals(5, reduced.limit());
        var firstHealthy = policy.evaluate(reduced, healthy);
        assertEquals(5, firstHealthy.limit());
        assertEquals(6, policy.evaluate(firstHealthy, healthy).limit());
    }

    @Test
    void holdsAndResetsStreaksAtBothBounds() {
        var bad = new WindowStats(List.of(), 10, 0, 0, 0, 0, false, false);
        var atMin = twice(2, bad);
        assertEquals(2, atMin.limit());
        assertEquals(LimitAction.HOLD, atMin.action());
        assertEquals(0, atMin.badStreak());
        var demand = new WindowStats(Collections.nCopies(10, 1L), 0, 10, 0, 1, 0, false, false);
        var atMax = twice(8, demand);
        assertEquals(8, atMax.limit());
        assertEquals(LimitAction.HOLD, atMax.action());
        assertEquals(0, atMax.healthyStreak());
    }

    @Test
    void roundsDemandThresholdUpToFiveOfSixSlots() {
        var peakFour = new WindowStats(Collections.nCopies(10, 1L), 0, 10, 0, 0, 4, false, false);
        assertEquals(0, policy.evaluate(PolicyDecision.initial(6), peakFour).healthyStreak());
        var peakFive = new WindowStats(Collections.nCopies(10, 1L), 0, 10, 0, 0, 5, false, false);
        assertEquals(1, policy.evaluate(PolicyDecision.initial(6), peakFive).healthyStreak());
    }

    @Test
    void acceptsExactlyTheConfiguredNumberOfLatencies() {
        var full = new WindowStats(Collections.nCopies(10000, 1L), 0, 10, 0, 1, 0, false, false);
        assertEquals(LimitAction.INCREASE, twice(4, full).action());
    }

    @Test
    void unusableNeutralAndOppositeSignalsBreakBothStreaks() {
        var good = new WindowStats(Collections.nCopies(10, 1L), 0, 10, 0, 1, 0, false, false);
        var bad = new WindowStats(List.of(), 10, 0, 0, 0, 0, false, false);
        var firstBad = policy.evaluate(PolicyDecision.initial(4), bad);
        var firstGood = policy.evaluate(firstBad, good);
        assertEquals(0, firstGood.badStreak());
        assertEquals(1, firstGood.healthyStreak());
        assertEquals(0, policy.evaluate(firstGood, bad).healthyStreak());
        for (var previous : List.of(firstBad, firstGood)) {
            for (var window : List.of(new WindowStats(List.of(), 10, 0, 0, 1, 0, true, false),
                    new WindowStats(List.of(), 10, 0, 0, 1, 0, false, true),
                    new WindowStats(Collections.nCopies(10001, 1L), 0, 10, 0, 1, 0, false, false),
                    new WindowStats(Collections.nCopies(10, 50_000_000L), 0, 10, 0, 1, 0, false, false))) {
                var result = policy.evaluate(previous, window);
                assertEquals(LimitAction.HOLD, result.action());
                assertEquals(4, result.limit());
                assertEquals(0, result.badStreak());
                assertEquals(0, result.healthyStreak());
            }
        }
    }

    private PolicyDecision twice(int limit, WindowStats window) {
        return policy.evaluate(policy.evaluate(PolicyDecision.initial(limit), window), window);
    }
}
