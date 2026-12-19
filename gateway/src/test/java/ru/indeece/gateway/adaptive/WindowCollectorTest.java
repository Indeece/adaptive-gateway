package ru.indeece.gateway.adaptive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.indeece.gateway.monitoring.GatewayRoute.AVAILABILITY;
import static ru.indeece.gateway.monitoring.GatewayRoute.QUOTES;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;
import ru.indeece.gateway.admission.QuoteAdmission;
import ru.indeece.gateway.config.AdmissionMode;
import ru.indeece.gateway.config.QuoteAdmissionProperties;
import ru.indeece.gateway.dto.QuoteResponse;
import ru.indeece.gateway.error.QuoteAdmissionException;

/** Проверяет обмен буферов, принадлежность спроса версии лимита и классификацию ошибок. */
class WindowCollectorTest {
    private final QuoteAdmission admission = new QuoteAdmission(
            new QuoteAdmissionProperties(AdmissionMode.B1, 1, 1, Duration.ofMillis(20)));
    private final WindowCollector windows = new WindowCollector(admission, 1000);
    private final QuoteResponse quote = new QuoteResponse("SKU-001", true, BigDecimal.TEN, "RUB");

    @Test
    void lateCompletionCountsOnceAndCannotTransferDemandAcrossVersions() throws Exception {
        var acquired = new CountDownLatch(1);
        var complete = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<QuoteResponse> call = executor.submit(() -> admission.execute(() -> windows.observe(QUOTES, () -> {
                acquired.countDown();
                try {
                    assertTrue(complete.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    throw new AssertionError(error);
                }
                return quote;
            })));
            try {
                assertTrue(acquired.await(5, TimeUnit.SECONDS));
                var previous = windows.closeWindow(false);
                assertEquals(0, previous.stats().successfulQuotes());
                assertEquals(1, previous.stats().maxActiveQuotes());
                assertEquals(0, previous.admission().version());
                // Пока планировщик вычисляет новый лимит, старая версия успевает отказать.
                assertThrows(QuoteAdmissionException.class, () -> admission.execute(() -> quote));
                assertEquals(1, admission.snapshot().rejections());
                admission.updateLimit(2);
                admission.updateLimit(1);
            } finally {
                complete.countDown();
            }
            assertEquals(quote, call.get(5, TimeUnit.SECONDS));
        }
        var next = windows.closeWindow(false);
        assertEquals(2, next.admission().version());
        assertEquals(0, next.stats().maxActiveQuotes());
        assertEquals(0, next.stats().localQuoteRejections());
        assertEquals(1, next.stats().successfulQuotes());
        assertEquals(0, windows.closeWindow(false).stats().successfulQuotes());
    }

    @Test
    void separatesBusinessErrorsLocalRejectionsAndTransportFailures() {
        assertThrows(HttpClientErrorException.class, () -> windows.observe(AVAILABILITY, () -> {
            throw new HttpClientErrorException(HttpStatus.NOT_FOUND);
        }));
        assertThrows(IllegalStateException.class, () -> windows.observe(QUOTES, () -> {
            throw new IllegalStateException("local error");
        }));
        assertThrows(RestClientException.class, () -> windows.observe(AVAILABILITY, () -> {
            throw new RestClientException("timeout");
        }));
        assertThrows(HttpServerErrorException.class, () -> windows.observe(QUOTES, () -> {
            throw new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE);
        }));
        admission.execute(() -> {
            assertThrows(QuoteAdmissionException.class, () -> admission.execute(() -> windows.observe(QUOTES, () -> quote)));
            return quote;
        });
        var stats = windows.closeWindow(false).stats();
        assertEquals(1, stats.availabilityFailures());
        assertEquals(1, stats.quoteFailures());
        assertEquals(1, stats.localQuoteRejections());
        assertEquals(0, stats.successfulQuotes());
        assertTrue(stats.availabilityLatencyNanos().isEmpty());
    }

    @Test
    void overflowsOnlyTheAffectedWindow() {
        var collector = new WindowCollector(admission, 2);
        for (int i = 0; i < 5; i++) {
            collector.observe(AVAILABILITY, () -> true);
        }
        var closed = collector.closeWindow(false);
        assertEquals(2, closed.stats().availabilityLatencyNanos().size());
        assertEquals(3, closed.droppedLatencies());
        assertTrue(closed.stats().overflow());
        assertFalse(collector.closeWindow(false).stats().overflow());
    }

    @Test
    void concurrentRotationNeitherLosesNorDuplicatesCompletions() throws Exception {
        int writers = 4;
        int rounds = 100;
        var barrier = new CyclicBarrier(writers + 1);
        var tasks = new ArrayList<Future<?>>();
        int counted = 0;
        try (var executor = Executors.newFixedThreadPool(writers)) {
            for (int i = 0; i < writers; i++) {
                tasks.add(executor.submit(() -> {
                    for (int round = 0; round < rounds; round++) {
                        barrier.await(5, TimeUnit.SECONDS);
                        windows.observe(AVAILABILITY, () -> true);
                    }
                    return null;
                }));
            }
            for (int round = 0; round < rounds; round++) {
                barrier.await(5, TimeUnit.SECONDS);
                counted += windows.closeWindow(false).stats().availabilityLatencyNanos().size();
            }
            for (var task : tasks) {
                task.get(5, TimeUnit.SECONDS);
            }
        }
        counted += windows.closeWindow(false).stats().availabilityLatencyNanos().size();
        assertEquals(writers * rounds, counted);
    }
}
