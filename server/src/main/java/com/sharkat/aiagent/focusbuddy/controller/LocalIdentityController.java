package com.sharkat.aiagent.focusbuddy.controller;

import com.sharkat.aiagent.focusbuddy.identity.CurrentUserProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Development-only identity check; this endpoint does not authenticate real users. */
@RestController
@Profile("focusbuddy-dev & !prod")
@RequestMapping("/focusbuddy/me")
public class LocalIdentityController {
    private final CurrentUserProvider currentUser;

    public LocalIdentityController(CurrentUserProvider currentUser) {
        this.currentUser = currentUser;
    }

    @GetMapping
    public LocalIdentityResponse me() {
        try {
            var user = currentUser.currentUser();
            return new LocalIdentityResponse(user.id(), user.displayName(), "LOCAL_DEVELOPMENT");
        } catch (DataAccessException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Development identity storage is unavailable", failure);
        }
    }

    public record LocalIdentityResponse(long id, String displayName, String identityMode) { }
}
