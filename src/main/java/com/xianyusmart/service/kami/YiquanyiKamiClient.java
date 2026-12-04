package com.xianyusmart.service.kami;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xianyusmart.entity.XianyuKamiConfig;
import com.xianyusmart.service.notification.PinnedHttpsClient;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/** 亿权益卡密供货协议。仅在已付款订单的卡密预占流程中调用。 */
public final class YiquanyiKamiClient {
    public static final String RESULT_PATH = "yiquanyi.cards";
    public static final String DEFAULT_URL = "https://shop.yiquanyi.com/api/v1/order/buy";
    private static final Set<String> BUY_URLS = Set.of(DEFAULT_URL,
            "https://open.yiquanyi.com/api/v1/order/buy",
            "https://api.yiquanyi.com/api/v1/order/buy");

    private final ObjectMapper mapper;
    private final PinnedHttpsClient client;

    public YiquanyiKamiClient(ObjectMapper mapper, PinnedHttpsClient client) {
        this.mapper = mapper;
        this.client = client;
    }

    public static boolean matches(String path) {
        return RESULT_PATH.equals(path);
    }

    public static void validateConfig(ObjectMapper mapper, String url, String body, String headers) {
        if (!BUY_URLS.contains(url)) {
            throw new IllegalArgumentException("亿权益仅支持官方 HTTPS 下单接口");
        }
        try {
            JsonNode settings = mapper.readTree(body);
            if (!settings.isObject() || !settings.path("productId").isIntegralNumber()
                    || !settings.path("productId").canConvertToInt()
                    || settings.path("productId").asInt() <= 0) {
                throw new IllegalArgumentException("亿权益商品 ID 必须为正整数");
            }
            BigDecimal price = new BigDecimal(settings.path("maxUnitPrice").asText());
            if (price.signum() <= 0 || price.scale() > 4
                    || price.compareTo(new BigDecimal("100000")) > 0) {
                throw new IllegalArgumentException("亿权益最高单件采购价无效");
            }
            // 备份恢复及编辑时可暂时留空；实际采购前仍必须具备完整凭据。
            if (headers != null && !headers.isBlank()) {
                JsonNode credentials = mapper.readTree(headers);
                if (!credentials.isObject() || !validCredential(credentials.path("appId"))
                        || !validCredential(credentials.path("apiKey"))) {
                    throw new IllegalArgumentException("请填写亿权益 APPID 和接口密钥");
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("亿权益商品、最高采购价或接口凭据配置无效");
        } catch (Exception e) {
            throw new IllegalArgumentException("亿权益供货配置无效");
        }
    }

    private static boolean validCredential(JsonNode value) {
        return value.isTextual() && value.asText().matches("[!-~]{1,256}");
    }

    /**
     * 第一次仅提交一次采购，任何后续尝试只查询同一持久化请求编号。
     * 不把上游响应正文、签名、密钥或卡密写进异常信息。
     */
    public String request(XianyuKamiConfig config, int quantity, String token, boolean firstAttempt) {
        try {
            validateConfig(mapper, config.getExternalApiUrl(), config.getExternalApiBody(),
                    config.getExternalApiHeaders());
            if (config.getExternalApiHeaders() == null || config.getExternalApiHeaders().isBlank()) {
                throw new IllegalArgumentException("未配置亿权益接口凭据");
            }
            if (quantity < 1 || quantity > 100 || token == null || !token.matches("[A-Za-z0-9]{1,64}")) {
                throw new IllegalArgumentException("亿权益采购数量或请求编号无效");
            }
            JsonNode credentials = mapper.readTree(config.getExternalApiHeaders());
            String appId = credentials.path("appId").asText();
            String apiKey = credentials.path("apiKey").asText();
            JsonNode settings = mapper.readTree(config.getExternalApiBody());
            int productId = settings.path("productId").asInt();
            BigDecimal cap = new BigDecimal(settings.path("maxUnitPrice").asText())
                    .multiply(BigDecimal.valueOf(quantity));
            String buyUrl = config.getExternalApiUrl();
            String infoUrl = buyUrl.substring(0, buyUrl.length() - 3) + "info";
            int timeout = config.getExternalApiTimeoutSeconds() == null
                    ? 10 : Math.max(3, Math.min(30, config.getExternalApiTimeoutSeconds()));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeout);

            if (firstAttempt) {
                // 即便下单响应丢失或返回异常，也不重发下单，只查询 external_orderno。
                try {
                    post(buyUrl, Map.of("id", productId, "quantity", quantity,
                            "external_orderno", token, "safe_price", cap.toPlainString()),
                            appId, apiKey, remaining(deadline, 5_000));
                } catch (RuntimeException ignored) {
                    // 不能据此判断是否已扣款。
                }
            }

            while (System.nanoTime() < deadline) {
                JsonNode response = null;
                try {
                    response = post(infoUrl, Map.of("external_orderno", token),
                            appId, apiKey, remaining(deadline, 5_000));
                } catch (RuntimeException ignored) {
                    // 网络错误或供应商暂不可用，下轮仍只查询。
                }
                if (response != null && response.path("code").asInt(-1) == 200) {
                    JsonNode list = response.path("data");
                    if (list.isArray() && !list.isEmpty()) {
                        JsonNode order = null;
                        for (JsonNode candidate : list) {
                            if (token.equals(candidate.path("external_orderno").asText())) {
                                if (order != null) {
                                    throw review("亿权益返回重复订单，需核对");
                                }
                                order = candidate;
                            }
                        }
                        if (order == null) {
                            throw review("亿权益返回订单编号不匹配，需核对");
                        }
                        int status = order.path("status").asInt(-99);
                        if (status == 3) {
                            List<String> cards = extractCards(order, productId, quantity, cap);
                            return mapper.writeValueAsString(Map.of("yiquanyi", Map.of("cards", cards)));
                        }
                        if (status == 4 || status == 5 || status == -1) {
                            throw review("亿权益订单未履约或已取消退款，需核对");
                        }
                        if (status != 1 && status != 2) {
                            throw review("亿权益订单状态未知，需核对");
                        }
                    }
                }
                long millis = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (millis < 1_500) break;
                Thread.sleep(Math.min(2_000, millis - 1));
            }
            throw new QueryPendingException();
        } catch (ExternalKamiGateway.ExternalKamiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new QueryPendingException();
        } catch (Exception e) {
            throw review("亿权益配置或订单结果异常，需核对");
        }
    }

    private Duration remaining(long deadline, long maxMillis) {
        return Duration.ofMillis(Math.max(1, Math.min(maxMillis,
                TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
    }

    private JsonNode post(String url, Map<String, Object> parameters,
                          String appId, String apiKey, Duration timeout) {
        try {
            // 签名使用按 ASCII 键排序的紧凑 UTF-8 JSON，传输相同字符串。
            String body = mapper.writeValueAsString(new TreeMap<>(parameters));
            String timestamp = Long.toString(System.currentTimeMillis());
            var response = client.post(url, Map.of(
                    "Content-Type", "application/json; charset=utf-8",
                    "UserId", appId, "Timestamp", timestamp,
                    "Sign", sign(timestamp, body, apiKey)), body, timeout);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("亿权益 HTTP 请求失败");
            }
            return mapper.readTree(response.body());
        } catch (Exception e) {
            throw new IllegalStateException("亿权益接口响应不可用");
        }
    }

    static String sign(String timestamp, String body, String apiKey) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1")
                    .digest((timestamp + body + apiKey).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("亿权益签名生成失败");
        }
    }

    private List<String> extractCards(JsonNode order, int productId, int quantity, BigDecimal cap) {
        if (order.path("goods_id").asInt(-1) != productId
                || order.path("quantity").asInt(-1) != quantity) {
            throw review("亿权益商品或数量不匹配，需核对");
        }
        try {
            BigDecimal price = new BigDecimal(order.path("total_price").asText());
            if (price.signum() < 0 || price.compareTo(cap) > 0) {
                throw review("亿权益采购金额超过限制，需核对");
            }
        } catch (NumberFormatException e) {
            throw review("亿权益未返回有效采购金额，需核对");
        }
        JsonNode cards = order.path("card_list");
        if (!cards.isArray() || cards.size() != quantity) {
            throw review("亿权益返回卡密数量不一致，需核对");
        }
        List<String> result = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        for (JsonNode card : cards) {
            String number = card.path("card_no").asText("").trim();
            String password = card.path("card_password").asText("").trim();
            if (password.isEmpty()) {
                throw review("亿权益返回空卡密，需核对");
            }
            String content = number.isEmpty() ? password : "卡号：" + number + "\n卡密：" + password;
            if (!unique.add(content)) {
                throw review("亿权益返回重复卡密，需核对");
            }
            result.add(content);
        }
        return result;
    }

    private static ExternalKamiGateway.ExternalKamiException review(String message) {
        return new ExternalKamiGateway.ExternalKamiException(message, true);
    }

    public static final class QueryPendingException extends ExternalKamiGateway.ExternalKamiException {
        public QueryPendingException() {
            super("亿权益订单待查询确认，禁止重复采购", true);
        }
    }
}
