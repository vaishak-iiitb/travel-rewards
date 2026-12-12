package com.travelrewards.commons.error;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Every exception class maps to the documented status with a ProblemDetail body (no accidental 500s). */
class GlobalExceptionHandlerTest {

    record Body(@NotBlank @Email String email) {}

    @RestController
    static class Probe {
        @GetMapping("/unauthorized") void unauthorized() { throw new UnauthorizedException("BAD_TOKEN", "nope"); }
        @GetMapping("/missing") void missing() { throw NotFoundException.of("wallet", "x"); }
        @GetMapping("/conflict") void conflict() { throw new ConflictException("CLASH", "clash"); }
        @GetMapping("/invalid") void invalid() { throw new ValidationException("BAD", "bad"); }
        @GetMapping("/boom") void boom() { throw new IllegalStateException("secret internals"); }
        @PostMapping("/body") void body(@Valid @RequestBody Body body) { }
    }

    final MockMvc mvc;

    GlobalExceptionHandlerTest() {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders.standaloneSetup(new Probe()).setControllerAdvice(new GlobalExceptionHandler())
                .setValidator(validator).build();
    }

    @Test
    void domainExceptionsMapToTheirStatuses() throws Exception {
        mvc.perform(get("/unauthorized")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error_code").value("BAD_TOKEN"));
        mvc.perform(get("/missing")).andExpect(status().isNotFound());
        mvc.perform(get("/conflict")).andExpect(status().isConflict()).andExpect(jsonPath("$.error_code").value("CLASH"));
        mvc.perform(get("/invalid")).andExpect(status().isUnprocessableEntity());
    }

    @Test
    void unexpectedExceptionsAre500WithoutLeakingInternals() throws Exception {
        mvc.perform(get("/boom")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."))
                .andExpect(jsonPath("$.error_code").value("INTERNAL_ERROR"));
    }

    @Test
    void beanValidationFailuresAre422WithFieldMessages() throws Exception {
        mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"not-an-email\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.email").exists());
    }

    @Test
    void malformedJsonIs400NotA500() throws Exception {
        mvc.perform(post("/body").contentType(MediaType.APPLICATION_JSON).content("{oops"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void wrongMethodIs405NotA500() throws Exception {
        mvc.perform(post("/missing")).andExpect(status().isMethodNotAllowed());
    }
}
