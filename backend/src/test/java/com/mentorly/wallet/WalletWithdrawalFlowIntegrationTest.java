package com.mentorly.wallet;

import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payout.RazorpayRouteService;
import com.mentorly.payout.StripeConnectService;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * Covers the three-step withdrawal flow in {@link WalletService#withdraw}:
 * reserve under the user lock (committed), call the gateway without a
 * transaction, then persist the gateway outcome in a new transaction.
 *
 * <p>Runs on H2 in MySQL mode, not MySQL. H2 does honour
 * {@code SELECT ... FOR UPDATE} row locks inside a transaction, but its
 * locking and isolation differ from InnoDB (no gap locks, different wait
 * semantics, MVCC details), so the concurrency cases are evidence of the
 * code's own locking discipline rather than a MySQL lock test.</p>
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:wallet-withdrawal-flow-it;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=sa",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "app.jwt.secret=VGhpc0lzQVRlc3RTZWNyZXRLZXlGb3JKV1RBbmRUZXN0aW5nMTIzNDU2Nzg5MA==",
        "app.jwt.expiration-ms=3600000",
        "app.jwt.refresh-expiration-ms=604800000",
        "app.auth.cookies.secure=false",
        "app.oauth2.redirect-url=http://localhost:5174/auth/callback",
        "app.polygon.rpc-url=http://localhost:8545"
})
class WalletWithdrawalFlowIntegrationTest {

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private EmailNotificationService emailNotificationService;

    @MockBean
    private StripeConnectService stripeConnectService;

    @MockBean
    private RazorpayRouteService razorpayRouteService;

    @MockitoSpyBean
    private WalletWithdrawalTransactionService withdrawalTransactionService;

    @Autowired
    private WalletService walletService;

    @Autowired
    private PayoutReversalService payoutReversalService;

    @Autowired
    private WalletLedgerIntegrityService ledgerIntegrityService;

    @Autowired
    private WalletLedgerEntryRepository ledgerRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private User mentor;
    private final AtomicInteger gatewayCalls = new AtomicInteger();

    @BeforeEach
    void setUp() {
        gatewayCalls.set(0);
        mentor = createUser();
        credit(mentor, new BigDecimal("100.00"));
    }

    // ── synchronous, definite gateway failure ───────────────────────────

    @Test
    void definiteGatewayFailureRecordsFailedAndReversesExactlyOnce() {
        when(stripeConnectService.transferToMentor(any(), any(), any()))
                .thenAnswer(invocation -> {
                    gatewayCalls.incrementAndGet();
                    throw new IllegalStateException(
                            "Payouts are not enabled on your account. Please complete onboarding first.");
                });

        assertThrowsIllegalState(() -> walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("30.00"), "test", "stripe"),
                "definite-failure-key"));

        WalletLedgerEntry payout = withdrawalEntry(mentor);
        assertEquals(PayoutStatus.FAILED, payout.getPayoutStatus(),
                "a definite gateway failure must be persisted as FAILED");
        assertEquals(1, gatewayCalls.get());

        List<WalletLedgerEntry> reversals = reversals(payout.getId());
        assertEquals(1, reversals.size(), "exactly one compensating entry");
        assertEquals(WalletTransactionType.REFUND, reversals.get(0).getType());
        assertEquals(new BigDecimal("30.00"), reversals.get(0).getAmount());
        assertEquals(0, new BigDecimal("100.00").compareTo(walletService.balance(mentor).balance()),
                "balance must be restored by the single reversal");
    }

    // ── ambiguous gateway outcome ───────────────────────────────────────

    @Test
    void ambiguousGatewayFailureLeavesReservationPendingWithoutReversal() {
        when(stripeConnectService.transferToMentor(any(), any(), any()))
                .thenAnswer(invocation -> {
                    gatewayCalls.incrementAndGet();
                    throw new IllegalStateException("Payout transfer failed: read timed out",
                            new SocketTimeoutException("read timed out"));
                });

        assertThrowsIllegalState(() -> walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("30.00"), "test", "stripe"),
                "ambiguous-failure-key"));

        WalletLedgerEntry payout = withdrawalEntry(mentor);
        assertEquals(PayoutStatus.PENDING, payout.getPayoutStatus(),
                "an ambiguous outcome must stay PENDING for webhook/reconciliation");
        assertTrue(reversals(payout.getId()).isEmpty(),
                "an ambiguous outcome must not be reversed automatically");
        assertEquals(0, new BigDecimal("70.00").compareTo(walletService.balance(mentor).balance()),
                "the reservation stays deducted while the outcome is unknown");

        // A retry with the same key must return the reservation, not pay again.
        WalletLedgerEntry replay = walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("30.00"), "test", "stripe"),
                "ambiguous-failure-key");
        assertEquals(payout.getId(), replay.getId());
        assertEquals(1, gatewayCalls.get(), "replay must never call the gateway again");
    }

    // ── crash after the gateway accepted the payout ─────────────────────

    @Test
    void crashAfterGatewaySuccessCannotRestoreTheBalanceOrPayTwice() {
        when(stripeConnectService.transferToMentor(any(), any(), any()))
                .thenAnswer(invocation -> {
                    gatewayCalls.incrementAndGet();
                    WalletLedgerEntry entry = invocation.getArgument(2);
                    entry.setGatewayTransferId("tr_accepted_before_crash");
                    return entry;
                });
        doThrow(new IllegalStateException("database unavailable while saving status"))
                .when(withdrawalTransactionService).markProcessing(any());

        assertThrowsIllegalState(() -> walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("30.00"), "test", "stripe"),
                "crash-key"));

        WalletLedgerEntry payout = withdrawalEntry(mentor);
        assertEquals(PayoutStatus.PENDING, payout.getPayoutStatus());
        // The money left via the gateway, so the reservation must NOT be rolled
        // back to 100.00 (the old single-transaction design could do that).
        assertEquals(0, new BigDecimal("70.00").compareTo(walletService.balance(mentor).balance()),
                "a post-gateway crash must not restore the withdrawn balance");
        assertTrue(reversals(payout.getId()).isEmpty());

        WalletLedgerEntry replay = walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("30.00"), "test", "stripe"),
                "crash-key");
        assertEquals(payout.getId(), replay.getId());
        assertEquals(1, gatewayCalls.get(), "the crash must not cause a second transfer");
    }

    // ── concurrency ─────────────────────────────────────────────────────

    @Test
    void concurrentRequestsWithSameKeyMakeOneGatewayCall() throws Exception {
        when(stripeConnectService.transferToMentor(any(), any(), any()))
                .thenAnswer(invocation -> {
                    gatewayCalls.incrementAndGet();
                    Thread.sleep(50);
                    return invocation.getArgument(2);
                });

        List<Throwable> failures = runConcurrently(2, index -> walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("30.00"), "same key", "stripe"),
                "concurrent-same-key"));

        assertEquals(1, gatewayCalls.get(), "a duplicate Idempotency-Key must not payout twice");
        assertEquals(1, withdrawalEntries(mentor).size(), "only one reservation may exist");
        assertEquals(0, new BigDecimal("70.00").compareTo(walletService.balance(mentor).balance()));
        assertTrue(failures.isEmpty(), "the loser should replay the original entry, not fail: " + failures);
    }

    @Test
    void concurrentDifferentWithdrawalsCannotOverdraw() throws Exception {
        when(stripeConnectService.transferToMentor(any(), any(), any()))
                .thenAnswer(invocation -> {
                    gatewayCalls.incrementAndGet();
                    Thread.sleep(50);
                    return invocation.getArgument(2);
                });

        List<Throwable> failures = runConcurrently(2, index -> walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("60.00"), "distinct " + index, "stripe"),
                "concurrent-different-" + index));

        assertEquals(1, failures.size(), "one request must fail for insufficient balance: " + failures);
        assertEquals(1, gatewayCalls.get());
        assertEquals(1, withdrawalEntries(mentor).size());
        assertEquals(0, new BigDecimal("40.00").compareTo(walletService.balance(mentor).balance()),
                "the wallet must never go negative");
    }

    // ── reversal racing another wallet write ────────────────────────────

    @Test
    void reversalRacingACreditStillProducesOneConsistentLedgerChain() throws Exception {
        when(stripeConnectService.transferToMentor(any(), any(), any()))
                .thenAnswer(invocation -> {
                    gatewayCalls.incrementAndGet();
                    throw new IllegalStateException("Payout transfer failed: read timed out",
                            new SocketTimeoutException("read timed out"));
                });
        assertThrowsIllegalState(() -> walletService.withdraw(mentor,
                new WalletService.WithdrawRequest(new BigDecimal("30.00"), "test", "stripe"),
                "reversal-race-key"));
        WalletLedgerEntry payout = withdrawalEntry(mentor);
        assertEquals(PayoutStatus.PENDING, payout.getPayoutStatus());

        List<Throwable> failures = runConcurrently(2, index -> {
            if (index == 0) {
                payoutReversalService.reverseFailedPayout(payout.getId(),
                        "Reversal for failed payout (transfer: trf_test)");
            } else {
                walletService.addEntry(mentor, new WalletService.WalletEntryRequest(
                        WalletTransactionType.CREDIT, new BigDecimal("10.00"),
                        "INR", "concurrent credit", null, null));
            }
        });

        assertTrue(failures.isEmpty(), "no wallet write may fail: " + failures);
        assertEquals(1, reversals(payout.getId()).size(), "exactly one reversal");
        assertEquals(0, new BigDecimal("110.00").compareTo(walletService.balance(mentor).balance()));
        assertTrue(ledgerIntegrityService.reconcileUser(mentor.getId()).valid(),
                "balance_after chain must stay consistent under the race");
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private List<Throwable> runConcurrently(int threads, ThrowingIntConsumer action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        java.util.List<Throwable> failures = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        action.accept(index);
                    } catch (Throwable error) {
                        failures.add(error);
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS), "worker threads timed out");
        } finally {
            pool.shutdownNow();
        }
        return failures;
    }

    private void assertThrowsIllegalState(org.junit.jupiter.api.function.Executable action) {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, action);
    }

    private List<WalletLedgerEntry> withdrawalEntries(User user) {
        return ledgerRepository.findByUserIdOrderByCreatedAtDescIdDesc(user.getId()).stream()
                .filter(entry -> entry.getType() == WalletTransactionType.WITHDRAWAL)
                .toList();
    }

    private WalletLedgerEntry withdrawalEntry(User user) {
        List<WalletLedgerEntry> entries = withdrawalEntries(user);
        assertEquals(1, entries.size(), "expected exactly one withdrawal reservation");
        return entries.get(0);
    }

    private List<WalletLedgerEntry> reversals(Long payoutId) {
        return ledgerRepository.findByUserIdOrderByCreatedAtAscIdAsc(mentor.getId()).stream()
                .filter(entry -> "PAYOUT_REVERSAL".equals(entry.getReferenceType())
                        && payoutId.equals(entry.getReferenceId()))
                .toList();
    }

    private void credit(User user, BigDecimal amount) {
        assertNotNull(walletService.addEntry(user, new WalletService.WalletEntryRequest(
                WalletTransactionType.EARNING, amount, "INR", "seed balance", null, null)));
    }

    private User createUser() {
        User user = new User();
        user.setEmail("withdraw+" + UUID.randomUUID() + "@example.com");
        user.setPasswordHash(passwordEncoder.encode("Password123!"));
        user.setRole(UserRole.MENTOR);
        user.setUsername("wd" + UUID.randomUUID().toString().substring(0, 6));
        user.setFullName("Withdrawal Tester");
        user.setEnabled(true);
        user.setProfileCompleted(true);
        return userRepository.save(user);
    }

    @FunctionalInterface
    private interface ThrowingIntConsumer {
        void accept(int index) throws Exception;
    }
}
