package ru.indeece.gateway.adaptive;

import ru.indeece.gateway.config.AdaptivePolicyProperties;

/** Выбирает следующий лимит цены по качеству ответов и спросу в завершённом окне. */
public final class AdaptivePolicy {
    private final AdaptivePolicyProperties settings;

    public AdaptivePolicy(AdaptivePolicyProperties settings) {
        this.settings = settings;
    }

    public PolicyDecision evaluate(PolicyDecision previous, WindowStats window) {
        int limit = previous.limit();
        if (limit < settings.minLimit() || limit > settings.maxLimit()) {
            throw new IllegalArgumentException("Текущий лимит вне границ политики");
        }
        if (window.missedWindow()) {
            return hold(limit, "Пропущено окно");
        }
        int validAvailability = window.availabilityLatencyNanos().size();
        if (window.overflow() || validAvailability > settings.latencyCapacity()) {
            return hold(limit, "Переполнение буфера");
        }
        long availabilityTotal = (long) validAvailability + window.availabilityFailures();
        long quoteTotal = (long) window.successfulQuotes() + window.quoteFailures();
        if (highFailureRate(window.availabilityFailures(), availabilityTotal)) {
            return onBadWindow(previous, "Высокая доля ошибок availability");
        }
        if (highFailureRate(window.quoteFailures(), quoteTotal)) {
            return onBadWindow(previous, "Высокая доля ошибок quotes");
        }
        if (validAvailability < settings.minSamples()) {
            return hold(limit, "Мало успешных ответов availability для p90");
        }
        long p90 = window.availabilityP90Nanos();
        if (p90 >= settings.slowLatency().toNanos()) {
            return onBadWindow(previous, "Высокий p90 availability");
        }
        if (quoteTotal < settings.minSamples()) {
            return hold(limit, "Мало исходов quotes");
        }
        if (p90 > settings.healthyLatency().toNanos()
                || 100L * window.availabilityFailures() > settings.healthyFailurePercent() * availabilityTotal
                || 100L * window.quoteFailures() > settings.healthyFailurePercent() * quoteTotal) {
            return hold(limit, "Показатели между порогами");
        }
        long demandThreshold = Math.ceilDiv((long) settings.demandPercent() * limit, 100);
        if (window.localQuoteRejections() == 0 && window.maxActiveQuotes() < demandThreshold) {
            return hold(limit, "Нет признаков спроса на quotes");
        }
        return onHealthyWindow(previous);
    }

    private PolicyDecision onHealthyWindow(PolicyDecision previous) {
        int limit = previous.limit();
        int streak = previous.healthyStreak() + 1;
        if (streak < settings.consecutiveWindows()) {
            return new PolicyDecision(limit, LimitAction.HOLD, "Здоровое окно со спросом", 0, streak);
        }
        if (limit == settings.maxLimit()) {
            return hold(limit, "Достигнут максимальный лимит");
        }
        return new PolicyDecision(limit + 1, LimitAction.INCREASE, "Серия здоровых окон со спросом", 0, 0);
    }

    private boolean highFailureRate(int failures, long total) {
        return total >= settings.minSamples() && 100L * failures >= settings.highFailurePercent() * total;
    }

    private PolicyDecision onBadWindow(PolicyDecision previous, String reason) {
        int limit = previous.limit();
        int streak = previous.badStreak() + 1;
        if (streak < settings.consecutiveWindows()) {
            return new PolicyDecision(limit, LimitAction.HOLD, reason, streak, 0);
        }
        if (limit == settings.minLimit()) {
            return hold(limit, "Достигнут минимальный лимит");
        }
        int reduced = (int) ((long) settings.decreaseToPercent() * limit / 100);
        return new PolicyDecision(Math.max(settings.minLimit(), reduced), LimitAction.DECREASE, reason, 0, 0);
    }

    private PolicyDecision hold(int limit, String reason) {
        return new PolicyDecision(limit, LimitAction.HOLD, reason, 0, 0);
    }
}
