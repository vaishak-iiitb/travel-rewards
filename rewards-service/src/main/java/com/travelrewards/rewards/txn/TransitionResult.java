package com.travelrewards.rewards.txn;

/**
 * What the state machine decided about an incoming event. The Kafka consumer
 * (S10) maps these directly to an action:
 * <ul>
 *   <li>APPLIED, DUPLICATE - acknowledge (nothing more to do)</li>
 *   <li>OUT_OF_ORDER - send to a retry topic; the prerequisite event may still arrive</li>
 *   <li>ILLEGAL - send to the DLQ; retrying can never help</li>
 * </ul>
 */
public enum TransitionResult {
    APPLIED, DUPLICATE, OUT_OF_ORDER, ILLEGAL
}
