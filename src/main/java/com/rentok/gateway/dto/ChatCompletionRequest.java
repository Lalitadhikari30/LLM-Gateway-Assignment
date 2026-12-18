package com.rentok.gateway.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ChatCompletionRequest(
        List<ChatMessage> messages,
        @JsonProperty("max_tokens") Integer maxTokens,
        Boolean stream
) {
}
