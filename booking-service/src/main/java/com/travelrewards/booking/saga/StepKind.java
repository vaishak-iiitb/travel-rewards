package com.travelrewards.booking.saga;

/**
 * ADR-15's step taxonomy. COMPENSABLE: can be undone, and is undone if a later step before the pivot
 * fails. PIVOT: the point of no return; once it succeeds the saga only goes forward. RETRIABLE:
 * after the pivot; retried until it succeeds, never compensated.
 */
public enum StepKind { COMPENSABLE, PIVOT, RETRIABLE }
