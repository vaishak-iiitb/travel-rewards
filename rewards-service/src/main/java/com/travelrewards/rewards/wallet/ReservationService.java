package com.travelrewards.rewards.wallet;

import com.travelrewards.commons.error.ConflictException;
import com.travelrewards.commons.error.InsufficientBalanceException;
import com.travelrewards.commons.error.NotFoundException;
import com.travelrewards.commons.id.Ids;
import com.travelrewards.rewards.ledger.AccountType;
import com.travelrewards.rewards.ledger.Entry;
import com.travelrewards.rewards.ledger.Journal;
import com.travelrewards.rewards.ledger.LedgerAccount;
import com.travelrewards.rewards.ledger.LedgerAccountRepository;
import com.travelrewards.rewards.ledger.LedgerService;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * TCC-style (Try-Confirm-Cancel) coin reservations (ADR-15), the mechanism
 * the booking saga (S19-22) uses: reserve coins while payment is attempted,
 * commit them once the booking succeeds, release them if any earlier saga
 * step fails.
 *
 * <p>Lock order matches {@link WalletService} and docs/notes/wallet-and-lots.md:
 * ledger account lookups first (never lock an existing row), the wallet row
 * lock second, then (for reserve/clawback only) the coin_lot rows, locked in
 * FEFO order. commit/release also take the wallet lock first, for the same
 * reason WalletService's credit does - one consistent order across every
 * operation on a user's wallet rules out deadlocks between any two of them.
 */
public class ReservationService {

    public static final String REDEEMED_ACCOUNT_CODE = "SYS:REDEEMED";
    public static final String CLAWBACK_ACCOUNT_CODE = "SYS:CLAWBACK";

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

    private final WalletRepository walletRepository;
    private final CoinLotRepository coinLotRepository;
    private final CoinReservationRepository reservationRepository;
    private final CoinLotAllocationRepository allocationRepository;
    private final LedgerService ledgerService;
    private final LedgerAccountRepository ledgerAccountRepository;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public ReservationService(
            WalletRepository walletRepository,
            CoinLotRepository coinLotRepository,
            CoinReservationRepository reservationRepository,
            CoinLotAllocationRepository allocationRepository,
            LedgerService ledgerService,
            LedgerAccountRepository ledgerAccountRepository,
            Clock clock,
            DataSource dataSource) {
        this.walletRepository = walletRepository;
        this.coinLotRepository = coinLotRepository;
        this.reservationRepository = reservationRepository;
        this.allocationRepository = allocationRepository;
        this.ledgerService = ledgerService;
        this.ledgerAccountRepository = ledgerAccountRepository;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    /**
     * Reserves {@code amount} coins for {@code userId}, keyed idempotently by
     * {@code bookingRef}. Throws {@link InsufficientBalanceException} if the
     * wallet does not have enough available coins. FEFO-allocates across
     * lots and records each allocation so {@link #release} can restore them
     * exactly.
     */
    public CoinReservation reserve(UUID userId, long amount, String bookingRef, Instant expiresAt) {
        if (amount <= 0) {
            throw new IllegalArgumentException("reservation amount must be > 0, got: " + amount);
        }

        return transactionTemplate.execute(status -> {
            reservationRepository.lockBookingRef(bookingRef);
            if (reservationRepository.isReleasedRef(bookingRef)) {
                throw new ConflictException("BOOKING_REF_RELEASED",
                        "booking_ref " + bookingRef + " was released before any reservation existed; it cannot be reserved now");
            }
            Optional<UUID> existing = reservationRepository.tryInsert(Ids.newId(clock), userId, bookingRef, amount, expiresAt);
            if (existing.isEmpty()) {
                // Already reserved under this bookingRef - idempotent no-op, return the existing reservation as-is.
                return reservationRepository.findByBookingRef(bookingRef);
            }
            UUID reservationId = existing.get();

            Wallet wallet = walletRepository.lockForUpdate(userId);
            if (wallet.available() < amount) {
                throw new InsufficientBalanceException(
                        "Cannot reserve %d coins for user %s: only %d available".formatted(amount, userId, wallet.available()));
            }

            consumeFromLotsFefo(userId, amount, clock.instant(), (lotId, taken) -> {
                allocationRepository.insert(reservationId, lotId, taken);
            });

            walletRepository.moveAvailableToReserved(userId, amount);

            return reservationRepository.find(reservationId);
        });
    }

    /**
     * Confirms a reservation: posts the REDEEM ledger journal and moves the
     * coins out of "reserved" permanently. Idempotent - committing an
     * already-committed reservation is a no-op. Throws if the reservation is
     * not in a committable state (released/expired), or is still RESERVED but
     * past its expires_at (RESERVATION_EXPIRED).
     */
    public void commit(UUID reservationId) {
        transactionTemplate.executeWithoutResult(status -> {
            CoinReservation reservation = lockedReservation(reservationId);

            if (reservation.status() == ReservationStatus.COMMITTED) {
                return; // already committed - idempotent no-op
            }
            if (reservation.status() != ReservationStatus.RESERVED) {
                throw new ConflictException("RESERVATION_NOT_COMMITTABLE",
                        "Reservation %s is %s, cannot commit".formatted(reservationId, reservation.status()));
            }
            // Past its TTL the hold is dead even if the sweeper has not run yet: otherwise the
            // outcome of a late commit would depend on sweeper timing. The sweeper will expire it.
            if (!clock.instant().isBefore(reservation.expiresAt())) {
                throw new ConflictException("RESERVATION_EXPIRED",
                        "Reservation %s expired at %s, cannot commit".formatted(reservationId, reservation.expiresAt()));
            }

            // Transition FIRST, then post. Every status change happens under the wallet
            // lock we now hold, so this cannot fail; if it ever did, nothing is posted.
            if (!reservationRepository.transitionStatus(reservationId, ReservationStatus.RESERVED, ReservationStatus.COMMITTED)) {
                throw new IllegalStateException("Reservation " + reservationId + " changed state under the wallet lock");
            }
            LedgerAccount userAccount = ledgerAccountRepository.userCoinsAccount(reservation.userId());
            LedgerAccount redeemedAccount = ledgerAccountRepository.systemAccount(REDEEMED_ACCOUNT_CODE, AccountType.CONTRA);
            ledgerService.post(new Journal("REDEEM", reservation.bookingRef(), List.of(
                    Entry.debit(userAccount.id(), reservation.amount()),
                    Entry.credit(redeemedAccount.id(), reservation.amount()))));
            walletRepository.decrementReserved(reservation.userId(), reservation.amount());
        });
    }

    /**
     * Cancels a reservation: restores the exact lots it consumed and moves
     * the coins back to "available". Idempotent - releasing an
     * already-released reservation is a no-op. Throws if the reservation was
     * already committed (coins are gone, cannot be un-spent this way - that
     * would need a redemption refund, a different operation entirely).
     */
    public void release(UUID reservationId) {
        transactionTemplate.executeWithoutResult(status -> {
            if (!releaseLocked(reservationId, ReservationStatus.RELEASED)) {
                CoinReservation current = reservationRepository.find(reservationId);
                // EXPIRED counts as released: the sweeper already gave the coins back.
                if (current.status() != ReservationStatus.RELEASED && current.status() != ReservationStatus.EXPIRED) {
                    throw new ConflictException("RESERVATION_NOT_RELEASABLE",
                            "Reservation %s is %s, cannot release".formatted(reservationId, current.status()));
                }
            }
        });
    }

    public enum ReleaseByRefOutcome {
        /** A RESERVED reservation was released now; its coins are back. */
        RELEASED,
        /** It was already RELEASED or EXPIRED: nothing to do. */
        ALREADY_RELEASED,
        /** No reservation exists: a tombstone now refuses any later reserve for this booking_ref. */
        NOTHING_TO_RELEASE
    }

    public record ReleaseByRefResult(ReleaseByRefOutcome outcome, Optional<CoinReservation> reservation) {}

    /**
     * Saga compensation when the caller may not know the reservation id (its reserve call timed
     * out). Safe to call whether or not the reserve ever happened, and as often as needed. Refuses
     * (RESERVATION_NOT_RELEASABLE) only a COMMITTED reservation: spent coins need a refund, not a release.
     */
    public ReleaseByRefResult releaseByBookingRef(String bookingRef) {
        return transactionTemplate.execute(status -> {
            reservationRepository.lockBookingRef(bookingRef);
            Optional<CoinReservation> found = reservationRepository.findOptionalByBookingRef(bookingRef);
            if (found.isEmpty()) {
                reservationRepository.tombstone(bookingRef, clock.instant());
                return new ReleaseByRefResult(ReleaseByRefOutcome.NOTHING_TO_RELEASE, Optional.empty());
            }
            UUID id = found.get().id();
            ReleaseByRefOutcome outcome;
            if (releaseLocked(id, ReservationStatus.RELEASED)) {
                outcome = ReleaseByRefOutcome.RELEASED;
            } else {
                CoinReservation current = reservationRepository.find(id);
                if (current.status() == ReservationStatus.COMMITTED) {
                    throw new ConflictException("RESERVATION_NOT_RELEASABLE",
                            "Reservation for booking_ref %s is COMMITTED, cannot release".formatted(bookingRef));
                }
                outcome = ReleaseByRefOutcome.ALREADY_RELEASED;
            }
            return new ReleaseByRefResult(outcome, Optional.of(reservationRepository.find(id)));
        });
    }

    public enum RefundOutcome {
        /** A COMMITTED reservation was refunded now; its coins are back in their lots. */
        REFUNDED,
        /** It was already REFUNDED: nothing to do. */
        ALREADY_REFUNDED
    }

    public record RefundResult(RefundOutcome outcome, CoinReservation reservation) {}

    /**
     * Cancellation of a confirmed booking (S27): gives back the coins of a COMMITTED reservation.
     * One transaction, under the booking_ref lock and then the wallet lock (the usual order):
     * COMMITTED -> REFUNDED, a REDEEM_REFUND journal (debit SYS:REDEEMED, credit the user; keyed by
     * booking_ref, so the ledger refuses a second one too), the exact lots the reservation consumed
     * restored, and the coins back in "available". A lot that expired meanwhile gets its coins back
     * and the next expiry run takes them: refunded coins keep their original expiry.
     *
     * <p>Idempotent: a REFUNDED reservation answers ALREADY_REFUNDED. 404 RESERVATION_NOT_FOUND if
     * nothing was ever reserved for the ref; 409 RESERVATION_NOT_REFUNDABLE unless it is COMMITTED.
     */
    public RefundResult refundByBookingRef(String bookingRef) {
        return transactionTemplate.execute(status -> {
            reservationRepository.lockBookingRef(bookingRef);
            CoinReservation found = reservationRepository.findOptionalByBookingRef(bookingRef)
                    .orElseThrow(() -> new NotFoundException("RESERVATION_NOT_FOUND", "No reservation for booking_ref " + bookingRef));
            CoinReservation reservation = lockedReservation(found.id());
            if (reservation.status() == ReservationStatus.REFUNDED) {
                return new RefundResult(RefundOutcome.ALREADY_REFUNDED, reservation);
            }
            if (reservation.status() != ReservationStatus.COMMITTED
                    || !reservationRepository.transitionStatus(reservation.id(), ReservationStatus.COMMITTED, ReservationStatus.REFUNDED)) {
                throw new ConflictException("RESERVATION_NOT_REFUNDABLE",
                        "Reservation for booking_ref %s is %s, cannot refund".formatted(bookingRef, reservation.status()));
            }
            LedgerAccount userAccount = ledgerAccountRepository.userCoinsAccount(reservation.userId());
            LedgerAccount redeemedAccount = ledgerAccountRepository.systemAccount(REDEEMED_ACCOUNT_CODE, AccountType.CONTRA);
            ledgerService.post(new Journal("REDEEM_REFUND", bookingRef, List.of(
                    Entry.debit(redeemedAccount.id(), reservation.amount()),
                    Entry.credit(userAccount.id(), reservation.amount()))));
            for (CoinLotAllocation allocation : allocationRepository.forReservation(reservation.id())) {
                coinLotRepository.incrementRemaining(allocation.lotId(), allocation.amount());
            }
            walletRepository.incrementAvailable(reservation.userId(), reservation.amount());
            return new RefundResult(RefundOutcome.REFUNDED, reservationRepository.find(reservation.id()));
        });
    }

    /**
     * TTL expiry (S11 sweeper): like {@link #release} but ends in EXPIRED.
     * Returns false, without error, if the reservation is no longer RESERVED
     * (committed or released meanwhile): the sweeper simply lost a harmless race.
     */
    public boolean expire(UUID reservationId) {
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> releaseLocked(reservationId, ReservationStatus.EXPIRED)));
    }

    /** Restores the reserved lots and coins if the reservation is still RESERVED. Must run inside a transaction. */
    private boolean releaseLocked(UUID reservationId, ReservationStatus target) {
        CoinReservation reservation = lockedReservation(reservationId);
        if (reservation.status() != ReservationStatus.RESERVED
                || !reservationRepository.transitionStatus(reservationId, ReservationStatus.RESERVED, target)) {
            return false;
        }
        for (CoinLotAllocation allocation : allocationRepository.forReservation(reservationId)) {
            coinLotRepository.incrementRemaining(allocation.lotId(), allocation.amount());
        }
        walletRepository.moveReservedToAvailable(reservation.userId(), reservation.amount());
        return true;
    }

    /**
     * Takes the owning wallet's row lock, then re-reads the reservation. All
     * reservation status changes happen under that lock, so the status read
     * here cannot change until this transaction ends. Deciding on a read
     * taken before the lock is exactly the race fixed in S11.
     */
    private CoinReservation lockedReservation(UUID reservationId) {
        CoinReservation unlocked = reservationRepository.find(reservationId);
        walletRepository.lockForUpdate(unlocked.userId());
        return reservationRepository.find(reservationId);
    }

    /**
     * Claws back coins already earned and spendable (not reserved) - e.g. a
     * card refund after the original purchase's coins were credited. Policy
     * for "user already spent some of it" (documented in
     * docs/notes/reservations-tcc.md): claw back {@code min(requested,
     * available)}, never push the wallet negative, and report any shortfall
     * rather than silently dropping it.
     */
    public ClawbackResult clawback(UUID userId, long requestedCoins, String sourceId) {
        if (requestedCoins <= 0) {
            throw new IllegalArgumentException("clawback amount must be > 0, got: " + requestedCoins);
        }

        return transactionTemplate.execute(status -> {
            LedgerAccount userAccount = ledgerAccountRepository.userCoinsAccount(userId);
            LedgerAccount clawbackAccount = ledgerAccountRepository.systemAccount(CLAWBACK_ACCOUNT_CODE, AccountType.CONTRA);

            Wallet wallet = walletRepository.lockForUpdate(userId);
            long amountToClaw = Math.min(requestedCoins, wallet.available());
            long shortfall = requestedCoins - amountToClaw;

            if (amountToClaw > 0) {
                var postResult = ledgerService.tryPost(new Journal("CLAWBACK", sourceId, List.of(
                        Entry.debit(userAccount.id(), amountToClaw),
                        Entry.credit(clawbackAccount.id(), amountToClaw))));

                if (postResult.newlyPosted()) {
                    consumeFromLotsFefo(userId, amountToClaw, clock.instant(), (lotId, taken) -> { });
                    walletRepository.decrementAvailable(userId, amountToClaw);
                } else {
                    // Duplicate call for a sourceId already clawed back - do not touch lots/wallet again.
                    amountToClaw = 0;
                    shortfall = 0;
                }
            }

            if (shortfall > 0) {
                log.warn("Clawback shortfall for user {}: requested {}, recovered {}, short {} (sourceId={})",
                        userId, requestedCoins, amountToClaw, shortfall, sourceId);
            }

            return new ClawbackResult(userId, requestedCoins, amountToClaw, shortfall);
        });
    }

    /** Functional callback so {@link #reserve} can record allocations while {@link #clawback} ignores them - same walk, different side effect. */
    private interface LotConsumptionListener {
        void onConsumed(UUID lotId, long amountTaken);
    }

    /**
     * Walks unexpired lots in FEFO order (locked for the duration of the
     * caller's transaction - see {@link CoinLotRepository#lockUnexpiredFefo})
     * and decrements each one until {@code amount} total has been consumed.
     * Caller must have already verified enough coins are available (this
     * method does not check - it trusts the wallet-level check already done
     * under the same lock, per invariant 3: wallet.available == sum(lot.remaining)).
     */
    private void consumeFromLotsFefo(UUID userId, long amount, Instant now, LotConsumptionListener listener) {
        long remaining = amount;
        List<CoinLot> lots = coinLotRepository.lockUnexpiredFefo(userId, now);
        List<CoinLot> touched = new ArrayList<>();

        for (CoinLot lot : lots) {
            if (remaining <= 0) {
                break;
            }
            long take = Math.min(lot.remaining(), remaining);
            coinLotRepository.decrementRemaining(lot.id(), take);
            listener.onConsumed(lot.id(), take);
            remaining -= take;
            touched.add(lot);
        }

        if (remaining > 0) {
            // Should be unreachable if the wallet-level check (invariant 3) held, but
            // fail loudly rather than silently under-allocate if it somehow wasn't.
            throw new IllegalStateException(
                    "FEFO consumption short by %d coins for user %s - wallet.available and sum(lot.remaining) have drifted apart"
                            .formatted(remaining, userId));
        }
    }

    public CoinReservation find(UUID reservationId) {
        return reservationRepository.find(reservationId);
    }
}
