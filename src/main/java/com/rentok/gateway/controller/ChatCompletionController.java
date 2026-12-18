package com.rentok.gateway.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.rentok.gateway.dto.ChatCompletionRequest;
import com.rentok.gateway.model.ApiKey;
import com.rentok.gateway.security.GatewayAuthInterceptor;
import com.rentok.gateway.service.ChatGatewayService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/chat")
public class ChatCompletionController {

    private final ChatGatewayService chatGatewayService;

    public ChatCompletionController(ChatGatewayService chatGatewayService) {
        this.chatGatewayService = chatGatewayService;
    }

    @PostMapping(value = "/completions", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public JsonNode createChatCompletion(
            @RequestBody ChatCompletionRequest request,
            @RequestAttribute(GatewayAuthInterceptor.AUTHENTICATED_KEY_ATTR) ApiKey apiKey
    ) {
        return chatGatewayService.complete(request, apiKey);
    }
}
