package ru.indeece.gateway.controller;

import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import ru.indeece.gateway.adaptive.WindowCollector;
import ru.indeece.gateway.admission.QuoteAdmission;
import ru.indeece.gateway.dto.AvailabilityResponse;
import ru.indeece.gateway.dto.QuoteResponse;
import ru.indeece.gateway.monitoring.GatewayMetrics;
import ru.indeece.gateway.monitoring.GatewayRoute;

/**
 * Принимает внешние запросы наличия и цены и направляет их в Inventory или Checkout.
 */
@RestController
public class GatewayController {
    private final RestClient inventoryClient;
    private final RestClient checkoutClient;
    private final GatewayMetrics metrics;
    private final QuoteAdmission quoteAdmission;
    private final Optional<WindowCollector> windows;

    public GatewayController(@Qualifier("inventoryClient") RestClient inventoryClient,
                             @Qualifier("checkoutClient") RestClient checkoutClient,
                             GatewayMetrics metrics,
                             QuoteAdmission quoteAdmission,
                             Optional<WindowCollector> windows) {
        this.inventoryClient = inventoryClient;
        this.checkoutClient = checkoutClient;
        this.metrics = metrics;
        this.quoteAdmission = quoteAdmission;
        this.windows = windows;
    }

    @GetMapping("/availability/{sku}")
    public AvailabilityResponse getAvailability(@PathVariable String sku) {
        return metrics.measure(GatewayRoute.AVAILABILITY,
                () -> observeUpstream(GatewayRoute.AVAILABILITY, () -> requestAvailability(sku)));
    }

    private AvailabilityResponse requestAvailability(String sku) {
        AvailabilityResponse response = inventoryClient.get()
                .uri("/availability/{sku}", sku)
                .retrieve()
                .body(AvailabilityResponse.class);
        if (response == null || !sku.equals(response.sku()) || response.quantity() < 0) {
            throw new RestClientException("Invalid availability response");
        }
        return response;
    }

    @GetMapping("/quotes/{sku}")
    public QuoteResponse getQuote(@PathVariable String sku) {
        return metrics.measure(GatewayRoute.QUOTES, () -> quoteAdmission.execute(
                () -> observeUpstream(GatewayRoute.QUOTES, () -> requestQuote(sku))));
    }

    private <T> T observeUpstream(GatewayRoute route, Supplier<T> request) {
        if (windows.isPresent()) {
            return windows.get().observe(route, request);
        }
        return request.get();
    }

    private QuoteResponse requestQuote(String sku) {
        QuoteResponse response = checkoutClient.get()
                .uri("/quotes/{sku}", sku)
                .retrieve()
                .body(QuoteResponse.class);
        if (response == null || !sku.equals(response.sku()) || response.price() == null
                || response.price().signum() < 0 || response.currency() == null || response.currency().isBlank()) {
            throw new RestClientException("Invalid quote response");
        }
        return response;
    }
}
