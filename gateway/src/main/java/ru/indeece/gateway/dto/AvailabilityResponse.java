package ru.indeece.gateway.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Наличие и остаток одного товара в ответе Inventory.
 */
public record AvailabilityResponse(String sku, @JsonProperty(required = true) boolean available,
        @JsonProperty(required = true) int quantity) {
}
