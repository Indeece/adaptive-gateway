package ru.indeece.gateway.adaptive;

import java.util.Arrays;
import java.util.List;

/** Сохраняет исходы вызовов и признаки спроса за одно завершённое окно одного лимита. */
public record WindowStats(List<Long> availabilityLatencyNanos, int availabilityFailures, int successfulQuotes,
        int quoteFailures, int localQuoteRejections, int maxActiveQuotes, boolean overflow, boolean missedWindow) {
    public WindowStats {
        availabilityLatencyNanos = List.copyOf(availabilityLatencyNanos);
        if (availabilityFailures < 0 || successfulQuotes < 0 || quoteFailures < 0 || localQuoteRejections < 0
                || maxActiveQuotes < 0 || availabilityLatencyNanos.stream().anyMatch(value -> value < 0)) {
            throw new IllegalArgumentException("Счётчики и длительности окна должны быть неотрицательными");
        }
    }

    long availabilityP90Nanos() {
        long[] sorted = availabilityLatencyNanos.stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(sorted);
        int rank = Math.toIntExact(Math.ceilDiv(9L * sorted.length, 10));
        return sorted[rank - 1];
    }
}
