package com.travelrewards.booking.saga;

/**
 * ADR-15's step taxonomy. COMPENSABLE: can be undone, and is undone if a later step before the pivot
 * fails. PIVOT: the point of no return; once it succeeds the saga only goes forward. RETRIABLE:
 * after the pivot; retried until it succeeds, never compensated. CANCEL (S27): runs only when a
 * CONFIRMED booking is cancelled; retried until it succeeds (a cancellation, once accepted, is never
 * walked back).
 */
public enum StepKind { COMPENSABLE, PIVOT, RETRIABLE, CANCEL }
