package com.rentok.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.controller.AdminKeyController;
import com.rentok.gateway.controller.ChatCompletionController;
import com.rentok.gateway.controller.HealthController;
import com.rentok.gateway.exception.GlobalExceptionHandler;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.model.UsageLogEntry;
import com.rentok.gateway.provider.GeminiLlmProvider;
import com.rentok.gateway.provider.OpenRouterLlmProvider;
import com.rentok.gateway.repository.ApiKeyRepository;
import com.rentok.gateway.repository.UsageLogRepository;
import com.rentok.gateway.security.AdminAuthInterceptor;
import com.rentok.gateway.security.GatewayAuthInterceptor;
import com.rentok.gateway.security.KeyCrypto;
import com.rentok.gateway.service.AdminKeyService;
import com.rentok.gateway.service.BudgetCalculator;
import com.rentok.gateway.service.ChatGatewayService;
import com.rentok.gateway.service.UsageSettlementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.handler.MappedInterceptor;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminKeyAndAuthTest {

    private static final String ADMIN_TOKEN = "super-secret-admin-token";
    private static final String GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final String OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";

    private MockMvc mockMvc;
    private MockRestServiceServer mockServer;
    private InMemoryApiKeyRepository repository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        repository = new InMemoryApiKeyRepository();
        InMemoryUsageLogRepository usageRepository = new InMemoryUsageLogRepository();
        GatewayProperties properties = new GatewayProperties(
                ADMIN_TOKEN,
                500,
                200,
                3000,
                30000,
                new GatewayProperties.ProviderProperties("test-secret-key", "test-model", GEMINI_URL),
                new GatewayProperties.ProviderProperties("or-secret-key", "or-model:free", OPENROUTER_URL),
                new GatewayProperties.PricingProperties(
                        new GatewayProperties.ProviderRate(10_000_000L, 40_000_000L),
                        new GatewayProperties.ProviderRate(15_000_000L, 60_000_000L)
                )
        );

        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.build();

        AdminKeyService adminKeyService = new AdminKeyService(repository, usageRepository);
        BudgetCalculator calculator = new BudgetCalculator(properties, objectMapper);
        UsageSettlementService settlementService = new UsageSettlementService(repository, usageRepository);
        ChatGatewayService gatewayService = new ChatGatewayService(
                new GeminiLlmProvider(restClient, properties),
                new OpenRouterLlmProvider(restClient, properties),
                properties,
                calculator,
                settlementService
        );

        mockMvc = MockMvcBuilders.standaloneSetup(
                        new HealthController(),
                        new AdminKeyController(adminKeyService),
                        new ChatCompletionController(gatewayService)
                )
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(
                        new MappedInterceptor(new String[]{"/admin/**"}, new AdminAuthInterceptor(properties)),
                        new MappedInterceptor(new String[]{"/v1/**"}, new GatewayAuthInterceptor(repository))
                )
                .build();
    }

    @Test
    void healthEndpointRequiresNoAuth() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value("ok"));
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value("ok"));
    }

    @Test
    void adminKeysRejectsMissingOrWrongTokenWith401() throws Exception {
        mockMvc.perform(post("/admin/keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"demo","budgetInr":1.0}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("unauthorized"));

        mockMvc.perform(post("/admin/keys")
                        .header(AdminAuthInterceptor.ADMIN_TOKEN_HEADER, "wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"demo","budgetInr":1.0}
                                """))
                .andExpect(status().isUnauthorized())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("unauthorized"));
    }

    @Test
    void createsKeyStoresOnlyHashAndTracksUsage() throws Exception {
        MvcResult createResult = mockMvc.perform(post("/admin/keys")
                        .header(AdminAuthInterceptor.ADMIN_TOKEN_HEADER, ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"demo-key","budgetInr":0.05}
                                """))
                .andExpect(status().isCreated())
                .andExpect(MockMvcResultMatchers.jsonPath("$.name").value("demo-key"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.budget_micro").value(50000))
                .andExpect(MockMvcResultMatchers.jsonPath("$.active").value(true))
                .andReturn();

        JsonNode created = objectMapper.readTree(createResult.getResponse().getContentAsString());
        String keyId = created.get("id").asText();
        String rawKey = created.get("key").asText();
        assertTrue(rawKey.startsWith("gw_"));

        String expectedHash = KeyCrypto.sha256Hex(rawKey);
        ApiKey stored = repository.findByKeyHash(expectedHash).orElseThrow();
        assertNotEquals(rawKey, stored.keyHash());
        assertEquals(50000L, stored.budgetMicro());
        assertFalse(repository.findByKeyHash(rawKey).isPresent());

        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withSuccess("""
                        {
                          "id":"chatcmpl-1",
                          "choices":[{"message":{"role":"assistant","content":"hi"}}],
                          "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + rawKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"messages":[{"role":"user","content":"hello"}],"max_tokens":50}
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.id").value("chatcmpl-1"));

        mockMvc.perform(get("/admin/usage")
                        .param("key", keyId)
                        .header(AdminAuthInterceptor.ADMIN_TOKEN_HEADER, ADMIN_TOKEN))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.key_id").value(keyId))
                .andExpect(MockMvcResultMatchers.jsonPath("$.budget_micro").value(50000))
                .andExpect(MockMvcResultMatchers.jsonPath("$.spent_micro").value(300))
                .andExpect(MockMvcResultMatchers.jsonPath("$.remaining_micro").value(49700))
                .andExpect(MockMvcResultMatchers.jsonPath("$.recent_requests[0].prompt_tokens").value(10))
                .andExpect(MockMvcResultMatchers.jsonPath("$.recent_requests[0].completion_tokens").value(5))
                .andExpect(MockMvcResultMatchers.jsonPath("$.recent_requests[0].cost_micro").value(300))
                .andExpect(MockMvcResultMatchers.jsonPath("$.recent_requests[0].status").value(200));

        mockServer.verify();
    }

    @Test
    void chatCompletionsRejectsMissingUnknownAndInactiveKeysWith401() throws Exception {
        String inactiveRawKey = KeyCrypto.generateRawKey();
        repository.insert(new ApiKey(
                UUID.randomUUID(),
                "disabled",
                KeyCrypto.sha256Hex(inactiveRawKey),
                100_000L,
                0L,
                false,
                Instant.now()
        ));

        String validBody = """
                {"messages":[{"role":"user","content":"hello"}],"max_tokens":50}
                """;

        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isUnauthorized())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("unauthorized"));

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer gw_unknown_key_12345")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isUnauthorized())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("unauthorized"));

        mockMvc.perform(post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + inactiveRawKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validBody))
                .andExpect(status().isUnauthorized())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("unauthorized"));
    }

    private static final class InMemoryApiKeyRepository implements ApiKeyRepository {
        private final Map<UUID, ApiKey> byId = new ConcurrentHashMap<>();

        @Override
        public void insert(ApiKey apiKey) {
            byId.put(apiKey.id(), apiKey);
        }

        @Override
        public Optional<ApiKey> findByKeyHash(String keyHash) {
            return byId.values().stream().filter(k -> k.keyHash().equals(keyHash)).findFirst();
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
        private final List<UsageLogEntry> entries = new CopyOnWriteArrayList<>();

        @Override
        public void insert(UsageLogEntry entry) {
            entries.add(entry);
        }

        @Override
        public List<UsageLogEntry> findRecentByKeyId(UUID keyId, int limit) {
            return entries.stream()
                    .filter(e -> e.keyId().equals(keyId))
                    .sorted(Comparator.comparing(UsageLogEntry::createdAt).reversed())
                    .limit(limit)
                    .toList();
        }
    }
}
