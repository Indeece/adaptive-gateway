package ru.indeece.gateway.controller;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.indeece.gateway.monitoring.GatewayMetrics;
import ru.indeece.gateway.monitoring.GatewayRoute;
import tools.jackson.databind.json.JsonMapper;

/**
 * Проверяет срок исходящего вызова Checkout, возврат соединения в пул и освобождение единственного слота B1.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "admission.mode=B1", "admission.quotes-limit=1",
        "upstream.max-connections=1", "upstream.max-connections-per-route=1",
        "upstream.checkout.read-timeout=800ms", "upstream.max-response-bytes=256"
})
class QuoteTransportTest {
    private static final String PATH = "/quotes/SKU-001";
    private static final String VALID_QUOTE = """
            {"sku":"SKU-001","available":true,"price":100,"currency":"RUB"}
            """;
    private static final JsonMapper json = new JsonMapper();
    private static final HttpClient caller = HttpClient.newHttpClient();
    private static final AtomicInteger calls = new AtomicInteger();
    private static final HttpServer checkout;
    private static volatile HttpHandler reply;

    static {
        try {
            checkout = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            checkout.createContext(PATH, exchange -> {
                calls.incrementAndGet();
                try (exchange) {
                    reply.handle(exchange);
                }
            });
            checkout.start();
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @DynamicPropertySource
    static void checkoutUrl(DynamicPropertyRegistry registry) {
        registry.add("upstream.checkout.base-url", () -> "http://127.0.0.1:" + checkout.getAddress().getPort());
        registry.add("upstream.inventory.base-url", () -> "http://127.0.0.1:" + checkout.getAddress().getPort());
    }

    @LocalServerPort
    private int port;
    @Autowired
    private MeterRegistry meters;
    @Autowired
    private GatewayMetrics metrics;
    private final CountDownLatch releaseStub = new CountDownLatch(1);

    @BeforeEach
    void resetStub() {
        calls.set(0);
        reply = exchange -> send(exchange, 200, VALID_QUOTE);
    }

    @AfterEach
    void nextQuoteCanUseTheSameSlotAndPool() throws Exception {
        releaseStub.countDown();
        assertEquals(1, calls.get());
        assertEquals(0, metrics.snapshot().get(GatewayRoute.QUOTES).active());
        assertEquals(0.0, meters.get("gateway.quotes.admitted").gauge().value());
        assertEquals(0.0, meters.get("gateway.quotes.queued").gauge().value());
        reply = exchange -> send(exchange, 200, VALID_QUOTE);
        var next = request();
        assertEquals(200, next.statusCode());
        assertEquals(json.readTree(VALID_QUOTE), json.readTree(next.body()));
        assertEquals(2, calls.get());
    }

    @ParameterizedTest
    @CsvSource({"404,not_found", "503,inventory_overload", "504,inventory_deadline",
            "504,upstream_timeout", "502,upstream_transport"})
    void preservesUpstreamError(int status, String code) throws Exception {
        reply = exchange -> send(exchange, status, "{\"code\":\"" + code + "\",\"message\":\"Checkout\"}");
        assertError(status, code);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"sku\":\"SKU-001\"}",
            "{\"sku\":\"SKU-001\",\"price\":100,\"currency\":\"RUB\"}",
            "{\"sku\":\"SKU-001\",\"available\":true,\"currency\":\"RUB\"}",
            "{\"sku\":\"SKU-001\",\"available\":true,\"price\":100}"})
    void invalidQuoteReturnsTransportError(String body) throws Exception {
        reply = exchange -> send(exchange, 200, body);
        assertError(502, "upstream_transport");
    }

    @Test
    void rejectsOversizedChunkedBody() throws Exception {
        reply = exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write((" ".repeat(257) + VALID_QUOTE).getBytes(StandardCharsets.UTF_8));
        };
        assertError(502, "upstream_transport");
    }

    @Test
    void unexpectedStatusWithValidBodyReturnsTransportError() throws Exception {
        reply = exchange -> send(exchange, 302, VALID_QUOTE);
        assertError(502, "upstream_transport");
    }

    @Test
    void poolWaitExpiresWhileQuoteStillOwnsTheConnection() throws Exception {
        var bodyStarted = new CountDownLatch(1);
        reply = exchange -> {
            byte[] bytes = VALID_QUOTE.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes, 0, 1);
            exchange.getResponseBody().flush();
            bodyStarted.countDown();
            waitForRelease(10_000);
            exchange.getResponseBody().write(bytes, 1, bytes.length - 1);
        };
        var quote = caller.sendAsync(newRequest(PATH), HttpResponse.BodyHandlers.ofString());
        try {
            assertTrue(bodyStarted.await(3, TimeUnit.SECONDS));
            var availability = caller.send(newRequest("/availability/SKU-001"), HttpResponse.BodyHandlers.ofString());
            assertEquals(504, availability.statusCode());
            assertEquals("upstream_timeout", json.readTree(availability.body()).get("code").asString());
            assertEquals(1.0, meters.get("gateway.quotes.admitted").gauge().value());
        } finally {
            releaseStub.countDown();
        }
        assertEquals(200, quote.get(3, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void connectionDroppedBeforeHeadersReturnsTransportError() throws Exception {
        reply = HttpExchange::close;
        assertError(502, "upstream_transport");
    }

    @Test
    void timesOutBeforeHeaders() throws Exception {
        reply = exchange -> waitForRelease(10_000);
        assertError(504, "upstream_timeout");
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 503})
    void timesOutWhileReadingBody(int status) throws Exception {
        reply = exchange -> {
            startBody(exchange, status);
            waitForRelease(10_000);
        };
        assertError(504, "upstream_timeout");
    }

    @Test
    void regularBytesDoNotExtendTheWholeExchange() throws Exception {
        var sent = new AtomicInteger();
        reply = exchange -> {
            startBody(exchange, 200);
            while (!waitForRelease(50)) {
                exchange.getResponseBody().write(' ');
                exchange.getResponseBody().flush();
                sent.incrementAndGet();
            }
        };
        assertError(504, "upstream_timeout");
        assertTrue(sent.get() >= 2);
    }

    @Test
    void releasesSlotAfterIncomingClientDisconnects() throws Exception {
        var bodyStarted = new CountDownLatch(1);
        reply = exchange -> {
            startBody(exchange, 200);
            bodyStarted.countDown();
            waitForRelease(10_000);
        };
        try (var client = new Socket("127.0.0.1", port)) {
            String get = "GET " + PATH + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
            client.getOutputStream().write(get.getBytes(StandardCharsets.US_ASCII));
            client.getOutputStream().flush();
            assertTrue(bodyStarted.await(3, TimeUnit.SECONDS));
            assertEquals(1.0, meters.get("gateway.quotes.admitted").gauge().value());
        }
        await().atMost(Duration.ofSeconds(4)).until(() -> metrics.snapshot().get(GatewayRoute.QUOTES).active() == 0);
    }

    private boolean waitForRelease(long milliseconds) throws IOException {
        try {
            return releaseStub.await(milliseconds, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException(error);
        }
    }

    private static void startBody(HttpExchange exchange, int status) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, 0);
        exchange.getResponseBody().write(' ');
        exchange.getResponseBody().flush();
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void assertError(int status, String code) throws Exception {
        var response = request();
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(code, json.readTree(response.body()).get("code").asString());
    }

    private HttpResponse<String> request() throws Exception {
        return caller.send(newRequest(PATH), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest newRequest(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(4)).GET().build();
    }

    @AfterAll
    static void stop() {
        checkout.stop(0);
        caller.close();
    }
}
