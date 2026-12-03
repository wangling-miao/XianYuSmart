package com.xianyusmart.config.rag;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class AIHttpProxyTest {

    @Test
    void normalizesDisabledAndRejectsUnsupportedOrUnsafeProxyUrls() {
        assertEquals("", AIHttpProxy.normalize(null));
        assertEquals("", AIHttpProxy.normalize(" "));
        assertEquals("http://proxy.example:7890", AIHttpProxy.normalize(" http://proxy.example:7890 "));
        for (String invalid : new String[] {"socks5://proxy.example:1080", "https://proxy.example:443",
                "http://user:secret@proxy.example:7890", "http://proxy.example/path",
                "http://proxy.example:0", "http://proxy.example:65536",
                "http://proxy.example?token=x", "http://proxy.example#x"}) {
            assertThrows(IllegalArgumentException.class, () -> AIHttpProxy.normalize(invalid));
        }
    }

    @Test
    void capabilitiesCanInheritOrOverrideWithoutChangingChatProxy() {
        String chat = "http://proxy.example:7890";
        String custom = "http://other.example:8080";
        assertEquals(chat, AIHttpProxy.resolveCapabilityProxy(null, chat));
        assertEquals(chat, AIHttpProxy.resolveCapabilityProxy("inherit", chat));
        assertEquals("", AIHttpProxy.resolveCapabilityProxy("", chat));
        assertEquals(custom, AIHttpProxy.resolveCapabilityProxy(custom, chat));
        assertEquals("inherit", AIHttpProxy.normalizeSetting(AIHttpProxy.IMAGE_SETTING_KEY, "inherit"));
        assertEquals("", AIHttpProxy.normalizeSetting(AIHttpProxy.EMBEDDING_SETTING_KEY, ""));
        assertThrows(IllegalArgumentException.class,
                () -> AIHttpProxy.normalizeSetting(AIHttpProxy.SETTING_KEY, "inherit"));
    }

    @Test
    void selectsHttpProxyForHttpsEndpoint() {
        try (HttpClient client = AIHttpProxy.newHttpClient("http://proxy.example:7890")) {
            Proxy proxy = client.proxy().orElseThrow().select(URI.create("https://api.example/v1")).get(0);
            assertEquals(Proxy.Type.HTTP, proxy.type());
            InetSocketAddress address = (InetSocketAddress) proxy.address();
            assertEquals("proxy.example", address.getHostString());
            assertEquals(7890, address.getPort());
        }
    }

    @Test
    void bothSyncAndReactiveClientsUseConfiguredProxy() throws Exception {
        HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            byte[] response = "via-proxy".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        proxy.start();
        try {
            String proxyUrl = "http://127.0.0.1:" + proxy.getAddress().getPort();
            String target = "http://proxy-test.invalid/api";
            assertEquals("via-proxy", AIHttpProxy.restClientBuilder(proxyUrl).build()
                    .get().uri(target).retrieve().body(String.class));
            assertEquals("via-proxy", AIHttpProxy.webClientBuilder(proxyUrl).build()
                    .get().uri(target).retrieve().bodyToMono(String.class).block(Duration.ofSeconds(10)));
        } finally {
            proxy.stop(0);
        }
    }
}
