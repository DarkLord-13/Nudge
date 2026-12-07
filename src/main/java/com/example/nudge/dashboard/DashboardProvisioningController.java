package com.example.nudge.dashboard;

import com.example.nudge.admin.AdminTokenGuard;
import com.example.nudge.common.ApiException;
import com.example.nudge.ratelimit.RateLimitService;
import com.example.nudge.security.CryptoService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Provisions dashboard accounts through the internal admin API, not through public registration. */
@RestController
class DashboardProvisioningController {
    private final AdminTokenGuard admin;
    private final DashboardAccounts accounts;
    private final DashboardSignupService signupService;
    private final RateLimitService limits;
    private final CryptoService crypto;

    DashboardProvisioningController(AdminTokenGuard admin, DashboardAccounts accounts,
                                    DashboardSignupService signupService, RateLimitService limits,
                                    CryptoService crypto) {
        this.admin = admin;
        this.accounts = accounts;
        this.signupService = signupService;
        this.limits = limits;
        this.crypto = crypto;
    }

    @PostMapping("/app/api/signup")
    @ResponseStatus(HttpStatus.CREATED)
    DashboardSignupService.SignupResult signup(@Valid @RequestBody SignupRequest request) {
        String email = request.email().strip().toLowerCase(Locale.ROOT);
        String accountKey = HexFormat.of().formatHex(
                crypto.recipientHash(email));
        var result = limits.consume("nudge:dashboard:signup:" + accountKey, 5);
        if (!result.allowed()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS",
                    "Too many signup attempts. Please try again shortly.");
        }
        return signupService.signup(request.organizationName(), email, request.password());
    }

    @PostMapping("/admin/tenants/{tenantId}/dashboard-users")
    @ResponseStatus(HttpStatus.CREATED)
    AccountCreated provision(@RequestHeader(value = "Authorization", required = false) String token,
                             @PathVariable UUID tenantId, @Valid @RequestBody CreateAccount request) {
        admin.require(token);
        return new AccountCreated(accounts.provision(tenantId, request.email(), request.password()));
    }

    record CreateAccount(@NotBlank @Email @Size(max = 254) String email,
                         @NotBlank @Size(max = 72) String password) {}
    record SignupRequest(@NotBlank @Size(max = 200) String organizationName,
                         @NotBlank @Email @Size(max = 254) String email,
                         @NotBlank @Size(max = 72) String password) {}
    record AccountCreated(String email) {}
}
