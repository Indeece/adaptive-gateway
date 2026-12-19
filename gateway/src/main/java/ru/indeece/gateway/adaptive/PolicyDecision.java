package ru.indeece.gateway.adaptive;

/** Хранит решение, его причину и длины серий для обработки следующего окна. */
public record PolicyDecision(int limit, LimitAction action, String reason, int badStreak, int healthyStreak) {
    public static PolicyDecision initial(int limit) {
        return new PolicyDecision(limit, LimitAction.HOLD, "Начальное состояние", 0, 0);
    }
}
