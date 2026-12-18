package com.rentok.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.dto.ChatCompletionRequest;
import com.rentok.gateway.dto.ChatMessage;
import com.rentok.gateway.exception.GatewayException;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.model.UsageLogEntry;
import com.rentok.gateway.provider.GeminiLlmProvider;
import com.rentok.gateway.provider.OpenRouterLlmProvider;
import com.rentok.gateway.repository.ApiKeyRepository;
import com.rentok.gateway.repository.UsageLogRepository;
import com.rentok.gateway.service.BudgetCalculator;
import com.rentok.gateway.service.ChatGatewayService;
import com.rentok.gateway.service.UsageSettlementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class FallbackPolicyTest {

    private static final String GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final String OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";

    private MockRestServiceServer mockServer;
    private ChatGatewayService gatewayService;
    private InMemoryApiKeyRepository keyRepo;
    private InMemoryUsageLogRepository usageRepo;
    private ApiKey apiKey;

    @BeforeEach
    void setUp() {
        GatewayProperties properties = new GatewayProperties(
                "admin",
                500,
                200,
                3000,
                30000,
                new GatewayProperties.ProviderProperties("gem-key", "gem-model", GEMINI_URL),
                new GatewayProperties.ProviderProperties("or-key", "or-model:free", OPENROUTER_URL),
                new GatewayProperties.PricingProperties(
                        new GatewayProperties.ProviderRate(10_000_000L, 40_000_000L),
                        new GatewayProperties.ProviderRate(15_000_000L, 60_000_000L)
                )
        );

        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.build();

        keyRepo = new InMemoryApiKeyRepository();
        usageRepo = new InMemoryUsageLogRepository();
        apiKey = new ApiKey(UUID.randomUUID(), "fb-key", "h", 1_000_000L, 0L, true, Instant.now());
        keyRepo.insert(apiKey);

        gatewayService = new ChatGatewayService(
                new GeminiLlmProvider(restClient, properties),
                new OpenRouterLlmProvider(restClient, properties),
                properties,
                new BudgetCalculator(properties, new ObjectMapper()),
                new UsageSettlementService(keyRepo, usageRepo)
        );
    }

    @Test
    void fallsBackOn429_5xx_401_403_404_AndTimeout() {
        List<HttpStatus> fallbackStatuses = List.of(
                HttpStatus.TOO_MANY_REQUESTS,
                HttpStatus.INTERNAL_SERVER_ERROR,
                HttpStatus.UNAUTHORIZED,
                HttpStatus.FORBIDDEN,
                HttpStatus.NOT_FOUND
        );

        for (HttpStatus status : fallbackStatuses) {
            mockServer.reset();
            usageRepo.entries.clear();

            mockServer.expect(requestTo(GEMINI_URL))
                    .andRespond(withStatus(status));
            mockServer.expect(requestTo(OPENROUTER_URL))
                    .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer or-key"))
                    .andRespond(withSuccess("""
                            {
                              "id":"or-1",
                              "choices":[{"message":{"role":"assistant","content":"from-openrouter"}}],
                              "usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}
                            }
                            """, MediaType.APPLICATION_JSON));

            JsonNode res = gatewayService.complete(sampleRequest(), apiKey);
            assertEquals("or-1", res.get("id").asText());
            assertEquals("openrouter", usageRepo.entries.getFirst().provider());
            assertEquals("or-model:free", usageRepo.entries.getFirst().model());
            assertEquals(200, usageRepo.entries.getFirst().status());
            mockServer.verify();
        }

        // Timeout case
        mockServer.reset();
        usageRepo.entries.clear();
        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withException(new SocketTimeoutException("read timed out")));
        mockServer.expect(requestTo(OPENROUTER_URL))
                .andRespond(withSuccess("""
                        {
                          "id":"or-timeout",
                          "choices":[{"message":{"role":"assistant","content":"ok"}}],
                          "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}
                        }
                        """, MediaType.APPLICATION_JSON));

        JsonNode timeoutRes = gatewayService.complete(sampleRequest(), apiKey);
        assertEquals("or-timeout", timeoutRes.get("id").asText());
        assertEquals("openrouter", usageRepo.entries.getFirst().provider());
        mockServer.verify();
    }

    @Test
    void fallsBackWhenGeminiReturns400ApiKeyInvalid() {
        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                [{"error":{"code":400,"message":"Please pass a valid API key","status":"INVALID_ARGUMENT"}}]
                                """));
        mockServer.expect(requestTo(OPENROUTER_URL))
                .andRespond(withSuccess("""
                        {
                          "id":"or-keyfix",
                          "choices":[{"message":{"role":"assistant","content":"ok"}}],
                          "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}
                        }
                        """, MediaType.APPLICATION_JSON));

        JsonNode res = gatewayService.complete(sampleRequest(), apiKey);
        assertEquals("or-keyfix", res.get("id").asText());
        assertEquals("openrouter", usageRepo.entries.getFirst().provider());
        mockServer.verify();
    }

    @Test
    void doesNotFallBackOn400AndRefundsBudget() {
        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST));

        GatewayException ex = assertThrows(GatewayException.class,
                () -> gatewayService.complete(sampleRequest(), apiKey));

        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
        assertEquals(0L, keyRepo.findById(apiKey.id()).orElseThrow().spentMicro());
        assertEquals("gemini", usageRepo.entries.getFirst().provider());
        assertEquals(400, usageRepo.entries.getFirst().status());
        mockServer.verify();
    }

    @Test
    void returns502AndRefundsWhenBothProvidersFail() {
        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withException(new IOException("connection reset")));
        mockServer.expect(requestTo(OPENROUTER_URL))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY));

        GatewayException ex = assertThrows(GatewayException.class,
                () -> gatewayService.complete(sampleRequest(), apiKey));

        assertEquals(HttpStatus.BAD_GATEWAY, ex.getStatus());
        assertEquals(0L, keyRepo.findById(apiKey.id()).orElseThrow().spentMicro());
        assertEquals("openrouter", usageRepo.entries.getFirst().provider());
        assertEquals(502, usageRepo.entries.getFirst().status());
        mockServer.verify();
    }

    private ChatCompletionRequest sampleRequest() {
        return new ChatCompletionRequest(List.of(new ChatMessage("user", "Hello")), 50, false);
    }

    private static final class InMemoryApiKeyRepository implements ApiKeyRepository {
        private final Map<UUID, ApiKey> byId = new ConcurrentHashMap<>();

        @Override
        public void insert(ApiKey apiKey) {
            byId.put(apiKey.id(), apiKey);
        }

        @Override
        public Optional<ApiKey> findByKeyHash(String keyHash) {
            return Optional.empty();
        }

        @Override
        public Optional<ApiKey> findById(UUID id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public synchronized boolean reserveBudget(UUID keyId, long estimateMicro) {
            ApiKey current = byId.get(keyId);
            if (current == null || !current.active() || current.spentMicro() + estimateMicro > current.budgetMicro()) {
                return false;
            }
            byId.put(keyId, new ApiKey(current.id(), current.name(), current.keyHash(), current.budgetMicro(),
                    current.spentMicro() + estimateMicro, current.active(), current.createdAt()));
            return true;
        }

        @Override
        public synchronized void settleBudget(UUID keyId, long estimateMicro, long actualMicro) {
            ApiKey current = byId.get(keyId);
            if (current != null) {
                long updated = Math.max(0L, current.spentMicro() - estimateMicro + actualMicro);
                byId.put(keyId, new ApiKey(current.id(), current.name(), current.keyHash(), current.budgetMicro(),
                        updated, current.active(), current.createdAt()));
            }
        }
    }

    private static final class InMemoryUsageLogRepository implements UsageLogRepository {
        final List<UsageLogEntry> entries = new CopyOnWriteArrayList<>();

        @Override
        public void insert(UsageLogEntry entry) {
            entries.add(entry);
        }

        @Override
        public List<UsageLogEntry> findRecentByKeyId(UUID keyId, int limit) {
            return entries;
        }
    }
}
