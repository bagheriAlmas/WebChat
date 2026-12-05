package io.github.bagherialmas.webchat.auth;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.github.bagherialmas.webchat.common.ApiErrors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.web.util.WebUtils;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {
    static final String AUTH_COOKIE = "webchat_token";
    static final String REFRESH_COOKIE = "webchat_refresh";

    @Bean PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean SecretKey jwtKey(@Value("${webchat.jwt-secret}") String configured,
                          @Value("${webchat.production:false}") boolean production) {
        byte[] key = new byte[32];
        if (configured.isBlank() && !production) {
            new SecureRandom().nextBytes(key);
        } else {
            key = Base64.getDecoder().decode(configured);
            if (key.length < 32) throw new IllegalArgumentException("JWT_SECRET must encode at least 32 bytes");
        }
        return new SecretKeySpec(key, "HmacSHA256");
    }

    @Bean JwtEncoder jwtEncoder(SecretKey jwtKey) {
        return NimbusJwtEncoder.withSecretKey(jwtKey).algorithm(MacAlgorithm.HS256).build();
    }

    @Bean JwtDecoder jwtDecoder(SecretKey jwtKey, AuthenticationService auth) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtKey).macAlgorithm(MacAlgorithm.HS256).build();
        var issuer = JwtValidators.createDefaultWithIssuer(AuthenticationService.ISSUER);
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(issuer, jwt -> auth.active(jwt)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"))));
        return decoder;
    }

    @Bean SecurityFilterChain webSecurity(HttpSecurity http,
                                          @Value("${webchat.production:false}") boolean production,
                                          @Value("${webchat.metrics-token:}") String metricsToken) throws Exception {
        var paths = PathPatternRequestMatcher.withDefaults();
        var publicPages = new OrRequestMatcher(paths.matcher("/login"), paths.matcher("/register"),
                paths.matcher("/styles.css"), paths.matcher("/chat.js"), paths.matcher("/error"),
                paths.matcher("/webjars/**"), paths.matcher("/browser/refresh"), paths.matcher("/logout"),
                paths.matcher("/api/auth/**"));
        if (!metricsToken.isEmpty() && metricsToken.length() < 32) {
            throw new IllegalArgumentException("MANAGEMENT_METRICS_TOKEN must contain at least 32 characters");
        }
        var websocket = paths.matcher("/ws");
        var metrics = new OrRequestMatcher(paths.matcher("/actuator/metrics"), paths.matcher("/actuator/metrics/**"));
        var api = paths.matcher("/api/**");
        var login = new LoginUrlAuthenticationEntryPoint("/login");
        var bearer = new DefaultBearerTokenResolver();

        http.headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(
                        "default-src 'self'; connect-src 'self'; img-src 'self' blob:; media-src 'self' blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(publicPages, websocket).permitAll()
                        .requestMatchers(metrics).access((authentication, context) -> {
                            String actual = context.getRequest().getHeader("X-Management-Token");
                            boolean allowed = !metricsToken.isEmpty() && actual != null
                                    && java.security.MessageDigest.isEqual(metricsToken.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                    actual.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            return new org.springframework.security.authorization.AuthorizationDecision(allowed);
                        })
                        .requestMatchers("/actuator/**").denyAll()
                        .anyRequest().authenticated())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.csrfTokenRepository(new CookieCsrfTokenRepository())
                        .ignoringRequestMatchers(request -> api.matches(request)
                                && (bearerHeader(request) || (cookie(request, AUTH_COOKIE) == null
                                && cookie(request, REFRESH_COOKIE) == null))))
                .requestCache(cache -> cache.disable())
                .logout(logout -> logout.disable())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, cause) -> {
                            if (api.matches(request) || websocket.matches(request)) {
                                ApiErrors.write(response, 401, "INVALID_AUTHENTICATION");
                            } else {
                                login.commence(request, response, cause);
                            }
                        })
                        .accessDeniedHandler((request, response, cause) -> ApiErrors.write(response, 403, "ACCESS_DENIED")))
                .oauth2ResourceServer(resource -> resource
                        .authenticationEntryPoint((request, response, cause) -> {
                            if (api.matches(request) || websocket.matches(request)) {
                                ApiErrors.write(response, 401, "INVALID_AUTHENTICATION");
                            } else {
                                writeCookie(response, AUTH_COOKIE, "", Duration.ZERO, request.isSecure());
                                login.commence(request, response, cause);
                            }
                        })
                        .bearerTokenResolver(request -> {
                            if (publicPages.matches(request) || metrics.matches(request)) return null;
                            String header = bearer.resolve(request);
                            return header == null ? cookie(request, AUTH_COOKIE) : header;
                        })
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(
                                token -> new org.springframework.security.oauth2.server.resource.authentication
                                        .JwtAuthenticationToken(token, java.util.List.of(), token.getSubject()))));
        if (production) http.redirectToHttps(https -> {});
        return http.build();
    }

    private static boolean bearerHeader(HttpServletRequest request) {
        String value = request.getHeader(HttpHeaders.AUTHORIZATION);
        return value != null && value.regionMatches(true, 0, "Bearer ", 0, 7);
    }

    static String cookie(HttpServletRequest request, String name) {
        var cookie = WebUtils.getCookie(request, name);
        return cookie == null ? null : cookie.getValue();
    }

    static void setCookies(HttpServletRequest request, HttpServletResponse response, AuthenticationService.Tokens tokens) {
        Instant now = Instant.now();
        writeCookie(response, AUTH_COOKIE, tokens.accessToken(), Duration.between(now, tokens.expiresAt()), request.isSecure());
        writeCookie(response, REFRESH_COOKIE, tokens.refreshToken(),
                Duration.between(now, tokens.refreshExpiresAt()), request.isSecure());
    }

    static void clearCookies(HttpServletRequest request, HttpServletResponse response) {
        writeCookie(response, AUTH_COOKIE, "", Duration.ZERO, request.isSecure());
        writeCookie(response, REFRESH_COOKIE, "", Duration.ZERO, request.isSecure());
    }

    private static void writeCookie(HttpServletResponse response, String name, String value, Duration age, boolean secure) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(name, value).httpOnly(true)
                .secure(secure).sameSite("Lax").path("/").maxAge(age).build().toString());
    }
}
