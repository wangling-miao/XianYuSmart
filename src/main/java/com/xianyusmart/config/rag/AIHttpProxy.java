package com.xianyusmart.config.rag;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Tenant-scoped, opt-in HTTP forward proxy for AI API traffic only.
 * Empty configuration preserves the existing transport defaults.
 */
public final class AIHttpProxy {
    public static final String SETTING_KEY = "ai_proxy_url";
    public static final String EMBEDDING_SETTING_KEY = "ai_embedding_proxy_url";
    public static final String IMAGE_SETTING_KEY = "ai_image_proxy_url";
    public static final String INHERIT = "inherit";

    public static boolean isProxySetting(String key) {
        return SETTING_KEY.equals(key) || EMBEDDING_SETTING_KEY.equals(key) || IMAGE_SETTING_KEY.equals(key);
    }

    public static String normalizeSetting(String key, String value) {
        if (!SETTING_KEY.equals(key) && INHERIT.equals(value == null ? "" : value.trim())) {
            return INHERIT;
        }
        return normalize(value);
    }

    /** Missing/legacy settings inherit chat proxy; explicit empty means direct. */
    public static String resolveCapabilityProxy(String configured, String chatProxy) {
        return configured == null || INHERIT.equals(configured.trim())
                ? normalize(chatProxy) : normalize(configured);
    }

    private AIHttpProxy() {
    }

    public static String normalize(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            return "";
        }
        try {
            URI uri = URI.create(text);
            int port = uri.getPort();
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                    || port == 0 || port > 65535) {
                throw new IllegalArgumentException();
            }
            return text;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("代理地址必须是 http://主机:端口，不支持账号密码、路径或参数");
        }
    }

    public static HttpClient newHttpClient(String proxyUrl) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10));
        String value = normalize(proxyUrl);
        if (!value.isEmpty()) {
            URI uri = URI.create(value);
            int port = uri.getPort() == -1 ? 80 : uri.getPort();
            builder.proxy(ProxySelector.of(InetSocketAddress.createUnresolved(uri.getHost(), port)));
        }
        return builder.build();
    }

    public static RestClient.Builder restClientBuilder(String proxyUrl) {
        return restClientBuilder(proxyUrl, null);
    }

    /** Connection tests use a bounded timeout even when proxy is disabled. */
    public static RestClient.Builder restClientBuilder(String proxyUrl, Duration timeout) {
        String value = normalize(proxyUrl);
        RestClient.Builder builder = RestClient.builder();
        if (!value.isEmpty() || timeout != null) {
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(newHttpClient(value));
            factory.setReadTimeout(timeout == null ? Duration.ofSeconds(120) : timeout);
            builder.requestFactory(factory);
        }
        return builder;
    }

    public static WebClient.Builder webClientBuilder(String proxyUrl) {
        String value = normalize(proxyUrl);
        WebClient.Builder builder = WebClient.builder();
        if (!value.isEmpty()) {
            builder.clientConnector(new JdkClientHttpConnector(newHttpClient(value)));
        }
        return builder;
    }
}
