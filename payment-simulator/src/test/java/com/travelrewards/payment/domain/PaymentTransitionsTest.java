package com.travelrewards.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.travelrewards.payment.domain.PaymentTransitions.Kind;
import com.travelrewards.payment.domain.PaymentTransitions.Operation;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Every (status, operation) pair, so a new status or operation cannot slip in unreviewed. */
class PaymentTransitionsTest {

    static Stream<Arguments> table() {
        return Stream.of(
                Arguments.of(PaymentStatus.AUTHORIZED, Operation.CAPTURE, Kind.APPLY, PaymentStatus.CAPTURED),
                Arguments.of(PaymentStatus.CAPTURED, Operation.CAPTURE, Kind.NOOP, PaymentStatus.CAPTURED),
                Arguments.of(PaymentStatus.VOIDED, Operation.CAPTURE, Kind.ILLEGAL, PaymentStatus.VOIDED),
                Arguments.of(PaymentStatus.REFUNDED, Operation.CAPTURE, Kind.ILLEGAL, PaymentStatus.REFUNDED),
                Arguments.of(PaymentStatus.DECLINED, Operation.CAPTURE, Kind.ILLEGAL, PaymentStatus.DECLINED),

                Arguments.of(PaymentStatus.AUTHORIZED, Operation.VOID, Kind.APPLY, PaymentStatus.VOIDED),
                Arguments.of(PaymentStatus.VOIDED, Operation.VOID, Kind.NOOP, PaymentStatus.VOIDED),
                Arguments.of(PaymentStatus.DECLINED, Operation.VOID, Kind.NOOP, PaymentStatus.DECLINED),
                Arguments.of(PaymentStatus.CAPTURED, Operation.VOID, Kind.ILLEGAL, PaymentStatus.CAPTURED),
                Arguments.of(PaymentStatus.REFUNDED, Operation.VOID, Kind.ILLEGAL, PaymentStatus.REFUNDED),

                Arguments.of(PaymentStatus.CAPTURED, Operation.REFUND, Kind.APPLY, PaymentStatus.REFUNDED),
                Arguments.of(PaymentStatus.REFUNDED, Operation.REFUND, Kind.NOOP, PaymentStatus.REFUNDED),
                Arguments.of(PaymentStatus.AUTHORIZED, Operation.REFUND, Kind.ILLEGAL, PaymentStatus.AUTHORIZED),
                Arguments.of(PaymentStatus.VOIDED, Operation.REFUND, Kind.ILLEGAL, PaymentStatus.VOIDED),
                Arguments.of(PaymentStatus.DECLINED, Operation.REFUND, Kind.ILLEGAL, PaymentStatus.DECLINED));
    }

    @ParameterizedTest(name = "{0} + {1} -> {2} {3}")
    @MethodSource("table")
    void decides(PaymentStatus from, Operation op, Kind kind, PaymentStatus next) {
        var d = PaymentTransitions.decide(from, op);
        assertThat(d.kind()).isEqualTo(kind);
        assertThat(d.next()).isEqualTo(next);
    }

    @org.junit.jupiter.api.Test
    void theTableCoversEveryPair() {
        assertThat(table().count()).isEqualTo((long) PaymentStatus.values().length * Operation.values().length);
    }

    @org.junit.jupiter.api.Test
    void declineTokensCarryTheirCodeAndChaosDeclinesAreGeneric() {
        assertThat(PaymentService.declineCode("tok_decline_insufficient_funds", false)).isEqualTo("insufficient_funds");
        assertThat(PaymentService.declineCode("tok_visa", true)).isEqualTo("generic_decline");
        assertThat(PaymentService.declineCode("tok_visa", false)).isNull();
        assertThat(PaymentService.declineCode("tok_decline_", false)).isNull();
    }
}
