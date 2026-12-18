package com.rentok.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rentok.gateway.config.GatewayProperties;
import com.rentok.gateway.controller.ChatCompletionController;
import com.rentok.gateway.exception.GlobalExceptionHandler;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.model.UsageLogEntry;
import com.rentok.gateway.provider.GeminiLlmProvider;
import com.rentok.gateway.provider.OpenRouterLlmProvider;
import com.rentok.gateway.repository.ApiKeyRepository;
import com.rentok.gateway.repository.UsageLogRepository;
import com.rentok.gateway.security.GatewayAuthInterceptor;
import com.rentok.gateway.service.BudgetCalculator;
import com.rentok.gateway.service.ChatGatewayService;
import com.rentok.gateway.service.UsageSettlementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.match.MockRestRequestMatchers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ChatCompletionControllerTest {

    private static final String GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions";
    private static final String OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";

    private MockMvc mockMvc;
    private MockRestServiceServer mockServer;
    private ApiKey testKey;
    private long spentMicro;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.build();

        GatewayProperties properties = new GatewayProperties(
                "test-admin-token",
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
        testKey = new ApiKey(UUID.randomUUID(), "test", "hash", 1_000_000L, 0L, true, Instant.now());
        spentMicro = 0L;

        ApiKeyRepository apiKeyRepo = new ApiKeyRepository() {
            @Override
            public void insert(ApiKey apiKey) {
            }

            @Override
            public Optional<ApiKey> findByKeyHash(String keyHash) {
                return Optional.empty();
            }

            @Override
            public Optional<ApiKey> findById(UUID id) {
                return id.equals(testKey.id()) ? Optional.of(testKey) : Optional.empty();
            }

            @Override
            public boolean reserveBudget(UUID keyId, long estimateMicro) {
                if (!keyId.equals(testKey.id()) || spentMicro + estimateMicro > testKey.budgetMicro()) {
                    return false;
                }
                spentMicro += estimateMicro;
                return true;
            }

            @Override
            public void settleBudget(UUID keyId, long estimateMicro, long actualMicro) {
                spentMicro = Math.max(0L, spentMicro - estimateMicro + actualMicro);
            }
        };

        List<UsageLogEntry> logs = new ArrayList<>();
        UsageLogRepository usageRepo = new UsageLogRepository() {
            @Override
            public void insert(UsageLogEntry entry) {
                logs.add(entry);
            }

            @Override
            public List<UsageLogEntry> findRecentByKeyId(UUID keyId, int limit) {
                return logs;
            }
        };

        BudgetCalculator calculator = new BudgetCalculator(properties, new ObjectMapper());
        UsageSettlementService settlementService = new UsageSettlementService(apiKeyRepo, usageRepo);
        ChatGatewayService gatewayService = new ChatGatewayService(
                new GeminiLlmProvider(restClient, properties),
                new OpenRouterLlmProvider(restClient, properties),
                properties,
                calculator,
                settlementService
        );
        ChatCompletionController controller = new ChatCompletionController(gatewayService);

        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void rejectsStreamingWith400() throws Exception {
        mockMvc.perform(post("/v1/chat/completions")
                        .requestAttr(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR, testKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "messages": [{"role": "user", "content": "Hello"}],
                                  "max_tokens": 100,
                                  "stream": true
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("streaming_not_supported"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.message").isNotEmpty());
    }

    @Test
    void rejectsEmptyMessagesWith400() throws Exception {
        mockMvc.perform(post("/v1/chat/completions")
                        .requestAttr(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR, testKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "messages": [],
                                  "max_tokens": 100
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("invalid_messages"));
    }

    @Test
    void forwardsRequestWithServerModelAndCappedMaxTokens() throws Exception {
        mockServer.expect(requestTo(GEMINI_URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-secret-key"))
                .andExpect(MockRestRequestMatchers.jsonPath("$.model", is("test-model")))
                .andExpect(MockRestRequestMatchers.jsonPath("$.max_tokens", is(500)))
                .andExpect(MockRestRequestMatchers.jsonPath("$.stream", is(false)))
                .andExpect(MockRestRequestMatchers.jsonPath("$.messages[0].content", is("Hello")))
                .andRespond(withSuccess("""
                        {
                          "id": "chatcmpl-123",
                          "choices": [{"index": 0, "message": {"role": "assistant", "content": "Hi there!"}}],
                          "usage": {"prompt_tokens": 5, "completion_tokens": 3, "total_tokens": 8}
                        }
                        """, MediaType.APPLICATION_JSON));

        mockMvc.perform(post("/v1/chat/completions")
                        .requestAttr(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR, testKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "model": "client-ignored-model",
                                  "messages": [{"role": "user", "content": "Hello"}],
                                  "max_tokens": 9999
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.id").value("chatcmpl-123"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.choices[0].message.content").value("Hi there!"));

        mockServer.verify();
    }

    @Test
    void returns502WhenBothProvidersFailAndRefundsBudget() throws Exception {
        mockServer.expect(requestTo(GEMINI_URL))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        mockServer.expect(requestTo(OPENROUTER_URL))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        mockMvc.perform(post("/v1/chat/completions")
                        .requestAttr(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR, testKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "messages": [{"role": "user", "content": "Hello"}],
                                  "max_tokens": 50
                                }
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(MockMvcResultMatchers.jsonPath("$.error.code").value("upstream_error"));

        assertEquals(0L, spentMicro);
        mockServer.verify();
    }
}
