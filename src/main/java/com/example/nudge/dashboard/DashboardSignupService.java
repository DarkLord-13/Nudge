package com.example.nudge.dashboard;

import com.example.nudge.common.ApiException;
import com.example.nudge.persistence.Plan;
import com.example.nudge.persistence.PlanRepository;
import com.example.nudge.persistence.Tenant;
import com.example.nudge.persistence.TenantRepository;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DashboardSignupService {
    private final TenantRepository tenants;
    private final PlanRepository plans;
    private final DashboardUserRepository users;
    private final PasswordEncoder passwords;

    DashboardSignupService(TenantRepository tenants, PlanRepository plans,
                           DashboardUserRepository users, PasswordEncoder passwords) {
        this.tenants = tenants;
        this.plans = plans;
        this.users = users;
        this.passwords = passwords;
    }

    @Transactional
    public SignupResult signup(String organizationName, String email, String password) {
        String name = organizationName == null ? "" : organizationName.strip();
        if (name.isEmpty() || name.length() > 200) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TENANT",
                    "Organization name must be between 1 and 200 characters.");
        }

        String normalizedEmail = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        if (normalizedEmail.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_EMAIL", "A valid email is required.");
        }
        if (password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PASSWORD",
                    "Use at least 12 characters and no more than 72 UTF-8 bytes.");
        }

        Plan plan = plans.findById("STARTER")
                .orElseThrow(() -> new ApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                        "STARTER_PLAN_MISSING", "The default plan is unavailable."));
        Tenant tenant = tenants.save(new Tenant(name, plan, tenants.currentTime()));

        try {
            users.insert(normalizedEmail, tenant.getId(), passwords.encode(password));
        } catch (DataIntegrityViolationException exception) {
            throw new ApiException(HttpStatus.CONFLICT, "ACCOUNT_EXISTS",
                    "An account already exists for this email.");
        }
        return new SignupResult(normalizedEmail, tenant.getName());
    }

    public record SignupResult(String email, String tenantName) {}
}
