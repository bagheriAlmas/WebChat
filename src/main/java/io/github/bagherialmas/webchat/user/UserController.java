package io.github.bagherialmas.webchat.user;

import io.github.bagherialmas.webchat.auth.AuthenticationService;
import io.github.bagherialmas.webchat.common.RateLimits;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class UserController {
    private final UserService users;
    private final RateLimits limits;

    UserController(UserService users, RateLimits limits) { this.users = users; this.limits = limits; }

    @GetMapping("/users/me") UserService.Profile me(@AuthenticationPrincipal Jwt jwt) {
        return users.me(AuthenticationService.userId(jwt));
    }

    @PatchMapping("/users/me") UserService.Profile update(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Profile input) {
        return users.update(AuthenticationService.userId(jwt), input.displayName(), input.avatarUrl(), input.bio());
    }

    @GetMapping("/users/search") List<UserService.PublicProfile> search(@AuthenticationPrincipal Jwt jwt,
            @RequestParam String q, @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "20") int limit) {
        long user = AuthenticationService.userId(jwt);
        limits.check("user-search:" + user, 30, 60);
        return users.search(user, q, after, limit);
    }

    @GetMapping("/blocks") List<UserService.PublicProfile> blocks(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") long after, @RequestParam(defaultValue = "30") int limit) {
        return users.blocks(AuthenticationService.userId(jwt), after, limit);
    }

    @PutMapping("/blocks/{userId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    void block(@AuthenticationPrincipal Jwt jwt, @PathVariable long userId) {
        users.block(AuthenticationService.userId(jwt), userId, true);
    }

    @DeleteMapping("/blocks/{userId}") @ResponseStatus(HttpStatus.NO_CONTENT)
    void unblock(@AuthenticationPrincipal Jwt jwt, @PathVariable long userId) {
        users.block(AuthenticationService.userId(jwt), userId, false);
    }

    record Profile(@NotBlank @Size(max = 100) String displayName, @Size(max = 512) String avatarUrl,
                   @NotNull @Size(max = 500) String bio) {}
}
