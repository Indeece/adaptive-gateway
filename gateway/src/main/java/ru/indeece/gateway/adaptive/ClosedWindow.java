package ru.indeece.gateway.adaptive;

import ru.indeece.gateway.admission.AdmissionSnapshot;

/** Связывает завершения вызовов с состоянием допуска на границе окна и числом утраченных замеров. */
public record ClosedWindow(WindowStats stats, AdmissionSnapshot admission, int droppedLatencies) {
}
