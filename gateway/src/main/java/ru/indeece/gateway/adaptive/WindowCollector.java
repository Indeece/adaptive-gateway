package ru.indeece.gateway.adaptive;

import java.util.function.Supplier;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import ru.indeece.gateway.admission.AdmissionSnapshot;
import ru.indeece.gateway.admission.QuoteAdmission;
import ru.indeece.gateway.monitoring.GatewayRoute;

/** Записывает завершения исходящих вызовов и передаёт закрытый буфер планировщику для расчёта p90. */
public final class WindowCollector {
    private final QuoteAdmission admission;
    private final int capacity;
    private WindowBuffer current;

    public WindowCollector(QuoteAdmission admission, int capacity) {
        this.admission = admission;
        this.capacity = capacity;
        current = new WindowBuffer(capacity);
    }

    public <T> T observe(GatewayRoute route, Supplier<T> upstreamCall) {
        long start = System.nanoTime();
        try {
            T response = upstreamCall.get();
            recordSuccess(route, System.nanoTime() - start);
            return response;
        } catch (RestClientResponseException error) {
            if (error.getStatusCode().is5xxServerError()) {
                recordFailure(route);
            }
            throw error;
        } catch (RestClientException error) {
            recordFailure(route);
            throw error;
        }
    }

    private synchronized void recordSuccess(GatewayRoute route, long nanos) {
        current.success(route, nanos);
    }

    private synchronized void recordFailure(GatewayRoute route) {
        current.failure(route);
    }

    public ClosedWindow closeWindow(boolean missedWindow) {
        var next = new WindowBuffer(capacity);
        WindowBuffer closed;
        AdmissionSnapshot demand;
        synchronized (this) {
            demand = admission.closeDemandWindow();
            closed = current;
            current = next;
        }
        return closed.finish(demand, missedWindow);
    }
}
