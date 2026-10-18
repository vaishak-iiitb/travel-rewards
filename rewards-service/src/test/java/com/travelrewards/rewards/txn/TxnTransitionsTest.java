package com.travelrewards.rewards.txn;

import static com.travelrewards.rewards.txn.TransitionResult.APPLIED;
import static com.travelrewards.rewards.txn.TransitionResult.DUPLICATE;
import static com.travelrewards.rewards.txn.TransitionResult.ILLEGAL;
import static com.travelrewards.rewards.txn.TransitionResult.OUT_OF_ORDER;
import static com.travelrewards.rewards.txn.TxnEventType.AUTHORIZED;
import static com.travelrewards.rewards.txn.TxnEventType.CLEARED;
import static com.travelrewards.rewards.txn.TxnEventType.REFUNDED;
import static com.travelrewards.rewards.txn.TxnEventType.REVERSED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.travelrewards.events.cardtxn.CardTransactionEventTypes;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Pure tests. The expected values below are typed out by hand from the S9
 * spec table - they are NOT computed by calling TxnTransitions, so the test
 * and the implementation cannot agree on a shared mistake (the S7 lesson).
 */
class TxnTransitionsTest {

    private static Arguments cell(TxnStatus current, TxnEventType event, TransitionResult result, TxnStatus next) {
        return Arguments.of(current, event, result, next);
    }

    static Stream<Arguments> matrix() {
        return Stream.of(
                // (no row)
                cell(null, AUTHORIZED, APPLIED, TxnStatus.AUTHORIZED),
                cell(null, CLEARED, OUT_OF_ORDER, null),
                cell(null, REVERSED, OUT_OF_ORDER, null),
                cell(null, REFUNDED, OUT_OF_ORDER, null),
                // AUTHORIZED
                cell(TxnStatus.AUTHORIZED, AUTHORIZED, DUPLICATE, TxnStatus.AUTHORIZED),
                cell(TxnStatus.AUTHORIZED, CLEARED, APPLIED, TxnStatus.CLEARED),
                cell(TxnStatus.AUTHORIZED, REVERSED, APPLIED, TxnStatus.REVERSED),
                cell(TxnStatus.AUTHORIZED, REFUNDED, OUT_OF_ORDER, TxnStatus.AUTHORIZED),
                // CLEARED
                cell(TxnStatus.CLEARED, AUTHORIZED, DUPLICATE, TxnStatus.CLEARED),
                cell(TxnStatus.CLEARED, CLEARED, DUPLICATE, TxnStatus.CLEARED),
                cell(TxnStatus.CLEARED, REVERSED, ILLEGAL, TxnStatus.CLEARED),
                cell(TxnStatus.CLEARED, REFUNDED, APPLIED, TxnStatus.REFUNDED),
                // REVERSED
                cell(TxnStatus.REVERSED, AUTHORIZED, DUPLICATE, TxnStatus.REVERSED),
                cell(TxnStatus.REVERSED, CLEARED, ILLEGAL, TxnStatus.REVERSED),
                cell(TxnStatus.REVERSED, REVERSED, DUPLICATE, TxnStatus.REVERSED),
                cell(TxnStatus.REVERSED, REFUNDED, ILLEGAL, TxnStatus.REVERSED),
                // REFUNDED
                cell(TxnStatus.REFUNDED, AUTHORIZED, DUPLICATE, TxnStatus.REFUNDED),
                cell(TxnStatus.REFUNDED, CLEARED, DUPLICATE, TxnStatus.REFUNDED),
                cell(TxnStatus.REFUNDED, REVERSED, ILLEGAL, TxnStatus.REFUNDED),
                cell(TxnStatus.REFUNDED, REFUNDED, DUPLICATE, TxnStatus.REFUNDED),
                // DECLINED: everything illegal
                cell(TxnStatus.DECLINED, AUTHORIZED, ILLEGAL, TxnStatus.DECLINED),
                cell(TxnStatus.DECLINED, CLEARED, ILLEGAL, TxnStatus.DECLINED),
                cell(TxnStatus.DECLINED, REVERSED, ILLEGAL, TxnStatus.DECLINED),
                cell(TxnStatus.DECLINED, REFUNDED, ILLEGAL, TxnStatus.DECLINED));
    }

    @ParameterizedTest(name = "[{index}] {0} + {1} -> {2} (next {3})")
    @MethodSource("matrix")
    void everyCellOfTheTransitionTable(TxnStatus current, TxnEventType event, TransitionResult result, TxnStatus next) {
        TxnTransitions.Decision decision = TxnTransitions.decide(current, event);

        assertThat(decision.result()).isEqualTo(result);
        assertThat(decision.next()).isEqualTo(next);
    }

    @Test
    void theMatrixCoversEverySixByFourCell() {
        assertThat(matrix().count()).isEqualTo(24);
    }

    @Test
    void decideIsDefinedForEveryStateAndEventAndNonAppliedKeepsTheCurrentState() {
        List<TxnStatus> rows = new ArrayList<>();
        rows.add(null);
        rows.addAll(List.of(TxnStatus.values()));

        for (TxnStatus current : rows) {
            for (TxnEventType event : TxnEventType.values()) {
                TxnTransitions.Decision d = TxnTransitions.decide(current, event);
                assertThat(d.result()).as("%s + %s", current, event).isNotNull();
                if (d.result() == APPLIED) {
                    assertThat(d.next()).as("%s + %s", current, event).isNotNull().isNotEqualTo(current);
                } else {
                    assertThat(d.next()).as("%s + %s", current, event).isEqualTo(current);
                }
            }
        }
    }

    @Test
    void fromWireNameMapsAllFourLifecycleEvents() {
        assertThat(TxnEventType.fromWireName(CardTransactionEventTypes.AUTHORIZED)).isEqualTo(AUTHORIZED);
        assertThat(TxnEventType.fromWireName(CardTransactionEventTypes.CLEARED)).isEqualTo(CLEARED);
        assertThat(TxnEventType.fromWireName(CardTransactionEventTypes.REVERSED)).isEqualTo(REVERSED);
        assertThat(TxnEventType.fromWireName(CardTransactionEventTypes.REFUNDED)).isEqualTo(REFUNDED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"card.transaction.bogus", "CLEARED", "", "rewards.coins.credited"})
    void fromWireNameRejectsUnknownTypes(String wireName) {
        assertThatThrownBy(() -> TxnEventType.fromWireName(wireName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown card transaction event type");
    }

    @Test
    void fromWireNameRejectsNull() {
        assertThatThrownBy(() -> TxnEventType.fromWireName(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
