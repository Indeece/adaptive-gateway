package ru.indeece.gateway.monitoring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.stereotype.Component;
import ru.indeece.gateway.admission.QuoteAdmission;
import ru.indeece.gateway.config.AdmissionMode;
import ru.indeece.gateway.config.QuoteAdmissionProperties;

/**
 * Публикует количество занятых слотов и длину очереди quotes в Gateway.
 */
@Component
public class QuoteAdmissionMetrics implements MeterBinder {
    private final QuoteAdmission admission;
    private final AdmissionMode mode;

    public QuoteAdmissionMetrics(QuoteAdmission admission, QuoteAdmissionProperties settings) {
        this.admission = admission;
        this.mode = settings.mode();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        registry.gauge("gateway.quotes.admitted", admission, QuoteAdmission::active);
        registry.gauge("gateway.quotes.queued", admission, QuoteAdmission::queued);
        if (mode != AdmissionMode.B0) {
            registry.gauge("gateway.quotes.limit", admission, value -> value.snapshot().limit());
        }
    }
}
