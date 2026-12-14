package com.travelrewards.rewards.auth;

import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Service-auth probe: booking-service (or an operator with a service token) can check its token is accepted. */
@RestController
public class InternalPingController {

    @GetMapping("/internal/ping")
    public Map<String, String> ping(@AuthenticationPrincipal Jwt jwt) {
        return Map.of("caller", jwt.getSubject(), "scope", String.valueOf(jwt.getClaimAsString("scope")));
    }
}
