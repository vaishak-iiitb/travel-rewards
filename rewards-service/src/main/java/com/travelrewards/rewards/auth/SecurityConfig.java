package com.travelrewards.rewards.auth;

import com.travelrewards.commons.security.AccessTokenDenylist;
import com.travelrewards.commons.security.JwtSupport;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;

/**
 * Two filter chains (ADR-21):
 * <ul>
 *   <li><b>/internal/**</b>: service-to-service only. A service token signed by the
 *       service key, {@code iss=booking-service}, {@code aud=rewards-service}, and
 *       {@code SCOPE_rewards:reserve} required. A user token fails signature validation: 401.</li>
 *   <li><b>everything else</b>: user tokens ({@code SCOPE_user}), except register, login,
 *       refresh, health, info, prometheus and OpenAPI. Stateless and no CSRF: there are no
 *       cookies, only bearer tokens in a header, so CSRF does not apply.</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {

    public static final String SERVICE_SCOPE = "rewards:reserve";

    @Bean
    JwtKeys jwtKeys(AuthProperties props) {
        return JwtKeys.load(props);
    }

    @Bean
    JwtEncoder userJwtEncoder(JwtKeys keys) {
        return JwtSupport.encoder(keys.userPublic(), keys.userPrivate(), "user-1");
    }

    @Bean
    AccessTokenDenylist accessTokenDenylist(StringRedisTemplate redis, Clock clock) {
        return new AccessTokenDenylist(redis, clock);
    }

    @Bean
    @Primary
    JwtDecoder userJwtDecoder(JwtKeys keys, Clock clock, AuthProperties props, AccessTokenDenylist denylist) {
        return JwtSupport.decoder(keys.userPublic(), clock, props.issuer(), props.audience(), denylist);
    }

    @Bean
    JwtDecoder serviceJwtDecoder(JwtKeys keys, Clock clock, AuthProperties props) {
        return JwtSupport.decoder(keys.servicePublic(), clock, props.serviceIssuer(), props.serviceAudience());
    }

    @Bean
    PasswordEncoder passwordEncoder(AuthProperties props) {
        return new BCryptPasswordEncoder(props.bcryptStrength());
    }

    @Bean
    UserRepository userRepository(JdbcClient jdbc) {
        return new UserRepository(jdbc);
    }

    @Bean
    RefreshTokenRepository refreshTokenRepository(JdbcClient jdbc) {
        return new RefreshTokenRepository(jdbc);
    }

    @Bean
    AccessTokenIssuer accessTokenIssuer(JwtEncoder userJwtEncoder, Clock clock, AuthProperties props) {
        return new AccessTokenIssuer(userJwtEncoder, clock, props);
    }

    @Bean
    AuthService authService(UserRepository users, RefreshTokenRepository tokens, AccessTokenIssuer issuer,
                            AccessTokenDenylist denylist, PasswordEncoder passwords, Clock clock, AuthProperties props,
                            DataSource dataSource) {
        return new AuthService(users, tokens, issuer, denylist, passwords, clock, props, dataSource);
    }

    /**
     * The filter chains need {@code HttpSecurity}, which only exists in a servlet web application.
     * Headless runs (the DLQ replay tool, consumer-only tests with web-application-type=none) skip them.
     */
    @Configuration
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class FilterChains {

    @Bean
    @Order(1)
    SecurityFilterChain internalChain(HttpSecurity http, @Qualifier("serviceJwtDecoder") JwtDecoder serviceJwtDecoder,
                                      ObjectMapper mapper) throws Exception {
        ProblemAuthHandlers problems = new ProblemAuthHandlers(mapper);
        http.securityMatcher("/internal/**")
                .authorizeHttpRequests(a -> a.anyRequest().hasAuthority("SCOPE_" + SERVICE_SCOPE))
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(serviceJwtDecoder))
                        .authenticationEntryPoint(problems.entryPoint())
                        .accessDeniedHandler(problems.accessDenied()))
                .exceptionHandling(e -> e.authenticationEntryPoint(problems.entryPoint())
                        .accessDeniedHandler(problems.accessDenied()))
                .headers(h -> h // S25: API responses are data, never pages: no framing, no referrer, no active content
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(
                                req -> req.getRequestURI().startsWith("/api/") || req.getRequestURI().startsWith("/internal/"),
                                new StaticHeadersWriter("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"))))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(c -> c.disable());
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain apiChain(HttpSecurity http, @Qualifier("userJwtDecoder") JwtDecoder userJwtDecoder,
                                 ObjectMapper mapper) throws Exception {
        ProblemAuthHandlers problems = new ProblemAuthHandlers(mapper);
        http.authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login", "/api/auth/refresh").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info", "/actuator/prometheus").permitAll()
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html", "/error").permitAll()
                        .anyRequest().hasAuthority("SCOPE_user"))
                .oauth2ResourceServer(o -> o.jwt(j -> j.decoder(userJwtDecoder))
                        .authenticationEntryPoint(problems.entryPoint())
                        .accessDeniedHandler(problems.accessDenied()))
                .exceptionHandling(e -> e.authenticationEntryPoint(problems.entryPoint())
                        .accessDeniedHandler(problems.accessDenied()))
                .headers(h -> h // S25: API responses are data, never pages: no framing, no referrer, no active content
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(
                                req -> req.getRequestURI().startsWith("/api/") || req.getRequestURI().startsWith("/internal/"),
                                new StaticHeadersWriter("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"))))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(c -> c.disable());
        return http.build();
    }
}
}
