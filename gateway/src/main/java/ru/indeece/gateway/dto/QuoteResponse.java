package ru.indeece.gateway.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;

/**
 * Доступность товара и фиксированная оценка его стоимости.
 */
public record QuoteResponse(String sku, @JsonProperty(required = true) boolean available,
        BigDecimal price, String currency) {
}
