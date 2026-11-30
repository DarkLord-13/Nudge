package com.example.nudge.admin;

import com.example.nudge.common.ApiException;
import com.example.nudge.common.Recipient;
import com.example.nudge.persistence.PlanRepository;
import com.example.nudge.persistence.Suppression;
import com.example.nudge.persistence.SuppressionRepository;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.security.CryptoService;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.example.nudge.persistence.Plan;

/** Administrative tenant lifecycle and manual suppression operations. */
@Service
@Transactional
public class AdminService {
    private final TenantRepository tenants;
    private final PlanRepository plans;
    private final SuppressionRepository suppressions;
    private final CryptoService crypto;

    public AdminService(TenantRepository tenants, PlanRepository plans,
                        SuppressionRepository suppressions, CryptoService crypto) {
        this.tenants = tenants;
        this.plans = plans;
        this.suppressions = suppressions;
        this.crypto = crypto;
    }

    public Map<String, Object> createTenant(CreateTenantRequest request) {
        if (request.name() == null || request.name().isBlank() || request.name().length() > 200) {
            throw invalid("Tenant name is required.");
        }
        if (request.planId() == null || request.planId().isBlank()) {
            throw invalid("Plan ID is required.");
        }
        var plan = plans.findById(request.planId()).orElseThrow(() -> invalid("Unknown plan."));
        var tenant = tenants.save(new Tenant(request.name().trim(), plan, tenants.currentTime()));
        return Map.of("id", tenant.getId(), "name", tenant.getName(),
                "plan_id", plan.getId(), "status", tenant.getStatus());
    }

    public Map<String, String> setSuspended(UUID tenantId, boolean suspended) {
        Tenant tenant = requireTenant(tenantId);
        if (suspended) {
            tenant.suspend();
        } else {
            tenant.resume();
        }
        return Map.of("status", tenant.getStatus());
    }

    public Map<String, String> addSuppression(SuppressionRequest request) {
        if (request.tenantId() == null || request.channel() == null) {
            throw invalid("Tenant, channel, and address are required.");
        }
        String channel = request.channel().toUpperCase(Locale.ROOT);
        String address = Recipient.normalize(channel, request.address());
        requireTenant(request.tenantId());
        suppressions.addIfAbsent(request.tenantId(), channel, crypto.recipientHash(address), "MANUAL");
        return Map.of("status", "SUPPRESSED");
    }

    public void removeSuppression(UUID tenantId, String channel, String hash) {
        byte[] bytes;
        try {
            bytes = HexFormat.of().parseHex(hash);
        } catch (IllegalArgumentException exception) {
            throw invalid("Suppression hash is invalid.");
        }
        suppressions.deleteById(new Suppression.Key(tenantId, channel.toUpperCase(Locale.ROOT), bytes));
    }

    private Tenant requireTenant(UUID id) {
        return tenants.lockById(id).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Tenant not found."));
    }

    private ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }


    public record CreateTenantRequest(String name, String planId) {
    }

    public record SuppressionRequest(UUID tenantId, String channel, String address) {
    }

}
