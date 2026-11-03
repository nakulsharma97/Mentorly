package com.mentorly.payout;

import com.mentorly.notification.EmailNotificationService;
import com.mentorly.payment.WebhookEvent;
import com.mentorly.payment.WebhookEventRepository;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.user.UserRole;
import com.mentorly.wallet.PayoutStatus;
import com.mentorly.wallet.WalletLedgerEntry;
import com.mentorly.wallet.WalletLedgerEntryRepository;
import com.mentorly.wallet.WalletTransactionType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Security and deduplication behaviour of the two payout webhook endpoints.
 *
 * <p>Uses the real {@code SecurityConfig} and the real signature verification,
 * on H2 (MySQL mode). H2 is not MySQL, so the concurrent-insert case below
 * proves the atomic insert-if-absent semantics of the repository rather than
 * InnoDB's exact locking.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:payout-webhook-it;MODE=MySQL;DB_CLOSE_DELAY=-1",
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
        "app.polygon.rpc-url=http://localhost:8545",
        "app.payment.stripe.connect-webhook-secret=whsec_test_connect",
        "app.payment.razorpay.payout-webhook-secret=rzp_payout_secret",
        "app.payment.razorpay.key-secret=rzp_test_key_secret"
})
class PayoutWebhookIntegrationTest {

    private static final String STRIPE_SECRET = "whsec_test_connect";
    private static final String RAZORPAY_SECRET = "rzp_payout_secret";
    private static final String STRIPE_CONNECT_PATH = "/api/v1/payments/webhook/stripe-connect";
    private static final String RAZORPAY_PAYOUT_PATH = "/api/v1/mentor/razorpay-payout/webhook";

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private EmailNotificationService emailNotificationService;

    @MockitoSpyBean
    private StripeConnectService stripeConnectService;

    @MockitoSpyBean
    private RazorpayRouteService razorpayRouteService;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WebhookEventRepository webhookEventRepository;

    @Autowired
    private WalletLedgerEntryRepository ledgerRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    // ── Stripe Connect: security path ──────────────────────────────────

    @Test
    void stripeConnectWebhookAcceptsAnonymousValidSignature() throws Exception {
        String body = stripeAccountUpdatedBody("evt_anon_valid");

        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(body, STRIPE_SECRET))
                        .content(body))
                .andExpect(status().isOk());
    }

    @Test
    void stripeConnectWebhookRejectsMissingSignature() throws Exception {
        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(stripeAccountUpdatedBody("evt_missing_sig")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void stripeConnectWebhookRejectsInvalidSignature() throws Exception {
        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", "t=123,v1=deadbeef")
                        .content(stripeAccountUpdatedBody("evt_bad_sig")))
                .andExpect(status().isBadRequest());
    }

    // ── Razorpay payout: security path ────────────────────────────────

    @Test
    void razorpayPayoutWebhookAcceptsAnonymousValidSignature() throws Exception {
        String body = razorpayAccountUpdatedBody("evt_rzp_anon");

        mockMvc.perform(post(RAZORPAY_PAYOUT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("x-razorpay-signature", hmacHex(RAZORPAY_SECRET, body))
                        .header("X-Razorpay-Event-Id", "evt_rzp_anon")
                        .content(body))
                .andExpect(status().isOk());

        // The account object must come from Razorpay's "payload" wrapper.
        verify(razorpayRouteService, times(1)).handleAccountUpdated(any());
    }

    @Test
    void razorpayPayoutWebhookRejectsMissingSignature() throws Exception {
        mockMvc.perform(post(RAZORPAY_PAYOUT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(razorpayAccountUpdatedBody("evt_rzp_missing")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void razorpayPayoutWebhookRejectsInvalidSignature() throws Exception {
        mockMvc.perform(post(RAZORPAY_PAYOUT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("x-razorpay-signature", "deadbeef")
                        .content(razorpayAccountUpdatedBody("evt_rzp_bad")))
                .andExpect(status().isBadRequest());
    }

    // ── Event names and payload shapes (from the gateway docs) ────────

    @Test
    void razorpayTransferProcessedPayloadMarksPayoutCompleted() throws Exception {
        WalletLedgerEntry payout = seedPayout("trf_EB1gHgrzOZff6d", PayoutStatus.PROCESSING);
        String body = razorpayTransferBody("transfer.processed", "processed", "trf_EB1gHgrzOZff6d");

        mockMvc.perform(post(RAZORPAY_PAYOUT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("x-razorpay-signature", hmacHex(RAZORPAY_SECRET, body))
                        .header("X-Razorpay-Event-Id", "evt_rzp_processed")
                        .content(body))
                .andExpect(status().isOk());

        assertEquals(PayoutStatus.COMPLETED, reload(payout).getPayoutStatus(),
                "payload.transfer.entity must reach handleTransferPaid");
    }

    @Test
    void razorpayTransferFailedPayloadReversesThePayout() throws Exception {
        WalletLedgerEntry payout = seedPayout("trf_failed_doc_1", PayoutStatus.PROCESSING);
        String body = razorpayTransferBody("transfer.failed", "failed", "trf_failed_doc_1");

        mockMvc.perform(post(RAZORPAY_PAYOUT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("x-razorpay-signature", hmacHex(RAZORPAY_SECRET, body))
                        .header("X-Razorpay-Event-Id", "evt_rzp_failed")
                        .content(body))
                .andExpect(status().isOk());

        assertEquals(PayoutStatus.FAILED, reload(payout).getPayoutStatus());
        assertEquals(1, reversalCount(payout));
    }

    @Test
    void stripeTransferCreatedPayloadMarksPayoutCompleted() throws Exception {
        WalletLedgerEntry payout = seedPayout("tr_created_doc_1", PayoutStatus.PROCESSING);
        String body = stripeTransferBody("evt_stripe_created", "transfer.created", "tr_created_doc_1");

        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(body, STRIPE_SECRET))
                        .content(body))
                .andExpect(status().isOk());

        assertEquals(PayoutStatus.COMPLETED, reload(payout).getPayoutStatus());
    }

    @Test
    void stripeTransferReversedAfterCreationReversesExactlyOnce() throws Exception {
        WalletLedgerEntry payout = seedPayout("tr_reversed_doc_1", PayoutStatus.PROCESSING);

        String created = stripeTransferBody("evt_stripe_rev_created", "transfer.created", "tr_reversed_doc_1");
        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(created, STRIPE_SECRET))
                        .content(created))
                .andExpect(status().isOk());
        assertEquals(PayoutStatus.COMPLETED, reload(payout).getPayoutStatus());

        // Two *different* events for the same reversal must still refund once.
        for (String eventId : List.of("evt_stripe_rev_1", "evt_stripe_rev_2")) {
            String reversed = stripeTransferBody(eventId, "transfer.reversed", "tr_reversed_doc_1");
            mockMvc.perform(post(STRIPE_CONNECT_PATH)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("Stripe-Signature", stripeSignature(reversed, STRIPE_SECRET))
                            .content(reversed))
                    .andExpect(status().isOk());
        }

        assertEquals(PayoutStatus.FAILED, reload(payout).getPayoutStatus());
        assertEquals(1, reversalCount(payout));
        assertEquals(0, new BigDecimal("100.00").compareTo(latestBalance(payout)));
    }

    // ── Deduplication and retry semantics ─────────────────────────────

    @Test
    void duplicateStripeConnectDeliveryIsProcessedOnce() throws Exception {
        String body = stripeAccountUpdatedBody("evt_duplicate_stripe");
        String signature = stripeSignature(body, STRIPE_SECRET);

        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", signature)
                        .content(body))
                .andExpect(status().isOk());

        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", signature)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("duplicate"));

        verify(stripeConnectService, times(1)).handleAccountUpdated(any());
    }

    @Test
    void failedWebhookEventCanBeRetried() throws Exception {
        String eventId = "evt_retry_failed";
        WebhookEvent failed = new WebhookEvent();
        failed.setGateway("stripe-connect");
        failed.setEventId(eventId);
        failed.setEventType("account.updated");
        failed.setProcessingStatus("FAILED");
        failed.setReceivedAt(OffsetDateTime.now());
        webhookEventRepository.save(failed);

        String body = stripeAccountUpdatedBody(eventId);
        String signature = stripeSignature(body, STRIPE_SECRET);

        mockMvc.perform(post(STRIPE_CONNECT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", signature)
                        .content(body))
                .andExpect(status().isOk());

        verify(stripeConnectService, times(1)).handleAccountUpdated(any());
        WebhookEvent stored = webhookEventRepository.findByGatewayAndEventId("stripe-connect", eventId)
                .orElseThrow();
        assertEquals("PROCESSED", stored.getProcessingStatus());
    }

    @Test
    void duplicateRazorpayDeliveryIsAcknowledgedOnce() throws Exception {
        String body = razorpayAccountUpdatedBody("evt_rzp_duplicate");
        String signature = hmacHex(RAZORPAY_SECRET, body);

        mockMvc.perform(post(RAZORPAY_PAYOUT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("x-razorpay-signature", signature)
                        .header("X-Razorpay-Event-Id", "evt_rzp_duplicate")
                        .content(body))
                .andExpect(status().isOk());

        mockMvc.perform(post(RAZORPAY_PAYOUT_PATH)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("x-razorpay-signature", signature)
                        .header("X-Razorpay-Event-Id", "evt_rzp_duplicate")
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value("duplicate"));

        assertEquals(1, webhookEventRepository
                .findAll().stream()
                .filter(event -> "razorpay".equals(event.getGateway())
                        && "evt_rzp_duplicate".equals(event.getEventId()))
                .count());
    }

    @Test
    void concurrentIdenticalDeliveriesInsertExactlyOneEventRow() throws Exception {
        String eventId = "evt_concurrent_" + UUID.randomUUID();
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            tasks.add(() -> {
                start.await();
                return webhookEventRepository.insertIfAbsent(
                        "razorpay", eventId, "transfer.processed", OffsetDateTime.now());
            });
        }
        try {
            List<java.util.concurrent.Future<Integer>> futures = tasks.stream()
                    .map(pool::submit).toList();
            start.countDown();
            int inserted = 0;
            for (var future : futures) {
                inserted += future.get(30, TimeUnit.SECONDS);
            }
            assertEquals(1, inserted, "exactly one delivery may win the insert race");
            assertEquals(1, webhookEventRepository
                    .findByGatewayAndEventId("razorpay", eventId).stream().count());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    // ── payload/signature helpers ─────────────────────────────────────

    private static String stripeAccountUpdatedBody(String eventId) {
        return """
                {
                  "id": "%s",
                  "object": "event",
                  "type": "account.updated",
                  "data": {
                    "object": {
                      "id": "acct_unknown_%s",
                      "object": "account",
                      "payouts_enabled": true
                    }
                  }
                }
                """.formatted(eventId, eventId);
    }

    private static String razorpayTransferBody(String event, String status, String transferId) {
        // Shape taken from https://razorpay.com/docs/webhooks/route sample payloads.
        return """
                {
                  "entity": "event",
                  "account_id": "acc_CJoeHMNpi0nC7k",
                  "event": "%s",
                  "contains": ["transfer"],
                  "payload": {
                    "transfer": {
                      "entity": {
                        "id": "%s",
                        "entity": "transfer",
                        "status": "%s",
                        "settlement_status": null,
                        "source": "order_EB1gHfAfmr65cS",
                        "recipient": "acc_CNo3jSI8OkFJJJ",
                        "amount": 5000,
                        "currency": "INR",
                        "amount_reversed": 0,
                        "fees": 1,
                        "tax": 0,
                        "on_hold": false,
                        "created_at": 1580461276,
                        "processed_at": 1580461335
                      }
                    }
                  },
                  "created_at": 1580461335
                }
                """.formatted(event, transferId, status);
    }

    private static String stripeTransferBody(String eventId, String type, String transferId) {
        boolean reversed = "transfer.reversed".equals(type);
        return """
                {
                  "id": "%s",
                  "object": "event",
                  "type": "%s",
                  "data": {
                    "object": {
                      "id": "%s",
                      "object": "transfer",
                      "amount": 5000,
                      "currency": "inr",
                      "reversed": %s,
                      "amount_reversed": %d
                    }
                  }
                }
                """.formatted(eventId, type, transferId, reversed, reversed ? 5000 : 0);
    }

    private WalletLedgerEntry seedPayout(String transferId, PayoutStatus status) {
        User user = new User();
        user.setEmail("payout+" + UUID.randomUUID() + "@example.com");
        user.setPasswordHash(passwordEncoder.encode("Password123!"));
        user.setRole(UserRole.MENTOR);
        user.setUsername("wt" + UUID.randomUUID().toString().substring(0, 6));
        user.setFullName("Webhook Tester");
        user.setEnabled(true);
        user = userRepository.save(user);

        WalletLedgerEntry entry = new WalletLedgerEntry();
        entry.setUser(user);
        entry.setType(WalletTransactionType.WITHDRAWAL);
        entry.setAmount(new BigDecimal("-50.00"));
        entry.setBalanceAfter(new BigDecimal("50.00"));
        entry.setCurrency("INR");
        entry.setDescription("withdrawal");
        entry.setGatewayTransferId(transferId);
        entry.setPayoutStatus(status);
        return ledgerRepository.save(entry);
    }

    private WalletLedgerEntry reload(WalletLedgerEntry payout) {
        return ledgerRepository.findById(payout.getId()).orElseThrow();
    }

    private long reversalCount(WalletLedgerEntry payout) {
        return ledgerRepository
                .findByUserIdOrderByCreatedAtAscIdAsc(payout.getUser().getId()).stream()
                .filter(entry -> "PAYOUT_REVERSAL".equals(entry.getReferenceType())
                        && payout.getId().equals(entry.getReferenceId()))
                .count();
    }

    private BigDecimal latestBalance(WalletLedgerEntry payout) {
        return ledgerRepository.findFirstByUserIdOrderByCreatedAtDescIdDesc(payout.getUser().getId())
                .map(WalletLedgerEntry::getBalanceAfter)
                .orElse(BigDecimal.ZERO);
    }

    private static String razorpayAccountUpdatedBody(String eventId) {
        return """
                {
                  "entity": "event",
                  "account_id": "acc_test",
                  "event": "account.updated",
                  "contains": ["account"],
                  "payload": {
                    "account": {
                      "entity": {
                        "id": "acc_unknown_%s",
                        "entity": "account",
                        "payouts_enabled": true
                      }
                    }
                  },
                  "created_at": 1580461335
                }
                """.formatted(eventId);
    }

    private static String stripeSignature(String payload, String secret) throws Exception {
        long timestamp = System.currentTimeMillis() / 1000L;
        String signedPayload = timestamp + "." + payload;
        return "t=" + timestamp + ",v1=" + hmacHex(secret, signedPayload);
    }

    private static String hmacHex(String secret, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }
}
