package ru.indeece.gateway.admission;

/** Согласованный снимок лимита, очереди и спроса с момента начала окна или смены лимита. */
public record AdmissionSnapshot(int limit, long version, int active, int queued, int peakAtAdmission,
        int rejections) {
}
