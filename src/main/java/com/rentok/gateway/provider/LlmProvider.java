package com.rentok.gateway.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.rentok.gateway.dto.ChatMessage;

import java.util.List;

public interface LlmProvider {

    String name();

    String model();

    JsonNode chatCompletion(List<ChatMessage> messages, int maxTokens);
}
