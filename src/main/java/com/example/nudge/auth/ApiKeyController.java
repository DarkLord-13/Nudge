package com.example.nudge.auth;

import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.auth.TenantContext;
import com.example.nudge.auth.ApiKeyService;

/** Tenant self-service API-key issuance and revocation. */
@RestController
@RequestMapping("/v1/keys")
public class ApiKeyController {
    private final ApiKeyService keyService;

    public ApiKeyController(ApiKeyService keyService) {
        this.keyService = keyService;
    }

    @PostMapping
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    public ApiKeyService.CreatedKey create() {
        return keyService.create(TenantContext.requireTenantId());
    }

    @PostMapping("/{id}/revoke")
    public Map<String, String> revoke(@PathVariable UUID id) {
        keyService.revoke(TenantContext.requireTenantId(), id);
        return Map.of("status", "REVOKED");
    }
}
