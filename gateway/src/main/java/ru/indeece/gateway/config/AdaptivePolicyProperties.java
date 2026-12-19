package ru.indeece.gateway.config;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Задаёт границы лимита и пороги принятия решений по одному окну наблюдений. */
@ConfigurationProperties("admission.adaptive")
public record AdaptivePolicyProperties(int minLimit, int maxLimit, int minSamples, int latencyCapacity,
        Duration healthyLatency, Duration slowLatency, int healthyFailurePercent, int highFailurePercent,
        int demandPercent, int decreaseToPercent, int consecutiveWindows, Duration interval, Path decisionFile) {
    public AdaptivePolicyProperties {
        if (interval == null || interval.toMillis() < 1 || decisionFile == null) {
            throw new IllegalArgumentException("Для B2 нужны положительный интервал и путь журнала решений");
        }
        if (minLimit < 1 || maxLimit < minLimit || minSamples < 1 || latencyCapacity < minSamples
                || consecutiveWindows < 1) {
            throw new IllegalArgumentException("Некорректные границы лимита или размеры выборки");
        }
        if (healthyLatency == null || slowLatency == null || healthyLatency.isNegative()
                || healthyLatency.compareTo(slowLatency) >= 0) {
            throw new IllegalArgumentException("Порог медленного ответа должен быть выше порога здорового окна");
        }
        if (healthyFailurePercent < 0 || highFailurePercent <= healthyFailurePercent || highFailurePercent > 100
                || demandPercent < 1 || demandPercent > 100 || decreaseToPercent < 1 || decreaseToPercent >= 100) {
            throw new IllegalArgumentException("Некорректные процентные пороги адаптивной политики");
        }
    }
}
