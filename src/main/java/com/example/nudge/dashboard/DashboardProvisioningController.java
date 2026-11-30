package com.example.nudge.dashboard;

import com.example.nudge.admin.AdminTokenGuard;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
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

    DashboardProvisioningController(AdminTokenGuard admin, DashboardAccounts accounts) {
        this.admin = admin;
        this.accounts = accounts;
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
    record AccountCreated(String email) {}
}
