package ru.indeece.gateway.adaptive;

import java.util.List;

/** Сохраняет исходы вызовов и признаки спроса за одно завершённое окно одного лимита. */
public record WindowStats(List<Long> availabilityLatencyNanos, int availabilityFailures, int successfulQuotes,
        int quoteFailures, int localQuoteRejections, int maxActiveQuotes, boolean overflow, boolean missedWindow) {
    public WindowStats {
        availabilityLatencyNanos = availabilityLatencyNanos.stream().sorted().toList();
        if (availabilityFailures < 0 || successfulQuotes < 0 || quoteFailures < 0 || localQuoteRejections < 0
                || maxActiveQuotes < 0 || availabilityLatencyNanos.stream().anyMatch(value -> value < 0)) {
            throw new IllegalArgumentException("Счётчики и длительности окна должны быть неотрицательными");
        }
    }

    long availabilityP90Nanos() {
        int rank = Math.toIntExact(Math.ceilDiv(9L * availabilityLatencyNanos.size(), 10));
        return availabilityLatencyNanos.get(rank - 1);
    }

    boolean hasQuoteDemand(int limit, int demandPercent) {
        long threshold = Math.ceilDiv((long) demandPercent * limit, 100);
        return localQuoteRejections > 0 || maxActiveQuotes >= threshold;
    }
}
