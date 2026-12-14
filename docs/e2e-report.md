# E2E failure-injection report (S23)

A real run of `make e2e`, kept as a demo artifact. Everything is simulated: no real cards, money, airline or GDS.

- **When:** 2026-12-13 (local), commit after S22 plus the S23 suite
- **Machine:** Apple M1, 8 cores, 8 GiB RAM, macOS 26.6.2; OpenJDK 21.0.12.1; Docker 29.7.2
- **Command:** `make e2e`, which builds the jars, then runs `mvn -B -Pe2e -pl e2e-tests test`
- **Result:** 19 tests, 0 failures. Wall-clock 190 s for the whole command (build, containers, three service JVMs, scenarios), measured with `date +%s` around it. That is a duration, not a performance claim.
- **What the table shows:** after every scenario, the suite waited until no saga was in flight, then checked the six invariants against the three databases. The booking counts are cumulative for the run. The `E99` rows corrupt data on purpose, to prove the checker catches it, so their "VIOLATIONS" are expected.

| Scenario | Confirmed (total) | Failed (total) | Invariants |
|---|---|---|---|
| E01HappyPathTest.aDeclinedCardEndsFailedWithSeatsAndCoinsGivenBack | 0 | 1 | all 6 hold |
| E01HappyPathTest.coinsPlusCardEndsConfirmedWithCoinsRedeemedAndMoneyCaptured | 1 | 1 | all 6 hold |
| E01HappyPathTest.moreCoinsThanTheWalletHoldsIsRefusedUpFrontOrFailsCleanly | 1 | 1 | all 6 hold |
| E02PaymentFaultsTest.randomDeclinesFailOnlyTheirOwnBookings | 5 | 5 | all 6 hold |
| E02PaymentFaultsTest.aFlakyGatewayIsRetriedToExactlyOnePaymentPerBooking | 8 | 5 | all 6 hold |
| E02PaymentFaultsTest.anAuthorizationWhoseResponseIsLostIsReplayedNotRepeated | 9 | 5 | all 6 hold |
| E03OutageTest.withKafkaFrozenBookingsStillConfirmAndTheirEventsAreSentAfterwards | 10 | 5 | all 6 hold |
| E03OutageTest.withRewardsDownCashBookingsConfirmAndCoinBookingsFailCleanlyOnceItReturns | 11 | 6 | all 6 hold |
| E04CrashTest.paymentKilledMidAuthorizeEndsConsistently | 12 | 6 | all 6 hold |
| E04CrashTest.bookingKilledWhileReservingCoinsResumesAndConfirms | 13 | 6 | all 6 hold |
| E04CrashTest.rewardsKilledMidReserveEndsConsistently | 14 | 6 | all 6 hold |
| E04CrashTest.bookingKilledWhileAuthorizingResumesAndConfirms | 15 | 6 | all 6 hold |
| E04CrashTest.bookingKilledAfterTheTicketWhileCommittingCoinsResumesAndConfirms | 16 | 6 | all 6 hold |
| E04CrashTest.bookingKilledMidCaptureResumesAndCapturesOnce | 17 | 6 | all 6 hold |
| E05ContentionTest.tenBuyersForThreeSeatsWithCoinsForOnlyTwo | 20 | 13 | all 6 hold |
| E99 self-test: tampered wallet (violation expected) | 21 | 13 | 1 VIOLATIONS |
| E99 self-test: tampered payment (violation expected) | 21 | 13 | 1 VIOLATIONS |
| E99 self-test: tampered events (violation expected) | 21 | 13 | 1 VIOLATIONS |
| E99 self-test: tampered inventory (violation expected) | 21 | 13 | 1 VIOLATIONS |
