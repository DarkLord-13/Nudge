package com.example.nudge.dashboard;

import com.example.nudge.security.CryptoService;
import com.example.nudge.ratelimit.RateLimitService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/** Applies session authentication and CSRF only to the dashboard API, leaving bearer APIs unchanged. */
@Configuration(proxyBeanMethods = false)
class DashboardSecurity {
    @Bean
    PasswordEncoder dashboardPasswordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    SecurityFilterChain dashboardChain(HttpSecurity http, RateLimitService limits, CryptoService crypto) throws Exception {
        return http.securityMatcher("/app/api/**")
                .authorizeHttpRequests(rules -> rules.requestMatchers(
                                "/app/api/csrf", "/app/api/login", "/app/api/signup").permitAll()
                        .anyRequest().hasRole("DASHBOARD"))
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, exception) -> response.setStatus(401)))
                .formLogin(login -> login.loginPage("/app/api/login").loginProcessingUrl("/app/api/login")
                        .usernameParameter("email")
                        .successHandler((request, response, authentication) -> response.setStatus(204))
                        .failureHandler((request, response, exception) -> response.setStatus(401)))
                .logout(logout -> logout.logoutUrl("/app/api/logout")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .addFilterBefore(new LoginThrottle(limits, crypto), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    private static final class LoginThrottle extends OncePerRequestFilter {
        private final RateLimitService limits;
        private final CryptoService crypto;

        private LoginThrottle(RateLimitService limits, CryptoService crypto) {
            this.limits = limits;
            this.crypto = crypto;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            return !"POST".equals(request.getMethod()) || !"/app/api/login".equals(request.getServletPath());
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            String email = request.getParameter("email");
            if (email == null || email.isBlank()) {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST, "Email is required.");
                return;
            }
            String accountKey = HexFormat.of().formatHex(crypto.recipientHash(email.strip().toLowerCase(Locale.ROOT)));
            var result = limits.consume("nudge:dashboard:login:" + accountKey, 10);
            if (!result.allowed()) {
                response.setHeader("Retry-After", Integer.toString(result.retryAfterSeconds()));
                response.setStatus(429);
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
