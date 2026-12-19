package ru.indeece.gateway.adaptive;

import java.util.Arrays;
import ru.indeece.gateway.admission.AdmissionSnapshot;
import ru.indeece.gateway.monitoring.GatewayRoute;

/** Накопитель одного окна. После обмена буферов им владеет только планировщик. */
final class WindowBuffer {
    private final long[] latencies;
    private int successfulAvailability;
    private int availabilityFailures;
    private int successfulQuotes;
    private int quoteFailures;

    WindowBuffer(int capacity) {
        latencies = new long[capacity];
    }

    void success(GatewayRoute route, long nanos) {
        if (route == GatewayRoute.QUOTES) {
            successfulQuotes++;
            return;
        }
        if (successfulAvailability < latencies.length) {
            latencies[successfulAvailability] = nanos;
        }
        successfulAvailability++;
    }

    void failure(GatewayRoute route) {
        if (route == GatewayRoute.AVAILABILITY) {
            availabilityFailures++;
        } else {
            quoteFailures++;
        }
    }

    ClosedWindow finish(AdmissionSnapshot demand, boolean missedWindow) {
        int stored = Math.min(successfulAvailability, latencies.length);
        int dropped = successfulAvailability - stored;
        var samples = Arrays.stream(latencies, 0, stored).boxed().toList();
        var stats = new WindowStats(samples, availabilityFailures, successfulQuotes, quoteFailures,
                demand.rejections(), demand.peakAtAdmission(), dropped > 0, missedWindow);
        return new ClosedWindow(stats, demand, dropped);
    }
}
