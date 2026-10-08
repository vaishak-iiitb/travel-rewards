package com.travelrewards.spend;

import com.travelrewards.events.cardtxn.CardTransactionPayload;
import java.util.UUID;

/** One event in a generated sequence, not yet wrapped in an envelope or sent anywhere - {@link SpendEventSequenceGenerator}'s pure output. */
public record GeneratedEvent(UUID eventId, String eventType, UUID cardId, CardTransactionPayload payload) {}
