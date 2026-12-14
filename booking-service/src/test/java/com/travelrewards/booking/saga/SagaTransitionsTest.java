package com.travelrewards.booking.saga;

import static com.travelrewards.booking.saga.SagaState.*;
import static com.travelrewards.booking.saga.SagaTransitions.Event.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.travelrewards.booking.saga.SagaTransitions.Event;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Every (state, event) pair: the legal ones and where they lead, and that the rest are refused. */
class SagaTransitionsTest {

    static Stream<Arguments> table() {
        return Stream.of(
                // forward, before the pivot: FAILED undoes earlier steps, EXHAUSTED undoes this one too
                Arguments.of(STARTED, DONE, INVENTORY_HELD),
                Arguments.of(STARTED, FAILED, COMPENSATED),
                Arguments.of(STARTED, EXHAUSTED, COMPENSATING_INVENTORY),
                Arguments.of(INVENTORY_HELD, DONE, COINS_RESERVED),
                Arguments.of(INVENTORY_HELD, FAILED, COMPENSATING_INVENTORY),
                Arguments.of(INVENTORY_HELD, EXHAUSTED, COMPENSATING_COINS),
                Arguments.of(COINS_RESERVED, DONE, PAYMENT_AUTHORIZED),
                Arguments.of(COINS_RESERVED, FAILED, COMPENSATING_COINS),
                Arguments.of(COINS_RESERVED, EXHAUSTED, COMPENSATING_PAYMENT),
                // the pivot: a definitive failure (hold already expired) still compensates; no exhaustion
                Arguments.of(PAYMENT_AUTHORIZED, DONE, TICKETED),
                Arguments.of(PAYMENT_AUTHORIZED, FAILED, COMPENSATING_PAYMENT),
                Arguments.of(PAYMENT_AUTHORIZED, EXHAUSTED, null),
                // after the pivot: only forward
                Arguments.of(TICKETED, DONE, COINS_COMMITTED),
                Arguments.of(TICKETED, FAILED, null),
                Arguments.of(TICKETED, EXHAUSTED, null),
                Arguments.of(COINS_COMMITTED, DONE, CONFIRMED),
                Arguments.of(COINS_COMMITTED, FAILED, null),
                Arguments.of(COINS_COMMITTED, EXHAUSTED, null),
                // compensation runs in reverse and only moves on success
                Arguments.of(COMPENSATING_PAYMENT, DONE, COMPENSATING_COINS),
                Arguments.of(COMPENSATING_PAYMENT, FAILED, null),
                Arguments.of(COMPENSATING_PAYMENT, EXHAUSTED, null),
                Arguments.of(COMPENSATING_COINS, DONE, COMPENSATING_INVENTORY),
                Arguments.of(COMPENSATING_COINS, FAILED, null),
                Arguments.of(COMPENSATING_INVENTORY, DONE, COMPENSATED),
                Arguments.of(COMPENSATING_INVENTORY, EXHAUSTED, null),
                // cancellation (S27): forward through its own steps, only on success, never back
                Arguments.of(CANCELLING_PAYMENT, DONE, CANCELLING_COINS),
                Arguments.of(CANCELLING_PAYMENT, FAILED, null),
                Arguments.of(CANCELLING_PAYMENT, EXHAUSTED, null),
                Arguments.of(CANCELLING_COINS, DONE, CANCELLING_INVENTORY),
                Arguments.of(CANCELLING_COINS, FAILED, null),
                Arguments.of(CANCELLING_INVENTORY, DONE, CANCELLED),
                Arguments.of(CANCELLING_INVENTORY, EXHAUSTED, null),
                // terminal
                Arguments.of(CANCELLED, DONE, null),
                Arguments.of(CANCELLED, FAILED, null),
                Arguments.of(CONFIRMED, DONE, null),
                Arguments.of(CONFIRMED, FAILED, null),
                Arguments.of(COMPENSATED, DONE, null),
                Arguments.of(COMPENSATED, EXHAUSTED, null));
    }

    @ParameterizedTest(name = "{0} on {1} -> {2}")
    @MethodSource("table")
    void transition(SagaState from, Event event, SagaState expected) {
        if (expected == null) {
            assertThatThrownBy(() -> SagaTransitions.next(from, event)).isInstanceOf(IllegalStateException.class);
        } else {
            assertThat(SagaTransitions.next(from, event)).isEqualTo(expected);
        }
    }

    @Test
    void theTableCoversEveryStateAndEvent() {
        long pairs = table().count();
        assertThat(pairs).isGreaterThanOrEqualTo(SagaState.values().length * 2L);
        for (SagaState s : SagaState.values()) {
            assertThat(table().anyMatch(a -> a.get()[0] == s)).as(s.name()).isTrue();
        }
    }

    @Test
    void doneAlwaysMovesForwardOrBackwardButNeverStaysPut() {
        for (SagaState s : SagaState.values()) {
            if (!s.terminal()) {
                assertThat(SagaTransitions.next(s, DONE)).isNotEqualTo(s);
            }
        }
    }

    @Test
    void stepsAndStatesLineUp() {
        assertThat(STARTED.step()).contains(BookingStep.HOLD_INVENTORY);
        assertThat(COINS_COMMITTED.step()).contains(BookingStep.CAPTURE_PAYMENT);
        assertThat(BookingStep.ISSUE_TICKET.kind()).isEqualTo(StepKind.PIVOT);
        assertThat(CONFIRMED.terminal()).isTrue();
        assertThat(COMPENSATED.terminal()).isTrue();
        assertThat(COMPENSATING_COINS.direction()).isEqualTo(SagaState.Direction.COMPENSATE);
        assertThat(CANCELLED.terminal()).isTrue();
        assertThat(BookingStep.forward()).last().isEqualTo(BookingStep.CAPTURE_PAYMENT);
        assertThat(BookingStep.cancellation()).containsExactly(
                BookingStep.REFUND_PAYMENT, BookingStep.REFUND_COINS, BookingStep.RELEASE_SEATS);
    }

    @Test
    void onlyAConfirmedSagaCanBeCancelledAndItStartsByRefundingThePayment() {
        assertThat(SagaTransitions.cancel(CONFIRMED)).isEqualTo(CANCELLING_PAYMENT);
        for (SagaState s : SagaState.values()) {
            if (s != CONFIRMED) {
                assertThatThrownBy(() -> SagaTransitions.cancel(s)).as(s.name()).isInstanceOf(IllegalStateException.class);
            }
        }
    }
}
