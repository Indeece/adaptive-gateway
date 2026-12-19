package ru.indeece.gateway.adaptive;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.indeece.gateway.admission.QuoteAdmission;
import ru.indeece.gateway.config.AdaptivePolicyProperties;
import ru.indeece.gateway.config.ObservabilityProperties;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.SerializationFeature;

/** Закрывает окна B2 по одному, применяет решение к очереди цены и сохраняет его обоснование. */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "admission.mode", havingValue = "B2")
public final class AdaptiveScheduler {
    private final WindowCollector windows;
    private final QuoteAdmission admission;
    private final AdaptivePolicy policy;
    private final AdaptivePolicyProperties settings;
    private final String runId;
    private final Path file;
    private final ObjectWriter json;
    private PolicyDecision previous;
    private long sequence;
    private long startEpochMs;
    private long startNanos;

    public AdaptiveScheduler(WindowCollector windows, QuoteAdmission admission, AdaptivePolicyProperties settings,
            ObservabilityProperties observability, ObjectMapper mapper) throws IOException {
        this.windows = windows;
        this.admission = admission;
        this.settings = settings;
        this.policy = new AdaptivePolicy(settings);
        this.runId = observability.runId();
        this.file = settings.decisionFile().toAbsolutePath();
        this.json = mapper.writer().without(SerializationFeature.INDENT_OUTPUT);
        int initial = admission.snapshot().limit();
        if (initial < settings.minLimit() || initial > settings.maxLimit()) {
            throw new IllegalArgumentException("Стартовый лимит B2 должен быть в пределах адаптивной политики");
        }
        previous = PolicyDecision.initial(initial);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        startEpochMs = System.currentTimeMillis();
        startNanos = System.nanoTime();
    }

    @Scheduled(fixedDelayString = "${admission.adaptive.interval}")
    public void tick() throws IOException {
        evaluateWindow(System.nanoTime(), System.currentTimeMillis());
    }

    void evaluateWindow(long endNanos, long endEpochMs) throws IOException {
        long elapsed = endNanos - startNanos;
        long interval = settings.interval().toNanos();
        boolean partial = sequence == 0 || elapsed < interval;
        boolean missed = elapsed / interval >= 2;
        ClosedWindow window = windows.closeWindow(missed);
        long from = startEpochMs;
        startEpochMs = endEpochMs;
        startNanos = endNanos;
        sequence++;

        if (partial) {
            previous = new PolicyDecision(previous.limit(), LimitAction.HOLD, "Неполное окно", 0, 0);
        } else {
            previous = policy.evaluate(previous, window.stats());
        }
        if (previous.action() != LimitAction.HOLD) {
            admission.updateLimit(previous.limit());
        }
        var entry = new LinkedHashMap<String, Object>();
        entry.put("runId", runId);
        entry.put("sequence", sequence);
        entry.put("startEpochMs", from);
        entry.put("endEpochMs", endEpochMs);
        entry.put("durationMs", elapsed / 1_000_000.0);
        entry.put("partial", partial);
        entry.put("missedWindow", missed);
        entry.put("usable", !partial && !missed && !window.stats().overflow());
        entry.put("admission", window.admission());
        entry.put("decision", previous);
        addSignals(entry, window);
        Files.writeString(file, json.writeValueAsString(entry) + "\n", StandardOpenOption.APPEND);
    }

    private void addSignals(Map<String, Object> entry, ClosedWindow window) {
        var stats = window.stats();
        int samples = stats.availabilityLatencyNanos().size();
        int valid = samples + window.droppedLatencies();
        entry.put("droppedLatencies", window.droppedLatencies());
        entry.put("availabilityValid", valid);
        entry.put("availabilityFailures", stats.availabilityFailures());
        entry.put("availabilityFailureRate", failureRate(valid, stats.availabilityFailures()));
        entry.put("availabilityP90Nanos", samples >= settings.minSamples() && !stats.overflow()
                ? stats.availabilityP90Nanos() : null);
        entry.put("quotesValid", stats.successfulQuotes());
        entry.put("quotesFailures", stats.quoteFailures());
        entry.put("quotesFailureRate", failureRate(stats.successfulQuotes(), stats.quoteFailures()));
        entry.put("demand", stats.hasQuoteDemand(window.admission().limit(), settings.demandPercent()));
    }

    private Double failureRate(int successes, int failures) {
        long total = (long) successes + failures;
        return total == 0 ? null : (double) failures / total;
    }
}
