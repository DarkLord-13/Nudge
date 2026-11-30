package com.example.nudge.dashboard;

import com.example.nudge.common.ApiException;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.persistence.TenantRepository;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** Authenticates dashboard users and resolves their tenant from the database. */
@Service
class DashboardAccounts implements UserDetailsService {
    private final DashboardUserRepository users;
    private final TenantRepository tenants;
    private final PasswordEncoder passwords;

    DashboardAccounts(DashboardUserRepository users, TenantRepository tenants, PasswordEncoder passwords) {
        this.users = users;
        this.tenants = tenants;
        this.passwords = passwords;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        String email = normalize(username);
        var user = users.findById(email).orElseThrow(() -> new UsernameNotFoundException("Unknown account"));
        boolean enabled = tenants.findById(user.tenantId()).filter(Tenant::isActive).isPresent();
        return User.withUsername(email).password(user.passwordHash()).roles("DASHBOARD").disabled(!enabled).build();
    }

    /** Recheck suspension on every request, including requests from sessions issued earlier. */
    /** Resolves the session's current tenant and rejects accounts suspended after login. */
    Tenant requireTenant(String email) {
        return users.findById(email).flatMap(user -> tenants.findById(user.tenantId()))
                .filter(Tenant::isActive)
                .orElseThrow(() -> new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Dashboard access is unavailable."));
    }

    /** Creates one BCrypt-protected user for an existing active tenant. */
    String provision(UUID tenantId, String address, String password) {
        String email = normalize(address);
        if (password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PASSWORD",
                    "Use at least 12 characters and no more than 72 UTF-8 bytes.");
        }
        if (tenants.findById(tenantId).filter(Tenant::isActive).isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Active tenant not found.");
        }
        // Persist, rather than merge by assigned email: provisioning must never replace an existing account.
        try {
            users.insert(email, tenantId, passwords.encode(password));
        } catch (DataIntegrityViolationException exception) {
            throw new ApiException(HttpStatus.CONFLICT, "ACCOUNT_EXISTS", "Dashboard account could not be created.");
        }
        return email;
    }

    private static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }
}
