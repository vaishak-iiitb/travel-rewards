package com.travelrewards.booking.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.travelrewards.commons.security.JwtSupport;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;

/**
 * One chain: flight search, health and API docs are public; everything else needs a user access
 * token (RS256, iss/aud as rewards issues them, scope=user). Booking cannot see rewards' Redis
 * denylist, so a token revoked by logout stays usable here until it expires (at most 15 min); see
 * docs/notes/api-idempotency.md. Calls that spend coins are re-checked by rewards with the same token.
 */
@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {

    @Bean
    UserTokenKeys userTokenKeys(AuthProperties props) {
        return UserTokenKeys.load(props);
    }

    @Bean
    ServiceTokenKeys serviceTokenKeys(AuthProperties props) {
        return ServiceTokenKeys.load(props);
    }

    @Bean
    JwtDecoder userJwtDecoder(UserTokenKeys keys, Clock clock, AuthProperties props) {
        return JwtSupport.decoder(keys.publicKey(), clock, props.issuer(), props.audience());
    }

    @Configuration
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class FilterChain {

        @Bean
        SecurityFilterChain apiChain(HttpSecurity http, JwtDecoder userJwtDecoder, ObjectMapper mapper) throws Exception {
            ProblemAuthHandlers problems = new ProblemAuthHandlers(mapper);
            http.authorizeHttpRequests(a -> a
                            .requestMatchers(HttpMethod.GET, "/api/flights/search").permitAll()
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
