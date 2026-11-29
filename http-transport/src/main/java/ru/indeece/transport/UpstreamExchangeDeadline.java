package ru.indeece.transport;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.hc.client5.http.classic.ExecChain;
import org.apache.hc.client5.http.classic.ExecChainHandler;
import org.apache.hc.core5.concurrent.CancellableDependency;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;

/**
 * Ограничивает время исходящего запроса до последнего байта и размер ответа соседнего сервиса.
 */
public final class UpstreamExchangeDeadline implements ExecChainHandler, AutoCloseable {
    private final int maxResponseBytes;
    private final ScheduledThreadPoolExecutor timer;

    public UpstreamExchangeDeadline(int maxResponseBytes) {
        if (maxResponseBytes < 1 || maxResponseBytes == Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Некорректный предел размера ответа");
        }
        this.maxResponseBytes = maxResponseBytes;
        timer = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("upstream-deadline").factory());
        timer.setRemoveOnCancelPolicy(true);
    }

    @Override
    public ClassicHttpResponse execute(ClassicHttpRequest request, ExecChain.Scope scope, ExecChain chain)
            throws IOException, HttpException {
        if (!(scope.originalRequest instanceof CancellableDependency exchange)) {
            throw new IllegalStateException("HTTP-клиент должен поддерживать отмену запроса");
        }
        long timeoutNanos = scope.clientContext.getRequestConfig().getResponseTimeout().toNanoseconds();
        long started = System.nanoTime();
        var expired = new AtomicBoolean();
        var alarm = timer.schedule(() -> {
            expired.set(true);
            exchange.cancel();
        }, timeoutNanos, TimeUnit.NANOSECONDS);
        try {
            ClassicHttpResponse response = chain.proceed(request, scope);
            try {
                readBody(response);
                if (System.nanoTime() - started >= timeoutNanos) {
                    throw new SocketTimeoutException("Upstream exchange timed out");
                }
                return response;
            } catch (IOException | RuntimeException failure) {
                exchange.cancel();
                response.close();
                throw failure;
            }
        } catch (IOException failure) {
            if (expired.get()) {
                var timeout = new SocketTimeoutException("Upstream exchange timed out");
                timeout.initCause(failure);
                throw timeout;
            }
            throw failure;
        } finally {
            alarm.cancel(false);
        }
    }

    private void readBody(ClassicHttpResponse response) throws IOException {
        var entity = response.getEntity();
        if (entity == null) {
            return;
        }
        var input = entity.getContent();
        byte[] body = input.readNBytes(maxResponseBytes + 1);
        if (body.length > maxResponseBytes) {
            throw new IOException("Upstream response exceeds " + maxResponseBytes + " bytes");
        }
        input.close();
        // Заголовки ответа уже содержат исходный Content-Type. Меняется только источник байтов.
        response.setEntity(new ByteArrayEntity(body, null));
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
