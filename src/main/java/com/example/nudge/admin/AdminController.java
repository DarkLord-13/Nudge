package com.example.nudge.admin;

import com.example.nudge.auth.ApiKeyService;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import com.example.nudge.admin.AdminTokenGuard;
import com.example.nudge.admin.AdminService;

/** Internal administration endpoints, guarded independently of tenant API keys. */
@RestController
@RequestMapping("/admin")
public class AdminController {
    private final AdminTokenGuard tokenGuard;
    private final AdminService service;
    private final ApiKeyService keyService;

    public AdminController(AdminTokenGuard tokenGuard, AdminService service, ApiKeyService keyService) {
        this.tokenGuard = tokenGuard;
        this.service = service;
        this.keyService = keyService;
    }

    @PostMapping("/tenants")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createTenant(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody AdminService.CreateTenantRequest body) {
        tokenGuard.require(authorization);
        return service.createTenant(body);
    }

    @PostMapping("/tenants/{tenantId}/keys")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyService.CreatedKey createTenantKey(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID tenantId) {
        tokenGuard.require(authorization);
        return keyService.create(tenantId);
    }

    @PostMapping("/tenants/{tenantId}/suspend")
    public Map<String, String> suspend(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID tenantId) {
        tokenGuard.require(authorization);
        return service.setSuspended(tenantId, true);
    }

    @PostMapping("/tenants/{tenantId}/resume")
    public Map<String, String> resume(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID tenantId) {
        tokenGuard.require(authorization);
        return service.setSuspended(tenantId, false);
    }

    @PostMapping("/suppressions")
    public Map<String, String> addSuppression(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody AdminService.SuppressionRequest request) {
        tokenGuard.require(authorization);
        return service.addSuppression(request);
    }

    @DeleteMapping("/suppressions/{tenantId}/{channel}/{hash}")
    public void removeSuppression(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID tenantId, @PathVariable String channel, @PathVariable String hash) {
        tokenGuard.require(authorization);
        service.removeSuppression(tenantId, channel, hash);
    }
}
