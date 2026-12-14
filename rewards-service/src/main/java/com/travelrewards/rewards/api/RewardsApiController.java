package com.travelrewards.rewards.api;

import com.travelrewards.commons.security.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The signed-in user's own rewards data. Every query is keyed by the token's subject, never by an
 * id from the request, so there is no other user's id to try (no IDOR surface on these routes).
 */
@RestController
@Tag(name = "Wallet", description = "The caller's coins, lots, statement and card transactions")
@SecurityRequirement(name = "user-jwt")
public class RewardsApiController {

    static final Duration EXPIRING_SOON = Duration.ofDays(30);

    public record WalletView(UUID userId, long available, long reserved, long total,
                             long expiringSoonCoins, Instant expiringSoonBefore, Instant asOf) {}

    public record LotView(UUID lotId, long original, long remaining, Instant earnedAt, Instant expiresAt, boolean expired) {}

    public record StatementEntry(long entryId, UUID journalId, String type, String reference,
                                 long coinsDelta, Instant postedAt) {}

    public record TransactionView(UUID transactionId, String externalTxnId, String merchantName, String mcc,
                                  String category, long amountPaise, String currency, String status,
                                  Instant authorizedAt, Instant clearedAt, long coinsEarned) {}

    private final RewardsReadRepository reads;
    private final Clock clock;

    public RewardsApiController(RewardsReadRepository reads, Clock clock) {
        this.reads = reads;
        this.clock = clock;
    }

    @GetMapping("/api/wallet")
    @Operation(summary = "Coin balance", description = "available = spendable now; reserved = held for pending bookings. "
            + "expiring_soon_coins = coins in lots that expire within 30 days.")
    public WalletView wallet() {
        UUID userId = CurrentUser.id();
        Instant now = clock.instant();
        Instant soon = now.plus(EXPIRING_SOON);
        RewardsReadRepository.WalletRow w = reads.wallet(userId);
        return new WalletView(userId, w.available(), w.reserved(), w.available() + w.reserved(),
                reads.expiringBetween(userId, now, soon), soon, now);
    }

    @GetMapping("/api/wallet/lots")
    @Operation(summary = "Coin lots in FEFO order", description = "Earliest expiry first: the order a redemption spends them.")
    public List<LotView> lots(
            @Parameter(description = "Also list fully spent or expired lots")
            @RequestParam(name = "include_empty", defaultValue = "false") boolean includeEmpty,
            @RequestParam(name = "limit", defaultValue = "100") @Min(1) @Max(500) int limit) {
        Instant now = clock.instant();
        return reads.lots(CurrentUser.id(), includeEmpty, limit).stream()
                .map(l -> new LotView(l.lotId(), l.original(), l.remaining(), l.earnedAt(), l.expiresAt(),
                        !now.isBefore(l.expiresAt())))
                .toList();
    }

    @GetMapping("/api/ledger/statement")
    @Operation(summary = "Ledger statement, newest first",
            description = "Every posting to the caller's coin account. coins_delta is + for coins in (EARN), "
                    + "- for coins out (REDEEM, EXPIRE, CLAWBACK). Cursor-paginated: pass next_cursor back as cursor.")
    public Page<StatementEntry> statement(
            @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        Long before = cursor == null ? null : Cursor.entryId(cursor);
        List<RewardsReadRepository.EntryRow> rows = reads.statement(CurrentUser.id(), before, limit + 1);
        boolean more = rows.size() > limit;
        List<StatementEntry> items = rows.stream().limit(limit)
                .map(e -> new StatementEntry(e.entryId(), e.journalId(), e.type(), e.reference(),
                        "CREDIT".equals(e.direction()) ? e.amount() : -e.amount(), e.postedAt()))
                .toList();
        return new Page<>(items, more ? Cursor.ofEntry(items.getLast().entryId()) : null);
    }

    @GetMapping("/api/transactions")
    @Operation(summary = "Card transactions, newest first",
            description = "Simulated card spend with the coins it earned. Cursor-paginated.")
    public Page<TransactionView> transactions(
            @RequestParam(name = "cursor", required = false) String cursor,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit) {
        Cursor.TxnKey after = cursor == null ? null : Cursor.transaction(cursor);
        List<RewardsReadRepository.TxnRow> rows = reads.transactions(CurrentUser.id(), after, limit + 1);
        boolean more = rows.size() > limit;
        List<TransactionView> items = rows.stream().limit(limit)
                .map(t -> new TransactionView(t.transactionId(), t.externalTxnId(), t.merchantName(), t.mcc(),
                        t.category(), t.amountPaise(), t.currency(), t.status(), t.authorizedAt(), t.clearedAt(),
                        t.coinsEarned()))
                .toList();
        TransactionView last = more ? items.getLast() : null;
        return new Page<>(items, last == null ? null : Cursor.ofTransaction(last.authorizedAt(), last.transactionId()));
    }
}
