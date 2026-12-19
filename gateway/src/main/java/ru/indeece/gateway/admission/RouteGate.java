package ru.indeece.gateway.admission;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Ограничивает число запросов в работе и допускает ожидающие запросы в порядке очереди.
 */
public final class RouteGate {
    private final int queueCapacity;
    private final Deque<Object> waiting = new ArrayDeque<>();
    private int limit;
    private int active;
    private long version;
    private int peakAtAdmission;
    private int rejections;

    public RouteGate(int limit) {
        this(limit, 0);
    }

    public RouteGate(int limit, int queueCapacity) {
        if (queueCapacity < 0) {
            throw new IllegalArgumentException("Размер очереди не может быть отрицательным");
        }
        this.limit = requirePositiveLimit(limit);
        this.queueCapacity = queueCapacity;
    }

    public synchronized Optional<RoutePermit> tryAcquire() {
        if (!canEnterImmediately()) {
            rejections++;
            return Optional.empty();
        }
        return Optional.of(issuePermit());
    }

    public synchronized Optional<RoutePermit> acquire(Duration maxWait) throws InterruptedException {
        long waitNanos = maxWait.toNanos();
        if (waitNanos < 0) {
            throw new IllegalArgumentException("Время ожидания не может быть отрицательным");
        }
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }

        if (canEnterImmediately()) {
            return Optional.of(issuePermit());
        }
        if (waiting.size() >= queueCapacity || waitNanos == 0) {
            rejections++;
            return Optional.empty();
        }

        Object position = new Object();
        long deadline = System.nanoTime() + waitNanos;
        waiting.addLast(position);
        try {
            long remaining;
            while ((remaining = deadline - System.nanoTime()) > 0) {
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                if (waiting.peekFirst() == position && active < limit) {
                    return Optional.of(issuePermit());
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
            rejections++;
            return Optional.empty();
        } finally {
            waiting.remove(position);
            notifyAll();
        }
    }

    public synchronized void updateLimit(int limit) {
        if (this.limit == limit) {
            return;
        }
        this.limit = requirePositiveLimit(limit);
        version++;
        resetDemand();
        notifyAll();
    }

    public synchronized AdmissionSnapshot snapshot() {
        return new AdmissionSnapshot(limit, version, active, waiting.size(), peakAtAdmission, rejections);
    }

    public synchronized AdmissionSnapshot closeDemandWindow() {
        AdmissionSnapshot closed = snapshot();
        resetDemand();
        return closed;
    }

    private void resetDemand() {
        peakAtAdmission = 0;
        rejections = 0;
    }

    private boolean canEnterImmediately() {
        return active < limit && waiting.isEmpty();
    }

    public synchronized int active() {
        return active;
    }

    public synchronized int queued() {
        return waiting.size();
    }

    synchronized void release(RoutePermit permit) {
        if (permit.markClosed()) {
            active--;
            notifyAll();
        }
    }

    private RoutePermit issuePermit() {
        RoutePermit permit = new RoutePermit(this);
        active++;
        peakAtAdmission = Math.max(peakAtAdmission, active);
        return permit;
    }

    private static int requirePositiveLimit(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("Лимит допуска должен быть положительным");
        }
        return limit;
    }
}
