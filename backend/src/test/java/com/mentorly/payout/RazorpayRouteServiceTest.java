package com.mentorly.payout;

import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.wallet.PayoutReversalService;
import com.mentorly.wallet.PayoutStatus;
import com.mentorly.wallet.WalletLedgerEntry;
import com.mentorly.wallet.WalletLedgerEntryRepository;
import com.razorpay.RazorpayClient;
import com.razorpay.TransferClient;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link RazorpayRouteService}. No Razorpay API calls are made:
 * the SDK client is a spy whose transport-level {@code TransferClient} is mocked.
 */
@ExtendWith(MockitoExtension.class)
class RazorpayRouteServiceTest {

    @Mock
    private RazorpayLinkedAccountRepository linkedAccountRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private WalletLedgerEntryRepository ledgerRepository;

    @Mock
    private PayoutReversalService payoutReversalService;

    @Mock
    private TransferClient transferClient;

    private RazorpayClient razorpayClient;
    private RazorpayRouteService service;
    private User mentor;

    @BeforeEach
    void setUp() {
        service = new RazorpayRouteService(linkedAccountRepository, userRepository,
                ledgerRepository, payoutReversalService);
        mentor = new User();
        mentor.setId(42L);
    }

    // ── Gateway idempotency keys ────────────────────────────────────────

    @Test
    void transferIdempotencyKeyIsStableForTheSameLedgerEntry() {
        assertEquals("mentorly-payout-100", RazorpayRouteService.transferIdempotencyKey(100L));
        assertEquals(RazorpayRouteService.transferIdempotencyKey(100L),
                RazorpayRouteService.transferIdempotencyKey(100L));
    }

    @Test
    void processPayoutSendsTheLedgerDerivedIdempotencyKeyOnEveryAttempt() throws Exception {
        RazorpayLinkedAccount account = eligibleAccount();
        when(linkedAccountRepository.findByMentorId(42L)).thenReturn(Optional.of(account));
        WalletLedgerEntry entry = withdrawalEntry(100L);
        stubSdk();

        service.processPayout(mentor, new BigDecimal("50.00"), entry);
        service.processPayout(mentor, new BigDecimal("50.00"), entry);

        ArgumentCaptor<Map<String, String>> headers = ArgumentCaptor.forClass(Map.class);
        verify(razorpayClient, times(2)).addHeaders(headers.capture());
        List<Map<String, String>> values = headers.getAllValues();
        assertEquals("mentorly-payout-100", values.get(0).get("X-Transfer-Idempotency"));
        assertEquals(values.get(0), values.get(1),
                "a retry of the same ledger entry must reuse the identical key");
    }

    // ── transfer webhooks ─────────────────────────────────────────────

    @Test
    void handleTransferPaidMarksEntryCompleted() {
        WalletLedgerEntry entry = withdrawalEntry(200L);
        entry.setGatewayTransferId("trf_paid");
        entry.setPayoutStatus(PayoutStatus.PROCESSING);
        when(ledgerRepository.findByGatewayTransferId("trf_paid")).thenReturn(Optional.of(entry));

        service.handleTransferPaid(event("trf_paid"));

        assertEquals(PayoutStatus.COMPLETED, entry.getPayoutStatus());
        verify(ledgerRepository).save(entry);
    }

    @Test
    void duplicateTransferPaidIsIgnored() {
        WalletLedgerEntry entry = withdrawalEntry(201L);
        entry.setGatewayTransferId("trf_paid_twice");
        entry.setPayoutStatus(PayoutStatus.COMPLETED);
        when(ledgerRepository.findByGatewayTransferId("trf_paid_twice")).thenReturn(Optional.of(entry));

        service.handleTransferPaid(event("trf_paid_twice"));

        verify(ledgerRepository, times(0)).save(any());
    }

    @Test
    void handleTransferFailedReversesOnce() {
        WalletLedgerEntry entry = withdrawalEntry(300L);
        entry.setGatewayTransferId("trf_failed");
        entry.setPayoutStatus(PayoutStatus.PROCESSING);
        when(ledgerRepository.findByGatewayTransferId("trf_failed")).thenReturn(Optional.of(entry));

        service.handleTransferFailed(event("trf_failed"));

        verify(payoutReversalService).reverseFailedPayout(eq(300L),
                eq("Reversal for failed Razorpay payout (transfer: trf_failed)"));
    }

    @Test
    void duplicateTransferFailedIsIgnored() {
        WalletLedgerEntry entry = withdrawalEntry(301L);
        entry.setGatewayTransferId("trf_failed_twice");
        entry.setPayoutStatus(PayoutStatus.FAILED);
        when(ledgerRepository.findByGatewayTransferId("trf_failed_twice")).thenReturn(Optional.of(entry));

        service.handleTransferFailed(event("trf_failed_twice"));

        verify(payoutReversalService, times(0)).reverseFailedPayout(any(), any());
    }

    @Test
    void webhookForUnknownTransferIdIsIgnored() {
        when(ledgerRepository.findByGatewayTransferId("trf_unknown")).thenReturn(Optional.empty());

        service.handleTransferPaid(event("trf_unknown"));
        service.handleTransferFailed(event("trf_unknown"));

        verify(ledgerRepository, times(0)).save(any());
        verify(payoutReversalService, times(0)).reverseFailedPayout(any(), any());
    }

    // ── helpers ────────────────────────────────────────────────────────

    private static Map<String, Object> event(String transferId) {
        return Map.of("id", transferId, "entity", "transfer");
    }

    private void stubSdk() throws Exception {
        razorpayClient = spy(new RazorpayClient("rzp_test_key", "rzp_test_secret"));
        doReturn(razorpayClient).when(razorpayClient).addHeaders(any());
        razorpayClient.transfers = transferClient;
        when(transferClient.create(any(JSONObject.class)))
                .thenReturn(new com.razorpay.Transfer(new JSONObject().put("id", "trf_test_1")));
        ReflectionTestUtils.setField(service, "razorpayClient", razorpayClient);
    }

    private RazorpayLinkedAccount eligibleAccount() {
        RazorpayLinkedAccount account = new RazorpayLinkedAccount();
        account.setMentor(mentor);
        account.setRazorpayAccountId("acc_test_1");
        account.setPayoutsEnabled(true);
        account.setActivated(true);
        account.setOnboardingStatus(RazorpayOnboardingStatus.COMPLETE);
        return account;
    }

    private static WalletLedgerEntry withdrawalEntry(Long id) {
        WalletLedgerEntry entry = new WalletLedgerEntry();
        entry.setId(id);
        entry.setAmount(new BigDecimal("-50.00"));
        entry.setBalanceAfter(new BigDecimal("50.00"));
        entry.setCurrency("INR");
        entry.setDescription("withdrawal");
        return entry;
    }
}
