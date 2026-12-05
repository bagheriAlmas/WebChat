package io.github.bagherialmas.webchat.auth;

import io.github.bagherialmas.webchat.common.ApiFailure;
import io.github.bagherialmas.webchat.common.RateLimits;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
class AuthenticationController {
    private final AuthenticationService auth;

    private final RateLimits limits;
    private final SocketTickets socketTickets;
    AuthenticationController(AuthenticationService auth, RateLimits limits, SocketTickets socketTickets) {
        this.auth = auth;
        this.limits = limits;
        this.socketTickets = socketTickets;
    }

    private void throttleLogin(HttpServletRequest request, String identifier) {
        limits.check("login-ip:" + request.getRemoteAddr(), 40, 60);
        limits.check("login-account:" + AuthenticationService.normalize(identifier), 12, 60);
    }

    @GetMapping("/api/socket-csrf")
    SocketCsrf socketCsrf(@AuthenticationPrincipal Jwt jwt, HttpServletResponse response) {
        limits.check("socket-ticket:" + jwt.getSubject(), 30, 60);
        response.setHeader("Cache-Control", "no-store");
        return new SocketCsrf(socketTickets.issue(jwt));
    }

    @GetMapping("/api/auth/browser/csrf")
    BrowserCsrf browserCsrf(CsrfToken csrf, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return new BrowserCsrf(csrf.getHeaderName(), csrf.getToken());
    }

    @PostMapping("/api/auth/browser/login") @ResponseStatus(HttpStatus.NO_CONTENT)
    void loginBrowser(@Valid @RequestBody Login input, HttpServletRequest request, HttpServletResponse response) {
        throttleLogin(request, input.identifier());
        SecurityConfiguration.setCookies(request, response, auth.login(input.identifier(), input.password()));
    }

    @PostMapping("/api/auth/browser/refresh") @ResponseStatus(HttpStatus.NO_CONTENT)
    void refreshBrowser(HttpServletRequest request, HttpServletResponse response) {
        limits.check("refresh-ip:" + request.getRemoteAddr(), 60, 60);
        try {
            SecurityConfiguration.setCookies(request, response,
                    auth.refresh(SecurityConfiguration.cookie(request, SecurityConfiguration.REFRESH_COOKIE)));
        } catch (ApiFailure failure) {
            if (failure.status() == HttpStatus.UNAUTHORIZED) SecurityConfiguration.clearCookies(request, response);
            throw failure;
        }
    }

    @PostMapping("/api/auth/browser/logout") @ResponseStatus(HttpStatus.NO_CONTENT)
    void logoutBrowser(HttpServletRequest request, HttpServletResponse response) {
        limits.check("logout-ip:" + request.getRemoteAddr(), 60, 60);
        auth.logout(SecurityConfiguration.cookie(request, SecurityConfiguration.REFRESH_COOKIE), null);
        SecurityConfiguration.clearCookies(request, response);
    }

    @PostMapping("/api/auth/register") @ResponseStatus(HttpStatus.CREATED)
    void registerApi(@Valid @RequestBody Registration input, HttpServletRequest request) {
        limits.check("register-ip:" + request.getRemoteAddr(), 12, 60);
        auth.register(input.username(), input.email(), input.displayName(), input.password());
    }

    @PostMapping("/api/auth/login")
    AuthenticationService.Tokens loginApi(@Valid @RequestBody Login input, HttpServletRequest request) {
        throttleLogin(request, input.identifier());
        return auth.login(input.identifier(), input.password());
    }

    @PostMapping("/api/auth/refresh")
    AuthenticationService.Tokens refreshApi(@Valid @RequestBody Refresh input, HttpServletRequest request) {
        limits.check("refresh-ip:" + request.getRemoteAddr(), 60, 60);
        return auth.refresh(input.refreshToken());
    }

    @PostMapping("/api/auth/logout") @ResponseStatus(HttpStatus.NO_CONTENT)
    void logoutApi(@Valid @RequestBody Refresh input, HttpServletRequest request) {
        limits.check("logout-ip:" + request.getRemoteAddr(), 60, 60);
        auth.logout(input.refreshToken(), null);
    }

    record SocketCsrf(String token) {}
    record BrowserCsrf(String headerName, String token) {}
    record Registration(@NotBlank @Size(max = 40) String username, @NotBlank @Email @Size(max = 254) String email,
                        @NotBlank @Size(max = 100) String displayName, @NotBlank @Size(max = 72) String password) {}
    record Login(@NotBlank @Size(max = 254) String identifier, @NotBlank @Size(max = 72) String password) {}
    record Refresh(@NotBlank @Size(min = 43, max = 43) String refreshToken) {}
}
