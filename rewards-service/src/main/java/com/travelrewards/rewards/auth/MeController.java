package com.travelrewards.rewards.auth;

import com.travelrewards.commons.error.NotFoundException;
import com.travelrewards.commons.security.CurrentUser;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * The caller's own profile. {@code /api/users/{id}} exists to show the
 * owner-only rule on an id-addressed resource: another user's id gives 404,
 * not 403, so the API does not confirm which ids exist (no IDOR, no enumeration).
 */
@RestController
public class MeController {

    public record Profile(UUID userId, String email, String status) {}

    private final UserRepository users;

    public MeController(UserRepository users) {
        this.users = users;
    }

    @GetMapping("/api/me")
    public Profile me() {
        return profile(CurrentUser.id());
    }

    @GetMapping("/api/users/{id}")
    public Profile user(@PathVariable UUID id) {
        if (!id.equals(CurrentUser.id())) {
            throw NotFoundException.of("user", id);
        }
        return profile(id);
    }

    private Profile profile(UUID id) {
        return users.findById(id).map(u -> new Profile(u.id(), u.email(), u.status()))
                .orElseThrow(() -> NotFoundException.of("user", id));
    }
}
