package com.rentok.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.controller.AdminKeyController;
import com.rentok.gateway.controller.ChatCompletionController;
import com.rentok.gateway.dto.ChatCompletionRequest;
import com.rentok.gateway.dto.ChatMessage;
import com.rentok.gateway.exception.GlobalExceptionHandler;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.model.UsageLogEntry;
import com.rentok.gateway.provider.GeminiLlmProvider;
import com.rentok.gateway.provider.OpenRouterLlmProvider;
import com.rentok.gateway.repository.ApiKeyRepository;
import com.rentok.gateway.repository.UsageLogRepository;
import com.rentok.gateway.security.GatewayAuthInterceptor;
import com.rentok.gateway.service.AdminKeyService;
import com.rentok.gateway.service.BudgetCalculator;
import com.rentok.gateway.service.ChatGatewayService;
import com.rentok.gateway.service.UsageSettlementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BudgetAndUsageTest {

    private static final String GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final String OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";

    private BudgetCalculator calculator;
    private InMemoryApiKeyRepository keyRepo;
    private InMemoryUsageLogRepository usageRepo;
    private MockRestServiceServer mockServer;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        GatewayProperties properties = new GatewayProperties(
                "admin-secret",
                500,
                200,
                3000,
                30000,
                new GatewayProperties.ProviderProperties("key", "test-model", GEMINI_URL),
                new GatewayProperties.ProviderProperties("or-key", "or-model:free", OPENROUTER_URL),
                new GatewayProperties.PricingProperties(
                        new GatewayProperties.ProviderRate(10_000_000L, 40_000_000L),
                        new GatewayProperties.ProviderRate(15_000_000L, 60_000_000L)
                )
        );
        calculator = new BudgetCalculator(properties, new ObjectMapper());
        keyRepo = new InMemoryApiKeyRepository();
        usageRepo = new InMemoryUsageLogRepository();

        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.build();

        UsageSettlementService settlementService = new UsageSettlementService(keyRepo, usageRepo);
        ChatGatewayService gatewayService = new ChatGatewayService(
                new GeminiLlmProvider(restClient, properties),
                new OpenRouterLlmProvider(restClient, properties),
                properties,
                calculator,
                settlementService
        );
        AdminKeyService adminKeyService = new AdminKeyService(keyRepo, usageRepo);

        mockMvc = MockMvcBuilders.standaloneSetup(
                        new ChatCompletionController(gatewayService),
                        new AdminKeyController(adminKeyService)
                )
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void estimateUsesUtf8BytesPlusOverheadAndHighestPriceRoundedUp() {
        // "user" (4) + "नमस्ते" (18 UTF-8 bytes) + 16 = 38 input tokens
        List<ChatMessage> messages = List.of(new ChatMessage("user", "नमस्ते"));
        assertEquals(38, calculator.estimateInputTokens(messages));

        // Highest notional rates: 15_000_000 input, 60_000_000 output
        // 38 * 15_000_000 + 10 * 60_000_000 = 570_000_000 + 600_000_000 = 1_170_000_000 -> ceil(/1M) = 1170
        assertEquals(1170L, calculator.estimateCostMicro(messages, 10));

        // Verify rounding up fractional micro-rupees: 1 input token at 10_000_001 -> 11; 0 tokens -> 0
        GatewayProperties fractionalProps = new GatewayProperties(
                "a", 500, 200, 3000, 30000,
                new GatewayProperties.ProviderProperties("k", "m", GEMINI_URL),
                new GatewayProperties.ProviderProperties("k2", "m2", OPENROUTER_URL),
                new GatewayProperties.PricingProperties(
                        new GatewayProperties.ProviderRate(10_000_001L, 40_000_000L),
                        new GatewayProperties.ProviderRate(15_000_000L, 60_000_000L)
                )
        );
        BudgetCalculator fractionalCalc = new BudgetCalculator(fractionalProps, new ObjectMapper());
        assertEquals(11L, fractionalCalc.calculateActualCostMicro("gemini", 1, 0));
        assertEquals(0L, fractionalCalc.calculateActualCostMicro("gemini", 0, 0));
    }

    @Test
    void returns402WhenBudgetCannotCoverEstimateWithoutCallingProvider() throws Exception {
        ApiKey lowBudgetKey = new ApiKey(UUID.randomUUID(), "low", "h1", 500L, 0L, true, Instant.now());
        keyRepo.insert(lowBudgetKey);

        mockMvc.perform(post("/v1/chat/completions")
                        .requestAttr(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR, lowBudgetKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"messages":[{"role":"user","content":"Hello"}],"max_tokens":50}
                                """))
                .andExpect(status().isPaymentRequired())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("insufficient_budget"));

        assertEquals(0L, keyRepo.findById(lowBudgetKey.id()).orElseThrow().spentMicro());
        assertEquals(0, usageRepo.entries.size());
    }

    @Test
    void countsThinkingTokensUsingTotalMinusPrompt() throws Exception {
        ApiKey key = new ApiKey(UUID.randomUUID(), "think", "h2", 100_000L, 0L, true, Instant.now());
        keyRepo.insert(key);

        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withSuccess("""
                        {
                          "id":"c1",
                          "choices":[{"message":{"role":"assistant","content":"ok"}}],
                          "usage":{"prompt_tokens":7,"completion_tokens":4,"total_tokens":200}
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/v1/chat/completions")
                        .requestAttr(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"messages":[{"role":"user","content":"Hello"}],"max_tokens":200}
                                """))
                .andExpect(status().isOk());

        // output = total(200) - prompt(7) = 193; cost = 7*10 + 193*40 = 70 + 7720 = 7790
        assertEquals(7790L, keyRepo.findById(key.id()).orElseThrow().spentMicro());
        assertEquals(193, usageRepo.entries.getFirst().completionTokens());
        mockServer.verify();
    }

    @Test
    void chargesFullEstimateWhenUsageIsMissing() throws Exception {
        ApiKey key = new ApiKey(UUID.randomUUID(), "nousage", "h3", 100_000L, 0L, true, Instant.now());
        keyRepo.insert(key);

        ChatCompletionRequest req = new ChatCompletionRequest(List.of(new ChatMessage("user", "Hello")), 50, false);
        long expectedEstimate = calculator.estimateCostMicro(req.messages(), 50);

        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withSuccess("""
                        {"id":"c2","choices":[{"message":{"role":"assistant","content":"ok"}}]}
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/v1/chat/completions")
                        .requestAttr(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"messages":[{"role":"user","content":"Hello"}],"max_tokens":50}
                                """))
                .andExpect(status().isOk());

        assertEquals(expectedEstimate, keyRepo.findById(key.id()).orElseThrow().spentMicro());
        assertEquals(expectedEstimate, usageRepo.entries.getFirst().costMicro());
        mockServer.verify();
    }

    @Test
    void adminUsageReturns404ForUnknownKeyAnd400ForInvalidUuid() throws Exception {
        mockMvc.perform(get("/admin/usage").param("key", "not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("invalid_key_id"));

        mockMvc.perform(get("/admin/usage").param("key", UUID.randomUUID().toString()))
                .andExpect(status().isNotFound())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("key_not_found"));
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
