package com.travelrewards.rewards.ledger;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Pure unit tests - no database needed, proving assertBalanced() fails fast before any SQL runs. */
class JournalTest {

    private final UUID accountA = UUID.randomUUID();
    private final UUID accountB = UUID.randomUUID();

    @Test
    void balancedTwoEntryJournalPasses() {
        Journal journal = new Journal("EARN", "txn-1", List.of(
                Entry.debit(accountA, 100),
                Entry.credit(accountB, 100)));

        assertThatCode(journal::assertBalanced).doesNotThrowAnyException();
    }

    @Test
    void unbalancedJournalThrows() {
        Journal journal = new Journal("EARN", "txn-2", List.of(
                Entry.debit(accountA, 100),
                Entry.credit(accountB, 99)));

        assertThatThrownBy(journal::assertBalanced)
                .isInstanceOf(UnbalancedJournalException.class)
                .hasMessageContaining("100")
                .hasMessageContaining("99");
    }

    @Test
    void multiEntryJournalBalancesAcrossManyLines() {
        // one debit split across two credits - still balances as long as totals match.
        Journal journal = new Journal("EARN", "txn-3", List.of(
                Entry.debit(accountA, 150),
                Entry.credit(accountB, 100),
                Entry.credit(accountB, 50)));

        assertThatCode(journal::assertBalanced).doesNotThrowAnyException();
    }

    @Test
    void journalRequiresAtLeastTwoEntries() {
        assertThatThrownBy(() -> new Journal("EARN", "txn-4", List.of(Entry.debit(accountA, 100))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void entryRejectsZeroOrNegativeAmount() {
        assertThatThrownBy(() -> Entry.debit(accountA, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Entry.credit(accountA, -5)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void errorCodeIsStableForCallersThatSwitchOnIt() {
        Journal journal = new Journal("EARN", "txn-5", List.of(
                Entry.debit(accountA, 10),
                Entry.credit(accountB, 5)));

        try {
            journal.assertBalanced();
        } catch (UnbalancedJournalException e) {
            org.assertj.core.api.Assertions.assertThat(e.errorCode()).isEqualTo("LEDGER_UNBALANCED_JOURNAL");
        }
    }
}
