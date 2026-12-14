package com.travelrewards.rewards.messaging;

/** Why a record was not acknowledged as done, and whether it is worth retrying (ADR-14 error ladder). */
public enum FailureKind {
    /** The event arrived before the one it depends on (e.g. CLEARED before AUTHORIZED). Retry later. */
    OUT_OF_ORDER(true),
    /** In-process retries were exhausted on an unexpected exception (DB down, deadlock storm). Retry later. */
    TRANSIENT(true),
    /** The state machine says this event can never apply (e.g. CLEARED after REVERSED). */
    ILLEGAL_TRANSITION(false),
    /** Unparseable JSON, schema violation or unknown event type. Retrying cannot help. */
    POISON(false);

    private final boolean retryable;

    FailureKind(boolean retryable) {
        this.retryable = retryable;
    }

    public boolean retryable() {
        return retryable;
    }
}
