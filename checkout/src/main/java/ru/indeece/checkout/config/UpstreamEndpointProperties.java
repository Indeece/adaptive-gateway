package ru.indeece.checkout.config;

import java.time.Duration;

/**
 * Адрес сервиса и предельная длительность HTTP-обмена, включая чтение тела.
 */
public record UpstreamEndpointProperties(String baseUrl, Duration readTimeout) {
    public UpstreamEndpointProperties {
        if (readTimeout == null || readTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("Таймаут HTTP должен быть не меньше миллисекунды");
        }
    }
}
