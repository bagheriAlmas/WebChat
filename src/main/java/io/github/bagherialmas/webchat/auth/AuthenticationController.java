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
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

@Controller
class AuthenticationController {
    private final AuthenticationService auth;

    private final RateLimits limits;
    private final SocketTickets socketTickets;
    private final long attachmentLimit;

    AuthenticationController(AuthenticationService auth, RateLimits limits, SocketTickets socketTickets,
                             @org.springframework.beans.factory.annotation.Value("${spring.servlet.multipart.max-file-size}") String maxSize) {
        this.auth = auth;
        this.limits = limits;
        this.socketTickets = socketTickets;
        this.attachmentLimit = org.springframework.util.unit.DataSize.parse(maxSize).toBytes();
    }

    private void throttleLogin(HttpServletRequest request, String identifier) {
        limits.check("login-ip:" + request.getRemoteAddr(), 40, 60);
        limits.check("login-account:" + AuthenticationService.normalize(identifier), 12, 60);
    }

    @GetMapping("/api/socket-csrf") @ResponseBody
    SocketCsrf socketCsrf(@AuthenticationPrincipal Jwt jwt, HttpServletResponse response) {
        limits.check("socket-ticket:" + jwt.getSubject(), 30, 60);
        response.setHeader("Cache-Control", "no-store");
        return new SocketCsrf(socketTickets.issue(jwt));
    }

    @GetMapping("/login") String login() { return "login"; }
    @GetMapping("/register") String register() { return "register"; }

    @PostMapping("/login")
    String login(@RequestParam String username, @RequestParam String password, HttpServletRequest request,
                 HttpServletResponse response) {
        try {
            throttleLogin(request, username);
            SecurityConfiguration.setCookies(request, response, auth.login(username, password));
            return "redirect:/home";
        } catch (ApiFailure failure) {
            return "redirect:/login?error";
        }
    }

    @PostMapping("/register")
    String register(@RequestParam String username, @RequestParam String name, @RequestParam String email,
                    @RequestParam String password, Model model, HttpServletRequest request) {
        try {
            limits.check("register-ip:" + request.getRemoteAddr(), 12, 60);
            auth.register(username, email, name, password);
            return "redirect:/login?registered";
        } catch (ApiFailure failure) {
            model.addAttribute("username", username);
            model.addAttribute("name", name);
            model.addAttribute("email", email);
            model.addAttribute("error", failure.status() == HttpStatus.CONFLICT
                    ? "این ایمیل یا نام کاربری قبلاً ثبت شده است." : "اطلاعات ثبت‌نام معتبر نیست.");
            return "register";
        }
    }

    @PostMapping("/logout")
    String logout(HttpServletRequest request, HttpServletResponse response) {
        auth.logout(SecurityConfiguration.cookie(request, SecurityConfiguration.REFRESH_COOKIE), null);
        SecurityConfiguration.clearCookies(request, response);
        return "redirect:/login?logout";
    }

    @PostMapping("/browser/refresh") @ResponseStatus(HttpStatus.NO_CONTENT)
    void refreshBrowser(HttpServletRequest request, HttpServletResponse response) {
        try {
            limits.check("refresh-ip:" + request.getRemoteAddr(), 60, 60);
            SecurityConfiguration.setCookies(request, response,
                    auth.refresh(SecurityConfiguration.cookie(request, SecurityConfiguration.REFRESH_COOKIE)));
        } catch (ApiFailure failure) {
            SecurityConfiguration.clearCookies(request, response);
            throw failure;
        }
    }

    @GetMapping({"/", "/home"})
    String home(@AuthenticationPrincipal Jwt jwt, CsrfToken csrf, Model model) {
        model.addAttribute("name", jwt.getClaimAsString("name"));
        model.addAttribute("userId", AuthenticationService.userId(jwt));
        model.addAttribute("csrfToken", csrf.getToken());
        model.addAttribute("csrfHeader", csrf.getHeaderName());
        model.addAttribute("attachmentLimit", attachmentLimit);
        return "home";
    }

    @PostMapping("/api/auth/register") @ResponseStatus(HttpStatus.CREATED)
    void registerApi(@Valid @RequestBody Registration input, HttpServletRequest request) {
        limits.check("register-ip:" + request.getRemoteAddr(), 12, 60);
        auth.register(input.username(), input.email(), input.displayName(), input.password());
    }

    @PostMapping("/api/auth/login") @ResponseBody
    AuthenticationService.Tokens loginApi(@Valid @RequestBody Login input, HttpServletRequest request) {
        throttleLogin(request, input.identifier());
        return auth.login(input.identifier(), input.password());
    }

    @PostMapping("/api/auth/refresh") @ResponseBody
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
    record Registration(@NotBlank @Size(max = 40) String username, @NotBlank @Email @Size(max = 254) String email,
                        @NotBlank @Size(max = 100) String displayName, @NotBlank @Size(max = 72) String password) {}
    record Login(@NotBlank @Size(max = 254) String identifier, @NotBlank @Size(max = 72) String password) {}
    record Refresh(@NotBlank @Size(min = 43, max = 43) String refreshToken) {}
}
