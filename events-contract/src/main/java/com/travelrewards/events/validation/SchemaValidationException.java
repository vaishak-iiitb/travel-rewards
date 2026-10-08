package com.travelrewards.events.validation;

import java.util.List;

/** Thrown by {@link EventSchemaValidator} with every violation found, not just the first - makes a bad sample's test assertion (and a real producer's bug report) easier to read. */
public class SchemaValidationException extends RuntimeException {
    private final List<String> violations;

    public SchemaValidationException(List<String> violations) {
        super("Schema validation failed: " + String.join("; ", violations));
        this.violations = List.copyOf(violations);
    }

    public List<String> violations() {
        return violations;
    }
}
