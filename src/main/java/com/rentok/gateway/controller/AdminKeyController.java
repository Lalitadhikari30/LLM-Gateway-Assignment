package com.rentok.gateway.controller;

import com.rentok.gateway.dto.AdminUsageResponse;
import com.rentok.gateway.dto.CreateKeyRequest;
import com.rentok.gateway.dto.CreateKeyResponse;
import com.rentok.gateway.service.AdminKeyService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
public class AdminKeyController {

    private final AdminKeyService adminKeyService;

    public AdminKeyController(AdminKeyService adminKeyService) {
        this.adminKeyService = adminKeyService;
    }

    @PostMapping(value = "/keys", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CreateKeyResponse> createKey(@RequestBody CreateKeyRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(adminKeyService.createKey(request));
    }

    @GetMapping(value = "/usage", produces = MediaType.APPLICATION_JSON_VALUE)
    public AdminUsageResponse getUsage(@RequestParam(value = "key", required = false) String keyId) {
        return adminKeyService.getUsage(keyId);
    }
}
