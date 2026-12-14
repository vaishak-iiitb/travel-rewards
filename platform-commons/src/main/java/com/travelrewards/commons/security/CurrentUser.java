package com.travelrewards.commons.security;

import com.travelrewards.commons.error.UnauthorizedException;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * The authenticated end user's id, taken from the access token's {@code sub}.
 * Controllers take the user id from here, never from a path or body
 * parameter. That is what makes "owner-only" access the default, and IDOR
 * structurally hard.
 */
public final class CurrentUser {

    private CurrentUser() {}

    public static UUID id() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            throw new UnauthorizedException("UNAUTHENTICATED", "Authentication required");
        }
        try {
            return UUID.fromString(jwt.getSubject());
        } catch (IllegalArgumentException e) {
            throw new UnauthorizedException("UNAUTHENTICATED", "Token subject is not a user");
        }
    }
}
