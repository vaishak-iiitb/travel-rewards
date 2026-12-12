package com.travelrewards.commons.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Puts the authenticated principal's id into the MDC as {@code userId} (ADR-24), so every log line of
 * a request says whose it was. For a user token that is the user's UUID (the JWT {@code sub}); for a
 * service token, the calling service's name. Never an email, name or anything else personal.
 *
 * <p>Runs right after Spring Security's filter chain (registered at order -100 by Spring Boot), once
 * the token has been validated; in a service without Spring Security it finds no authentication and
 * does nothing.
 */
@Component
@Order(UserIdMdcFilter.ORDER)
public class UserIdMdcFilter extends OncePerRequestFilter {

    /** Spring Boot's SecurityProperties.DEFAULT_FILTER_ORDER (-100) + 1; commons does not depend on Boot. */
    public static final int ORDER = -99;
    public static final String MDC_KEY = "userId";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean set = auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken);
        if (set) {
            MDC.put(MDC_KEY, auth.getName());
        }
        try {
            chain.doFilter(request, response);
        } finally {
            if (set) {
                MDC.remove(MDC_KEY);
            }
        }
    }
}
