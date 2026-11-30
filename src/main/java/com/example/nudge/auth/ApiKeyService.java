package com.example.nudge.auth;

import com.example.nudge.common.ApiException;
import com.example.nudge.persistence.ApiKey;
import com.example.nudge.persistence.ApiKeyRepository;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.persistence.TenantRepository;
import com.example.nudge.security.CryptoService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Key issuance, digest-only authentication, and revocation with per-tenant key limits. */
@Service
public class ApiKeyService {
    private final ApiKeyRepository apiKeyRepository;
    private final TenantRepository tenantRepository;
    private final SecureRandom random = new SecureRandom();

    public ApiKeyService(ApiKeyRepository apiKeyRepository, TenantRepository tenantRepository) {
        this.apiKeyRepository = apiKeyRepository;
        this.tenantRepository = tenantRepository;
    }

    /** Returns the plaintext secret once; concurrent issuance is serialized by the tenant lock. */
    @Transactional
    public ApiKeyService.CreatedKey create(UUID tenantId) {
        Tenant tenant = tenantRepository.lockById(tenantId).filter(Tenant::isActive).orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Tenant not found or inactive."));

        if (apiKeyRepository.countByTenantIdAndStatus(tenantId, "ACTIVE") >= tenant.getPlan().getMaxActiveKeys()) {
            throw new ApiException(HttpStatus.CONFLICT, "KEY_LIMIT_REACHED", "The active API key limit has been reached.");
        }

        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String rawKey = "ntf_live_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        String prefix = rawKey.substring(0, 12);

        ApiKey key = apiKeyRepository.save(new ApiKey(tenant, hash(rawKey), prefix, tenantRepository.currentTime()));

        return new ApiKeyService.CreatedKey(key.getId(), rawKey, prefix);
    }

    @Transactional
    public void revoke(UUID tenantId, UUID keyId) {
        // Use the same lock as issuance so revocation cannot race a key-limit decision.
        tenantRepository.lockById(tenantId);

        var key = apiKeyRepository.findByIdAndTenantIdAndStatus(keyId, tenantId, "ACTIVE").orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "API key not found."));

        key.revoke(tenantRepository.currentTime());
    }

    @Transactional(readOnly = true)
    public Optional<AuthenticatedKey> authenticate(String rawKey) {
        byte[] digest = hash(rawKey);
        Optional<ApiKey> result = apiKeyRepository.findByKeyHash(digest);

        if (result.isEmpty()) {
            return Optional.empty();
        }

        ApiKey key = result.get();
        if (!key.isActive() || !MessageDigest.isEqual(digest, key.getKeyHash())) {
            return Optional.empty();
        }

        AuthenticatedKey authenticatedKey = new AuthenticatedKey(
                key.getId(),
                key.getTenant().getId(),
                key.getTenant().isActive(),
                key.getTenant().getPlan().getRatePerMinute());
        return Optional.of(authenticatedKey);
    }

    @Transactional
    public void recordUse(UUID keyId) {
        apiKeyRepository.recordUse(keyId, tenantRepository.currentTime());
    }

    private byte[] hash(String rawKey) {
        return CryptoService.sha256(rawKey.getBytes(StandardCharsets.UTF_8));
    }


    public record AuthenticatedKey(UUID keyId, UUID tenantId, boolean tenantActive, int ratePerMinute) {
    }

    public record CreatedKey(UUID id, String key, String prefix) {
    }

}
