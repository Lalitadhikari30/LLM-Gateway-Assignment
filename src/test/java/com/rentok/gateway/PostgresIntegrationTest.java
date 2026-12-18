package com.rentok.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rentok.gateway.dto.ChatMessage;
import com.rentok.gateway.provider.LlmProvider;
import com.rentok.gateway.provider.ProviderException;
import com.rentok.gateway.service.BudgetCalculator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.main.allow-bean-definition-overriding=true",
                "gateway.admin-token=" + PostgresIntegrationTest.ADMIN_TOKEN
        }
)
@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class PostgresIntegrationTest {

    static final String ADMIN_TOKEN = "phase5-test-admin-token";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @DynamicPropertySource
    static void configureTestDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("TEST_DB_URL"));
        String user = firstNonBlank(System.getenv("TEST_DB_USER"), System.getenv("DB_USER"));
        String pass = firstNonBlank(System.getenv("TEST_DB_PASSWORD"), System.getenv("DB_PASSWORD"));
        if (user != null) {
            registry.add("spring.datasource.username", () -> user);
        }
        if (pass != null) {
            registry.add("spring.datasource.password", () -> pass);
        }
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private BudgetCalculator budgetCalculator;

    @Autowired
    private StubLlmProvider geminiLlmProvider;

    @Autowired
    private StubLlmProvider openRouterLlmProvider;

    @BeforeEach
    void cleanDatabaseAndResetMocks() {
        jdbcTemplate.execute("TRUNCATE TABLE usage_log, api_keys CASCADE");
        geminiLlmProvider.reset();
        openRouterLlmProvider.reset();
    }

    @Test
    void parallelRequestsEnforceExactBudgetWithoutOverspending() throws Exception {
        List<ChatMessage> sampleMessages = List.of(new ChatMessage("user", "hello"));
        int maxTokens = 50;
        long singleEstimateMicro = budgetCalculator.estimateCostMicro(sampleMessages, maxTokens);
        long totalBudgetMicro = singleEstimateMicro * 3;
        BigDecimal budgetInr = BigDecimal.valueOf(totalBudgetMicro)
                .divide(BigDecimal.valueOf(1_000_000L));

        JsonNode createdKey = createKey("concurrency-key", budgetInr);
        String keyId = createdKey.get("id").asText();
        String rawKey = createdKey.get("key").asText();
        assertEquals(totalBudgetMicro, createdKey.get("budget_micro").asLong());

        // Returning response without usage charges exact estimateMicro so each request costs 1/3 of budget.
        geminiLlmProvider.setHandler((messages, tokens) -> {
            try {
                Thread.sleep(120);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return successPayload("gemini-ok", null);
        });

        int totalRequests = 20;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(totalRequests);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < totalRequests; i++) {
                tasks.add(() -> {
                    startGate.await();
                    ResponseEntity<JsonNode> res = callCompletions(rawKey, "hello", maxTokens);
                    return res.getStatusCode().value();
                });
            }
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> task : tasks) {
                futures.add(pool.submit(task));
            }
            startGate.countDown();

            int okCount = 0;
            int budgetExceededCount = 0;
            for (Future<Integer> future : futures) {
                int status = future.get();
                if (status == HttpStatus.OK.value()) {
                    okCount++;
                } else if (status == HttpStatus.PAYMENT_REQUIRED.value()) {
                    budgetExceededCount++;
                }
            }

            assertEquals(3, okCount, "Expected exactly 3 requests to succeed");
            assertEquals(17, budgetExceededCount, "Expected exactly 17 requests to get 402");
        } finally {
            pool.shutdownNow();
        }

        JsonNode usage = getUsage(keyId);
        assertEquals(totalBudgetMicro, usage.get("spent_micro").asLong());
        assertEquals(0L, usage.get("remaining_micro").asLong());
        assertEquals(3, usage.get("recent_requests").size());

        Long loggedSum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(cost_micro), 0) FROM usage_log WHERE key_id = ?::uuid",
                Long.class,
                keyId
        );
        assertEquals(totalBudgetMicro, loggedSum);
    }

    @Test
    void primaryTimeoutTriggersFallbackAndLogsFallbackProvider() {
        JsonNode createdKey = createKey("timeout-fallback-key", BigDecimal.ONE);
        String keyId = createdKey.get("id").asText();
        String rawKey = createdKey.get("key").asText();

        geminiLlmProvider.setHandler((messages, tokens) -> {
            throw new ProviderException(504, true, "upstream_timeout", "Simulated primary timeout");
        });
        openRouterLlmProvider.setHandler((messages, tokens) ->
                successPayload("fallback-answer", Map.of("prompt_tokens", 8, "completion_tokens", 12, "total_tokens", 20)));

        ResponseEntity<JsonNode> res = callCompletions(rawKey, "hello", 50);
        assertEquals(HttpStatus.OK, res.getStatusCode());
        assertNotNull(res.getBody());
        assertEquals("fallback-answer", res.getBody().at("/choices/0/message/content").asText());

        JsonNode usage = getUsage(keyId);
        long expectedCost = budgetCalculator.calculateActualCostMicro("openrouter", 8, 12);
        assertEquals(expectedCost, usage.get("spent_micro").asLong());
        JsonNode recent = usage.get("recent_requests").get(0);
        assertEquals("openrouter", recent.get("provider").asText());
        assertEquals("mock-openrouter:free", recent.get("model").asText());
        assertEquals(200, recent.get("status").asInt());
    }

    @Test
    void bothProvidersFailReturns502AndLeavesSpentUnchanged() {
        JsonNode createdKey = createKey("both-fail-key", BigDecimal.ONE);
        String keyId = createdKey.get("id").asText();
        String rawKey = createdKey.get("key").asText();

        geminiLlmProvider.setHandler((messages, tokens) -> {
            throw new ProviderException(503, false, "upstream_error", "Primary 503");
        });
        openRouterLlmProvider.setHandler((messages, tokens) -> {
            throw new ProviderException(502, false, "upstream_error", "Fallback 502");
        });

        ResponseEntity<JsonNode> res = callCompletions(rawKey, "hello", 50);
        assertEquals(HttpStatus.BAD_GATEWAY, res.getStatusCode());
        assertNotNull(res.getBody());
        assertEquals("upstream_error", res.getBody().at("/error/code").asText());

        JsonNode usage = getUsage(keyId);
        assertEquals(0L, usage.get("spent_micro").asLong());
        assertEquals(1_000_000L, usage.get("remaining_micro").asLong());
        assertTrue(usage.get("recent_requests").size() == 1);
        assertEquals(502, usage.get("recent_requests").get(0).get("status").asInt());
        assertEquals(0L, usage.get("recent_requests").get(0).get("cost_micro").asLong());
    }

    private JsonNode createKey(String name, BigDecimal budgetInr) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Admin-Token", ADMIN_TOKEN);
        ResponseEntity<JsonNode> res = restTemplate.postForEntity(
                "/admin/keys",
                new HttpEntity<>(Map.of("name", name, "budgetInr", budgetInr), headers),
                JsonNode.class
        );
        assertEquals(HttpStatus.CREATED, res.getStatusCode());
        return res.getBody();
    }

    private ResponseEntity<JsonNode> callCompletions(String rawKey, String content, int maxTokens) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        Map<String, Object> body = Map.of(
                "messages", List.of(Map.of("role", "user", "content", content)),
                "max_tokens", maxTokens
        );
        return restTemplate.postForEntity("/v1/chat/completions", new HttpEntity<>(body, headers), JsonNode.class);
    }

    private JsonNode getUsage(String keyId) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Admin-Token", ADMIN_TOKEN);
        ResponseEntity<JsonNode> res = restTemplate.exchange(
                "/admin/usage?key=" + keyId,
                HttpMethod.GET,
                new HttpEntity<>(headers),
                JsonNode.class
        );
        assertEquals(HttpStatus.OK, res.getStatusCode());
        return res.getBody();
    }

    private static JsonNode successPayload(String text, Map<String, Integer> usage) {
        if (usage == null) {
            return MAPPER.valueToTree(Map.of(
                    "id", "chatcmpl-mock",
                    "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", text)))
            ));
        }
        return MAPPER.valueToTree(Map.of(
                "id", "chatcmpl-mock",
                "choices", List.of(Map.of("index", 0, "message", Map.of("role", "assistant", "content", text))),
                "usage", usage
        ));
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return (b != null && !b.isBlank()) ? b : null;
    }

    @TestConfiguration
    static class MockProviderConfig {

        @Bean("geminiLlmProvider")
        StubLlmProvider geminiLlmProvider() {
            return new StubLlmProvider("gemini", "mock-gemini");
        }

        @Bean("openRouterLlmProvider")
        StubLlmProvider openRouterLlmProvider() {
            return new StubLlmProvider("openrouter", "mock-openrouter:free");
        }
    }

    static class StubLlmProvider implements LlmProvider {
        private final String name;
        private final String model;
        private final AtomicReference<BiFunction<List<ChatMessage>, Integer, JsonNode>> handler =
                new AtomicReference<>();

        StubLlmProvider(String name, String model) {
            this.name = name;
            this.model = model;
            reset();
        }

        void setHandler(BiFunction<List<ChatMessage>, Integer, JsonNode> fn) {
            handler.set(fn);
        }

        void reset() {
            handler.set((messages, maxTokens) -> successPayload("default-ok", null));
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String model() {
            return model;
        }

        @Override
        public JsonNode chatCompletion(List<ChatMessage> messages, int maxTokens) {
            return handler.get().apply(messages, maxTokens);
        }
    }
}
