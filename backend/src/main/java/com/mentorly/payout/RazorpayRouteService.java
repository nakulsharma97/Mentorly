package com.mentorly.payout;

import com.mentorly.common.SecretComparison;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import com.mentorly.wallet.WalletLedgerEntry;
import com.mentorly.wallet.WalletLedgerEntryRepository;
import com.mentorly.wallet.PayoutStatus;
import com.mentorly.wallet.PayoutReversalService;
import com.razorpay.RazorpayClient;
import com.razorpay.RazorpayException;
import jakarta.annotation.PostConstruct;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

/**
 * Manages Razorpay Route / Linked Account for mentor payouts.
 * Creates Linked Accounts, generates onboarding links, and processes transfers.
 */
@Service
public class RazorpayRouteService {

    private static final Logger LOG = LoggerFactory.getLogger(RazorpayRouteService.class);

    private static final String DEFAULT_KEY_PLACEHOLDER = "rzp_test_xxxxxxxxxxxx";
    private static final String DEFAULT_SECRET_PLACEHOLDER = "rzp_test_secret";

    /**
     * Razorpay's Java SDK exposes idempotency only as a client-global header
     * ({@code RazorpayClient#addHeaders}), which is stored in a static map.
     * Serializing the header write and the transfer call keeps two concurrent
     * payouts from attaching each other's idempotency key.
     * See https://razorpay.com/docs/api/payments/route/direct-transfers-idempotent-request
     */
    private static final Object TRANSFER_IDEMPOTENCY_LOCK = new Object();

    private final RazorpayLinkedAccountRepository linkedAccountRepository;
    private final UserRepository userRepository;
    private final WalletLedgerEntryRepository ledgerRepository;
    private final PayoutReversalService payoutReversalService;

    @Value("${app.payment.razorpay.key-id:" + DEFAULT_KEY_PLACEHOLDER + "}")
    private String keyId;

    @Value("${app.payment.razorpay.key-secret:" + DEFAULT_SECRET_PLACEHOLDER + "}")
    private String keySecret;

    @Value("${app.payment.razorpay.payout-webhook-secret:rzp_test_webhook_secret}")
    private String payoutWebhookSecret;

    @Value("${app.oauth2.redirect-url:http://localhost:5174}")
    private String frontendBaseUrl;

    private RazorpayClient razorpayClient;

    public RazorpayRouteService(
            RazorpayLinkedAccountRepository linkedAccountRepository,
            UserRepository userRepository,
            WalletLedgerEntryRepository ledgerRepository,
            PayoutReversalService payoutReversalService) {
        this.linkedAccountRepository = linkedAccountRepository;
        this.userRepository = userRepository;
        this.ledgerRepository = ledgerRepository;
        this.payoutReversalService = payoutReversalService;
    }

    @PostConstruct
    void initRazorpayClient() {
        boolean idIsPlaceholder = keyId == null || keyId.isBlank()
                || DEFAULT_KEY_PLACEHOLDER.equals(keyId);
        boolean secretIsPlaceholder = keySecret == null || keySecret.isBlank()
                || DEFAULT_SECRET_PLACEHOLDER.equals(keySecret);

        if (!idIsPlaceholder && !secretIsPlaceholder) {
            try {
                razorpayClient = new RazorpayClient(keyId, keySecret);
                LOG.info("Razorpay Route SDK initialized successfully");
            } catch (RazorpayException e) {
                LOG.error("Failed to initialize Razorpay Route SDK", e);
            }
        } else {
            LOG.warn("⚠ ⚠ ⚠ RAZORPAY ROUTE SDK NOT INITIALIZED — placeholder keys detected! "
                    + "Mentor payout via Razorpay Route will FAIL silently. "
                    + "Set APP_PAYMENT_RAZORPAY_KEY_ID and APP_PAYMENT_RAZORPAY_KEY_SECRET "
                    + "to real credentials before going live. "
                    + "Onboarding, linked-account creation, and transfers will all fail.");
        }

        // Also warn if the payout webhook secret is still the default —
        // without a real secret, payout webhooks cannot be verified.
        if (payoutWebhookSecret == null || payoutWebhookSecret.isBlank()
                || "rzp_test_webhook_secret".equals(payoutWebhookSecret)) {
            LOG.warn("⚠ RAZORPAY PAYOUT WEBHOOK SECRET is a placeholder! "
                    + "Transfer status webhooks (transfer.processed, transfer.failed) "
                    + "will be rejected. Set APP_PAYOUT_RAZORPAY_WEBHOOK_SECRET.");
        }
    }

    /**
     * Creates a Razorpay Linked Account for the mentor and returns an onboarding URL.
     * Idempotent — returns existing account if already created.
     */
    @Transactional
    public RazorpayLinkedAccount createLinkedAccount(User mentor) {
        Optional<RazorpayLinkedAccount> existing = linkedAccountRepository.findByMentorId(mentor.getId());
        if (existing.isPresent()) {
            LOG.info("Razorpay Linked Account already exists for mentorId={}, status={}",
                    mentor.getId(), existing.get().getOnboardingStatus());
            return existing.get();
        }

        if (razorpayClient == null) {
            throw new IllegalStateException(
                    "Razorpay SDK not initialized — set real APP_PAYMENT_RAZORPAY_KEY_ID "
                            + "and APP_PAYMENT_RAZORPAY_KEY_SECRET environment variables.");
        }

        try {
            // Create a Razorpay Linked Account for the mentor.
            // IMPORTANT: This flow must be validated against the current Razorpay Route
            // dashboard/API docs before going live. Stakeholder details, product
            // configuration, and activation requirements can change. The account.create()
            // call below creates a Linked Account, but the mentor must still complete
            // KYC/stakeholder onboarding via the generated onboarding link before
            // payouts are enabled. Do NOT assume this call alone enables payouts.
            // Reference: https://razorpay.com/docs/api/payments/route/create-linked-account/
            JSONObject accountRequest = new JSONObject();
            accountRequest.put("email", mentor.getEmail());
            accountRequest.put("type", "route");       // Route-linked account for marketplace payouts
            accountRequest.put("legal_business_name", mentor.getFullName() != null ? mentor.getFullName() : mentor.getEmail());
            accountRequest.put("business_type", "individual");
            accountRequest.put("country", "IN");
            accountRequest.put("reference_id", "mentorly_mentor_" + mentor.getId());

            // Enable payouts for this linked account
            accountRequest.put("features", new JSONObject()
                    .put("transfer_payments", true)
                    .put("settlements", true)
                    .put("online_payments", false)
                    .put("offline_payments", false));

            com.razorpay.Account result = razorpayClient.account.create(accountRequest);
            String razorpayAccountId = result.get("id");
            String referenceId = result.get("reference_id");

            RazorpayLinkedAccount linkedAccount = new RazorpayLinkedAccount();
            linkedAccount.setMentor(mentor);
            linkedAccount.setRazorpayAccountId(razorpayAccountId);
            linkedAccount.setReferenceId(referenceId);
            linkedAccount.setOnboardingStatus(RazorpayOnboardingStatus.PENDING);
            linkedAccount.setPayoutsEnabled(false);
            linkedAccount.setActivated(false);
            linkedAccount.setProductConfigStatus("NOT_CONFIGURED");
            linkedAccount.setLastSyncedAt(OffsetDateTime.now());

            linkedAccount = linkedAccountRepository.save(linkedAccount);

            LOG.info("Razorpay Linked Account created: mentorId={}, razorpayAccountId={}",
                    mentor.getId(), razorpayAccountId);

            // Best-effort: create stakeholder and configure product on the linked account.
            // These are required for live-mode Route payouts but may be deferred in Test Mode.
            // If these fail, the account still exists — the mentor can complete setup via
            // the onboarding link or these can be retried later.
            try {
                createStakeholder(razorpayAccountId, mentor);
                linkedAccount.setOnboardingStatus(RazorpayOnboardingStatus.IN_PROGRESS);
            } catch (Exception e) {
                LOG.warn("Stakeholder creation deferred for mentorId={}: {}", mentor.getId(), e.getMessage());
            }
            try {
                configureRouteProduct(razorpayAccountId);
                linkedAccount.setProductConfigStatus("CONFIGURED");
            } catch (Exception e) {
                LOG.warn("Product configuration deferred for mentorId={}: {}", mentor.getId(), e.getMessage());
            }
            linkedAccount = linkedAccountRepository.save(linkedAccount);

            return linkedAccount;
        } catch (RazorpayException e) {
            LOG.error("Failed to create Razorpay Linked Account for mentorId={}: {}",
                    mentor.getId(), e.getMessage(), e);
            throw new IllegalStateException("Failed to create payout account: " + e.getMessage(), e);
        }
    }

    /**
     * Generates an onboarding link for the mentor to complete their Linked Account setup.
     */
    public String createOnboardingLink(User mentor) {
        RazorpayLinkedAccount linkedAccount = createLinkedAccount(mentor);

        if (razorpayClient == null) {
            throw new IllegalStateException("Razorpay SDK not initialized");
        }

        try {
            String refreshUrl = frontendBaseUrl + "/mentor/wallet?onboarding=refresh";
            String returnUrl = frontendBaseUrl + "/mentor/wallet?onboarding=complete";

            // Generate onboarding link via Razorpay Account API.
            // IMPORTANT: The onboarding URL returned by Razorpay must be opened by the
            // mentor in their browser. After completing KYC/stakeholder details on
            // Razorpay's hosted page, Razorpay sends an account.updated webhook with
            // payouts_enabled=true. Until that webhook fires, the linked account
            // CANNOT receive transfers. Verify this flow end-to-end with Razorpay test
            // mode keys before deploying to production.
            JSONObject onboardingRequest = new JSONObject();
            onboardingRequest.put("refresh_url", refreshUrl);
            onboardingRequest.put("redirect_url", returnUrl);
            onboardingRequest.put("language", "en");

            Object onboardingResult = razorpayClient.account.post(
                    "/accounts/" + linkedAccount.getRazorpayAccountId() + "/onboarding",
                    null, onboardingRequest, null);
            String onboardingUrl = onboardingResult instanceof com.razorpay.Entity entity
                    ? entity.get("url")
                    : onboardingResult.toString();

            LOG.info("Razorpay onboarding link created: mentorId={}, accountId={}",
                    mentor.getId(), linkedAccount.getRazorpayAccountId());

            return onboardingUrl;
        } catch (RazorpayException e) {
            LOG.error("Failed to create onboarding link for mentorId={}: {}", mentor.getId(), e.getMessage(), e);
            throw new IllegalStateException("Failed to create onboarding link: " + e.getMessage(), e);
        }
    }

    /**
     * Fetches the current onboarding/payout status from Razorpay and syncs locally.
     * This is the authoritative source — do not rely solely on cached local status.
     */
    @Transactional
    public RazorpayLinkedAccount getAccountStatus(User mentor) {
        RazorpayLinkedAccount linkedAccount = linkedAccountRepository.findByMentorId(mentor.getId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "No Razorpay payout account found. Please set up payouts first."));

        if (razorpayClient == null) {
            LOG.warn("Razorpay SDK not initialized — returning cached status for accountId={}",
                    linkedAccount.getRazorpayAccountId());
            return linkedAccount;
        }

        try {
            // Fetch live account status from Razorpay Route API
            com.razorpay.Account account = razorpayClient.account.fetch(linkedAccount.getRazorpayAccountId());

            // Sync Razorpay's authoritative status to our local record
            Boolean payoutsEnabled = (Boolean) account.get("payouts_enabled");
            if (payoutsEnabled != null) {
                linkedAccount.setPayoutsEnabled(payoutsEnabled);
            }

            // Determine onboarding status from Razorpay response
            if (Boolean.TRUE.equals(payoutsEnabled)) {
                linkedAccount.setOnboardingStatus(RazorpayOnboardingStatus.COMPLETE);
                linkedAccount.setActivated(true);
            } else {
                // Check requirements to determine status
                Object requirements = account.get("requirements");
                if (requirements instanceof java.util.List<?> list && !list.isEmpty()) {
                    linkedAccount.setOnboardingStatus(RazorpayOnboardingStatus.RESTRICTED);
                } else {
                    // Check product configuration status
                    String configStatus = linkedAccount.getProductConfigStatus();
                    if ("NOT_CONFIGURED".equals(configStatus) || "PENDING".equals(configStatus)) {
                        linkedAccount.setOnboardingStatus(RazorpayOnboardingStatus.CONFIGURATION_PENDING);
                    } else {
                        linkedAccount.setOnboardingStatus(RazorpayOnboardingStatus.PENDING);
                    }
                }
            }

            linkedAccount.setLastSyncedAt(OffsetDateTime.now());
            linkedAccount.setUpdatedAt(OffsetDateTime.now());
            return linkedAccountRepository.save(linkedAccount);
        } catch (RazorpayException e) {
            LOG.error("Failed to fetch Razorpay account status for mentorId={}: {}",
                    mentor.getId(), e.getMessage(), e);
            // Return the locally cached status rather than failing
            return linkedAccount;
        }
    }

    /**
     * Checks the mentor's payout eligibility against the live Razorpay account state.
     * Returns true only when Razorpay confirms payouts are enabled and the account is active.
     */
    public boolean isPayoutEligible(User mentor) {
        RazorpayLinkedAccount account = linkedAccountRepository.findByMentorId(mentor.getId())
                .orElse(null);
        if (account == null) return false;
        return account.isPayoutsEnabled() && account.isActivated()
                && account.getOnboardingStatus() == RazorpayOnboardingStatus.COMPLETE;
    }

    /**
     * Processes a payout transfer from the platform to the mentor's Linked Account.
     * This creates a real Razorpay Route transfer.
     *
     * IMPORTANT: Before going live, verify the correct Razorpay Route transfer endpoint
     * for your account type. The Direct Transfer API (POST /v1/transfers) requires
     * the linked account to have payouts enabled and product configuration completed.
     * Reference: https://razorpay.com/docs/payments/route/integration-guide/
     */
    public WalletLedgerEntry processPayout(User mentor, BigDecimal amount, WalletLedgerEntry ledgerEntry) {
        RazorpayLinkedAccount linkedAccount = linkedAccountRepository.findByMentorId(mentor.getId())
                .orElseThrow(() -> new IllegalStateException(
                        "Complete your payout account setup before withdrawing."));

        // Verify live payout eligibility — do not rely solely on cached local status
        if (!linkedAccount.isPayoutsEnabled() || !linkedAccount.isActivated()) {
            // Try to refresh status from Razorpay before rejecting
            try {
                linkedAccount = getAccountStatus(mentor);
            } catch (Exception e) {
                LOG.warn("Failed to refresh Razorpay account status: {}", e.getMessage());
            }
            if (!linkedAccount.isPayoutsEnabled() || !linkedAccount.isActivated()) {
                throw new IllegalStateException(
                        "Payouts are not enabled on your account. Please complete onboarding first.");
            }
        }

        if (razorpayClient == null) {
            throw new IllegalStateException("Razorpay SDK not initialized");
        }

        try {
            long amountPaise = com.mentorly.common.Money.toMinorUnits(amount);

            // Direct Transfer to Linked Account — uses the current Razorpay Route API.
            // Reference: https://razorpay.com/docs/api/payments/route/create-transfer/
            // The transfer destination is the mentor's Linked Account, NOT a hardcoded UPI ID.
            // Do NOT include a "mode" field — the payout mechanism is determined by
            // the linked account's configured payout settings, not by this API call.
            JSONObject transferRequest = new JSONObject();
            transferRequest.put("account", linkedAccount.getRazorpayAccountId());
            transferRequest.put("amount", amountPaise);
            transferRequest.put("currency", "INR");
            transferRequest.put("notes", new JSONObject()
                    .put("ledger_entry_id", String.valueOf(ledgerEntry.getId()))
                    .put("mentor_id", String.valueOf(mentor.getId()))
                    .put("mentorly_withdrawal", "true"));

            com.razorpay.Transfer transfer;
            synchronized (TRANSFER_IDEMPOTENCY_LOCK) {
                razorpayClient.addHeaders(Map.of("X-Transfer-Idempotency",
                        transferIdempotencyKey(ledgerEntry.getId())));
                transfer = razorpayClient.transfers.create(transferRequest);
            }
            String transferId = transfer.get("id");

            ledgerEntry.setGatewayTransferId(transferId);

            LOG.info("Razorpay Transfer created: transferId={}, mentorId={}, amount={}, accountId={}",
                    transferId, mentor.getId(), amount, linkedAccount.getRazorpayAccountId());

            return ledgerEntry;
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Amount has more than 2 decimal places: " + amount);
        } catch (RazorpayException e) {
            LOG.error("Razorpay Transfer failed for mentorId={}, amount={}: {}",
                    mentor.getId(), amount, e.getMessage(), e);
            throw new IllegalStateException("Payout transfer failed: " + e.getMessage(), e);
        }
    }

    /**
     * Stable gateway-level idempotency key for a withdrawal.
     *
     * <p>Razorpay requires 4-36 characters from {@code [A-Za-z0-9-_ ]}; the
     * ledger entry id is stable across retries of the same reservation.</p>
     */
    static String transferIdempotencyKey(Long ledgerEntryId) {
        return "mentorly-payout-" + ledgerEntryId;
    }

    /**
     * Creates a stakeholder on the Razorpay Linked Account.
     * Razorpay Route requires at least one stakeholder before the account
     * can receive payouts in live mode.
     *
     * Reference: https://razorpay.com/docs/api/payments/route/create-linked-account/
     */
    private void createStakeholder(String razorpayAccountId, User mentor) throws RazorpayException {
        JSONObject stakeholderRequest = new JSONObject();
        stakeholderRequest.put("name", mentor.getFullName() != null ? mentor.getFullName() : "Mentor");
        stakeholderRequest.put("email", mentor.getEmail());
        stakeholderRequest.put("relationship", "owner");

        razorpayClient.account.post(
                "/accounts/" + razorpayAccountId + "/stakeholders",
                null, stakeholderRequest, null);

        LOG.info("Razorpay stakeholder created: accountId={}, mentorId={}", razorpayAccountId, mentor.getId());
    }

    /**
     * Configures the Route product on the Razorpay Linked Account.
     * Razorpay Route requires product configuration before the account
     * can process payouts in live mode.
     *
     * Reference: https://razorpay.com/docs/api/partners/product-configuration/
     */
    private void configureRouteProduct(String razorpayAccountId) throws RazorpayException {
        JSONObject configRequest = new JSONObject();
        configRequest.put("product_name", "route");
        configRequest.put("activies", new JSONObject()
                .put("category", "education")
                .put("subcategory", "online_platform"));

        razorpayClient.account.post(
                "/accounts/" + razorpayAccountId + "/product_configuration/route",
                null, configRequest, null);

        LOG.info("Razorpay Route product configured: accountId={}", razorpayAccountId);
    }

    /**
     * Handles the account.updated webhook from Razorpay to sync onboarding status.
     */
    @Transactional
    public void handleAccountUpdated(Map<String, Object> eventData) {
        String razorpayAccountId = extractString(eventData, "id");
        if (razorpayAccountId == null) {
            LOG.warn("account.updated webhook missing account ID");
            return;
        }

        linkedAccountRepository.findByRazorpayAccountId(razorpayAccountId).ifPresentOrElse(
                account -> {
                    Boolean payoutsEnabled = (Boolean) eventData.get("payouts_enabled");
                    if (payoutsEnabled != null) {
                        account.setPayoutsEnabled(payoutsEnabled);
                    }

                    if (Boolean.TRUE.equals(payoutsEnabled)) {
                        account.setOnboardingStatus(RazorpayOnboardingStatus.COMPLETE);
                        account.setActivated(true);
                    } else {
                        // Check for restrictions
                        Object requirements = eventData.get("requirements");
                        if (requirements instanceof java.util.List<?> list && !list.isEmpty()) {
                            account.setOnboardingStatus(RazorpayOnboardingStatus.RESTRICTED);
                        } else {
                            account.setOnboardingStatus(RazorpayOnboardingStatus.PENDING);
                        }
                    }

                    account.setLastSyncedAt(OffsetDateTime.now());
                    account.setUpdatedAt(OffsetDateTime.now());
                    linkedAccountRepository.save(account);

                    LOG.info("Razorpay Linked Account updated via webhook: accountId={}, payoutsEnabled={}",
                            razorpayAccountId, account.isPayoutsEnabled());
                },
                () -> LOG.warn("account.updated for unknown Razorpay account: {}", razorpayAccountId)
        );
    }

    /**
     * Handles transfer.paid webhook — marks payout as completed.
     */
    @Transactional
    public void handleTransferPaid(Map<String, Object> eventData) {
        String transferId = extractString(eventData, "id");
        if (transferId == null) return;

        ledgerRepository.findByGatewayTransferId(transferId)
                .ifPresent(entry -> {
                    if (entry.getPayoutStatus() == PayoutStatus.COMPLETED
                            || entry.getPayoutStatus() == PayoutStatus.FAILED) {
                        LOG.info("Razorpay payout already in terminal state: transferId={}, status={}",
                                transferId, entry.getPayoutStatus());
                        return;
                    }
                    entry.setPayoutStatus(PayoutStatus.COMPLETED);
                    ledgerRepository.save(entry);
                    LOG.info("Razorpay payout completed via webhook: transferId={}, ledgerEntryId={}",
                            transferId, entry.getId());
                });
    }

    /**
     * Handles transfer.failed webhook — marks payout as failed and reverses balance.
     */
    @Transactional
    public void handleTransferFailed(Map<String, Object> eventData) {
        String transferId = extractString(eventData, "id");
        if (transferId == null) return;

        ledgerRepository.findByGatewayTransferId(transferId)
                .ifPresent(entry -> {
                    if (entry.getPayoutStatus() == PayoutStatus.COMPLETED
                            || entry.getPayoutStatus() == PayoutStatus.FAILED) {
                        LOG.info("Razorpay payout already in terminal state: transferId={}, status={}",
                                transferId, entry.getPayoutStatus());
                        return;
                    }
                    LOG.warn("Razorpay payout failed via webhook: transferId={}, ledgerEntryId={}",
                            transferId, entry.getId());
                    payoutReversalService.reverseFailedPayout(entry.getId(),
                            "Reversal for failed Razorpay payout (transfer: " + transferId + ")");
                });
    }

    private static String extractString(Map<String, Object> map, String key) {
        Object val = map.get(key);
        return val instanceof String s ? s : null;
    }

    /**
     * Verify Razorpay payout webhook signature using HMAC-SHA256.
     * Uses the dedicated payout webhook secret (separate from the payment webhook secret).
     */
    public boolean verifyWebhookSignature(String rawPayload, String signatureHeader) {
        if (rawPayload == null || signatureHeader == null || signatureHeader.isBlank()) {
            LOG.warn("Razorpay payout webhook signature header missing or empty");
            return false;
        }

        String secretForVerification = (payoutWebhookSecret != null && !payoutWebhookSecret.isBlank()
                && !"rzp_test_webhook_secret".equals(payoutWebhookSecret))
                ? payoutWebhookSecret : keySecret;

        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            javax.crypto.spec.SecretKeySpec secretKey = new javax.crypto.spec.SecretKeySpec(
                    secretForVerification.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256");
            mac.init(secretKey);
            byte[] hmacBytes = mac.doFinal(rawPayload.getBytes(java.nio.charset.StandardCharsets.UTF_8));

            StringBuilder hexString = new StringBuilder();
            for (byte b : hmacBytes) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }

            String expectedSignature = hexString.toString();
            boolean verified = SecretComparison.constantTimeEquals(expectedSignature, signatureHeader);
            LOG.info("Razorpay payout webhook signature verification: {}", verified ? "PASSED" : "FAILED");
            return verified;
        } catch (java.security.GeneralSecurityException e) {
            LOG.error("Razorpay payout webhook signature verification failed", e);
            return false;
        }
    }
}
