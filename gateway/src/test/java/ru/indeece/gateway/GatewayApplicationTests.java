package ru.indeece.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import ru.indeece.gateway.adaptive.AdaptivePolicy;
import ru.indeece.gateway.adaptive.PolicyDecision;
import ru.indeece.gateway.adaptive.WindowStats;
import ru.indeece.gateway.admission.QuoteAdmission;
import ru.indeece.gateway.config.AdaptivePolicyProperties;
import ru.indeece.gateway.dto.QuoteResponse;

/**
 * Проверяет загрузку настроек Gateway и пропуск запросов в B0.
 */
@SpringBootTest(properties = {"admission.mode=B0", "admission.quotes-limit=1"})
class GatewayApplicationTests {
    @Autowired
    private QuoteAdmission quoteAdmission;

    @Test
    void appliesConfiguredThresholdsToAvailabilityLatency(@Autowired AdaptivePolicyProperties settings) {
        var policy = new AdaptivePolicy(settings);
        var slowResponses = Collections.nCopies(10, Duration.ofMillis(80).toNanos());
        var slow = new WindowStats(slowResponses, 0, 0, 0, 0, 0, false, false);
        var first = policy.evaluate(PolicyDecision.initial(8), slow);
        assertEquals(8, first.limit());
        assertEquals(5, policy.evaluate(first, slow).limit());
    }

    @Test
    void b0DoesNotApplyLimitToOverlappingCalls() {
        QuoteResponse upstream = new QuoteResponse("SKU-001", true, BigDecimal.valueOf(100), "RUB");
        QuoteResponse result = quoteAdmission.execute(() -> quoteAdmission.execute(() -> upstream));

        assertSame(upstream, result);
    }

}
