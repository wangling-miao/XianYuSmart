package com.xianyusmart.config.rag;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AIConnectionTestRetryTest {
    @Test
    void openAiConnectionTestDoesNotRetryServerErrors() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger attempts = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            attempts.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] body = "{\"error\":{\"message\":\"unavailable\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            var manager = new DynamicAIChatClientManager();
            var config = new DynamicAIChatClientManager.ChatConfig("custom", "openai", "test",
                    "test-key", "http://127.0.0.1:" + server.getAddress().getPort(), "test-model");
            var result = manager.testConnection(config, "ping");
            assertFalse(result.success());
            assertEquals(1, attempts.get());
        } finally {
            server.stop(0);
        }
    }
}
