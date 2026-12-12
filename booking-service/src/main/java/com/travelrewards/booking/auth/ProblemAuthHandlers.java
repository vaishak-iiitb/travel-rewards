package com.travelrewards.booking.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.oauth2.server.resource.web.access.BearerTokenAccessDeniedHandler;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * (Copy of rewards-service's class; each service owns its web layer.)
 * 401 and 403 from the security filters in the same RFC 7807 shape as every other error
 * (status, title, detail, error_code). The Bearer handlers still run first, so the
 * WWW-Authenticate header (RFC 6750) is set as usual. The detail is generic on purpose: why a
 * token was rejected (bad signature, expired, wrong audience) helps an attacker more than a client.
 */
public final class ProblemAuthHandlers {

    private final ObjectMapper mapper;
    private final BearerTokenAuthenticationEntryPoint bearerEntryPoint = new BearerTokenAuthenticationEntryPoint();
    private final BearerTokenAccessDeniedHandler bearerDenied = new BearerTokenAccessDeniedHandler();

    public ProblemAuthHandlers(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public AuthenticationEntryPoint entryPoint() {
        return (HttpServletRequest request, HttpServletResponse response, AuthenticationException ex) -> {
            bearerEntryPoint.commence(request, response, ex);
            write(response, 401, "Unauthorized", "Missing, invalid or expired access token", "UNAUTHENTICATED");
        };
    }

    public AccessDeniedHandler accessDenied() {
        return (HttpServletRequest request, HttpServletResponse response, AccessDeniedException ex) -> {
            bearerDenied.handle(request, response, ex);
            write(response, 403, "Forbidden", "The token does not grant access to this resource", "FORBIDDEN");
        };
    }

    private void write(HttpServletResponse response, int status, String title, String detail, String code) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "about:blank");
        body.put("title", title);
        body.put("status", status);
        body.put("detail", detail);
        body.put("error_code", code);
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(response.getOutputStream(), body);
    }
}
