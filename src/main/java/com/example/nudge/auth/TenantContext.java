package com.example.nudge.auth;

import java.util.UUID;
import java.util.function.Supplier;

/** Request-thread tenant identity, set and always removed by {@link ApiKeyFilter}. Not propagated to workers. */
public final class TenantContext {
    private static final ThreadLocal<UUID> CURRENT = new ThreadLocal<>();

    private TenantContext() {
    }

    public static UUID requireTenantId() {
        UUID tenantId = CURRENT.get();
        if (tenantId == null) {
            throw new IllegalStateException("No authenticated tenant is set");
        }

        return tenantId;
    }

    /** Runs a synchronous application call under an already authenticated tenant. */
    public static <T> T asTenant(UUID tenantId, Supplier<T> action) {
        UUID previous = CURRENT.get();
        set(tenantId);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                clear();
            } else {
                set(previous);
            }
        }
    }

    static void set(UUID tenantId) {
        CURRENT.set(tenantId);
    }

    static void clear() {
        CURRENT.remove();
    }
}
