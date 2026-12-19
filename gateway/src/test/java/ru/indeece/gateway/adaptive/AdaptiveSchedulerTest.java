package ru.indeece.gateway.adaptive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static ru.indeece.gateway.monitoring.GatewayRoute.AVAILABILITY;
import static ru.indeece.gateway.monitoring.GatewayRoute.QUOTES;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.client.RestClientException;
import ru.indeece.gateway.admission.QuoteAdmission;
import ru.indeece.gateway.config.AdaptivePolicyProperties;
import ru.indeece.gateway.config.AdmissionMode;
import ru.indeece.gateway.config.ObservabilityProperties;
import ru.indeece.gateway.config.QuoteAdmissionProperties;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Сопоставляет журнал B2 с фактическим лимитом на заданных границах окон без ожидания таймера. */
class AdaptiveSchedulerTest {
    private final JsonMapper json = new JsonMapper();
    private final QuoteAdmission admission = new QuoteAdmission(
            new QuoteAdmissionProperties(AdmissionMode.B2, 8, 8, Duration.ofMillis(250)));
    private final WindowCollector windows = new WindowCollector(admission, 10);
    private AdaptiveScheduler scheduler;
    private Path file;
    private long nanos;

    @BeforeEach
    void start(@TempDir Path temp) throws IOException {
        file = temp.resolve("decisions.jsonl");
        var settings = new AdaptivePolicyProperties(2, 8, 10, 10, Duration.ofMillis(40), Duration.ofMillis(80),
                5, 20, 80, 70, 2, Duration.ofSeconds(2), file);
        scheduler = new AdaptiveScheduler(windows, admission, settings, new ObservabilityProperties("test", null), json);
        nanos = System.nanoTime();
        scheduler.evaluateWindow(nanos, 1000);
    }

    @Test
    void resetsOnMissedWindowAndLogsOnlyOneDecisionPerTick() throws IOException {
        failQuotes();
        advance(2);
        failQuotes();
        advance(4);
        failQuotes();
        advance(2);
        assertEquals(8, admission.snapshot().limit());
        failQuotes();
        advance(2);
        assertEquals(5, admission.snapshot().limit());
        assertEquals(1, admission.snapshot().version());
        var rows = Files.readAllLines(file);
        assertEquals(5, rows.size());
        assertTrue(json.readTree(rows.getFirst()).get("partial").asBoolean());
        JsonNode missed = json.readTree(rows.get(2));
        assertEquals("test", missed.get("runId").asString());
        assertTrue(missed.get("missedWindow").asBoolean());
        assertFalse(missed.get("usable").asBoolean());
        assertEquals("HOLD", missed.at("/decision/action").asString());
        assertEquals(0, missed.at("/decision/badStreak").asInt());
        assertTrue(missed.get("availabilityFailureRate").isNull());
        assertEquals(1.0, missed.get("quotesFailureRate").asDouble());
        JsonNode decrease = json.readTree(rows.getLast());
        assertEquals(8, decrease.at("/admission/limit").asInt());
        assertEquals(5, decrease.at("/decision/limit").asInt());
        assertEquals("DECREASE", decrease.at("/decision/action").asString());
    }

    @Test
    void overflowInvalidatesEvenAnOtherwiseBadWindow() throws IOException {
        failQuotes();
        advance(2);
        failQuotes();
        for (int i = 0; i < 11; i++) {
            windows.observe(AVAILABILITY, () -> true);
        }
        advance(2);
        JsonNode row = json.readTree(Files.readAllLines(file).getLast());
        assertFalse(row.get("usable").asBoolean());
        assertTrue(row.get("availabilityP90Nanos").isNull());
        assertEquals(11, row.get("availabilityValid").asInt());
        assertEquals(1, row.get("droppedLatencies").asInt());
        assertEquals(0, row.at("/decision/badStreak").asInt());
        assertEquals(8, admission.snapshot().limit());
    }

    private void failQuotes() {
        for (int i = 0; i < 10; i++) {
            assertThrows(RestClientException.class, () -> windows.observe(QUOTES, () -> {
                throw new RestClientException("timeout");
            }));
        }
    }

    private void advance(int seconds) throws IOException {
        nanos += Duration.ofSeconds(seconds).toNanos();
        scheduler.evaluateWindow(nanos, nanos / 1_000_000);
    }
}
