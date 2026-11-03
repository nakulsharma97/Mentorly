package com.mentorly.payout;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentorly.common.ApiResponse;
import com.mentorly.payment.WebhookEventRepository;
import com.mentorly.payment.WebhookEvent;
import com.mentorly.payment.WebhookEventIdResolver;
import com.mentorly.user.User;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * REST controller for Razorpay Route / Linked Account mentor onboarding, payout status,
 * and payout webhook receiver.
 */
@RestController
@RequestMapping("/api/v1/mentor/razorpay-payout")
@RequiredArgsConstructor
public class RazorpayPayoutController {

    private static final Logger LOG = LoggerFactory.getLogger(RazorpayPayoutController.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final RazorpayRouteService razorpayRouteService;
    private final WebhookEventRepository webhookEventRepository;

    /**
     * Create a Razorpay Linked Account (if needed) and return an onboarding URL.
     */
    @PostMapping("/onboard")
    public ApiResponse<Map<String, String>> onboard(@AuthenticationPrincipal User currentUser) {
        String onboardingUrl = razorpayRouteService.createOnboardingLink(currentUser);
        return new ApiResponse<>("Razorpay onboarding link created", Map.of("url", onboardingUrl));
    }

    /**
     * Get current onboarding/payout status for the logged-in mentor.
     * Fetches live status from Razorpay Route API and syncs locally.
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> getStatus(@AuthenticationPrincipal User currentUser) {
        try {
            RazorpayLinkedAccount account = razorpayRouteService.getAccountStatus(currentUser);
            return new ApiResponse<>("Razorpay payout status fetched", Map.of(
                    "razorpayAccountId", account.getRazorpayAccountId(),
                    "referenceId", account.getReferenceId() != null ? account.getReferenceId() : "",
                    "onboardingStatus", account.getOnboardingStatus().name(),
                    "payoutsEnabled", account.isPayoutsEnabled(),
                    "activated", account.isActivated(),
                    "productConfigStatus", account.getProductConfigStatus() != null ? account.getProductConfigStatus() : "UNKNOWN",
                    "lastSyncedAt", account.getLastSyncedAt() != null ? account.getLastSyncedAt().toString() : null
            ));
        } catch (IllegalArgumentException e) {
            // No account exists yet — return ONBOARDING_REQUIRED state
            return new ApiResponse<>("No Razorpay payout account", Map.of(
                    "onboardingStatus", "ONBOARDING_REQUIRED",
                    "payoutsEnabled", false,
                    "activated", false
            ));
        }
    }

    /**
     * Razorpay payout webhook endpoint. Handles Route/transfer events.
     * Signature is verified using the payout-specific webhook secret.
     */
    @PostMapping("/webhook")
    public ApiResponse<String> handlePayoutWebhook(
            @RequestHeader(value = "x-razorpay-signature", required = false, defaultValue = "")
            String razorpaySignatureHeader,
            @RequestHeader(value = "X-Razorpay-Event-Id", required = false, defaultValue = "")
            String razorpayEventIdHeader,
            @RequestBody String rawBody) {

        // Verify signature with the payout webhook secret
        if (!razorpayRouteService.verifyWebhookSignature(rawBody, razorpaySignatureHeader)) {
            LOG.warn("Razorpay payout webhook signature verification FAILED — rejecting event");
            throw new IllegalArgumentException("Invalid webhook signature");
        }
        LOG.info("Razorpay payout webhook signature verified");

        // Parse payload
        Map<String, Object> payload;
        try {
            payload = OBJECT_MAPPER.readValue(rawBody, new TypeReference<>() { });
        } catch (Exception e) {
            LOG.warn("Failed to parse Razorpay payout webhook payload JSON", e);
            throw new IllegalArgumentException("Invalid webhook payload format");
        }

        // Extract event ID for deduplication using the shared resolver.
        // Razorpay sends the canonical event ID in the X-Razorpay-Event-Id header.
        String eventId = WebhookEventIdResolver.resolve(razorpayEventIdHeader, payload);

        // DB-backed deduplication — uses "razorpay" as gateway name for consistency
        if (eventId != null && !eventId.isBlank()) {
            int inserted = webhookEventRepository.insertIfAbsent(
                    "razorpay", eventId,
                    payload.get("event") instanceof String s ? s : "unknown",
                    OffsetDateTime.now());
            if (inserted == 0) {
                WebhookEvent existing = webhookEventRepository
                        .findByGatewayAndEventId("razorpay", eventId).orElse(null);
                if (existing == null || !"FAILED".equals(existing.getProcessingStatus())) {
                    LOG.info("Duplicate payout webhook event ignored: eventId={}", eventId);
                    return new ApiResponse<>("Duplicate event acknowledged", "duplicate");
                }
            }
        }

        // Extract event type
        String eventType = payload.get("event") instanceof String s ? s : "unknown";
        LOG.info("Processing Razorpay payout webhook: eventType={}, eventId={}", eventType, eventId);

        // Razorpay nests the affected object as
        // "payload": {"<entity>": {"entity": {...}}} — for example
        // "payload": {"transfer": {"entity": {...}}}.
        // Reference: https://razorpay.com/docs/webhooks/route (sample payloads).
        // "data" is kept as a fallback for locally generated payloads.
        Map<String, Object> transferData = extractEntity(payload, "transfer");
        Map<String, Object> accountData = extractEntity(payload, "account");

        try {
            switch (eventType) {
                case "transfer.processed":
                    if (transferData != null) {
                        razorpayRouteService.handleTransferPaid(transferData);
                    }
                    break;
                case "transfer.failed":
                    if (transferData != null) {
                        razorpayRouteService.handleTransferFailed(transferData);
                    }
                    break;
                case "account.updated":
                    if (accountData != null) {
                        razorpayRouteService.handleAccountUpdated(accountData);
                    }
                    break;
                default:
                    LOG.info("Ignoring unhandled Razorpay payout event: {}", eventType);
            }
            if (eventId != null && !eventId.isBlank()) {
                webhookEventRepository.markProcessed("razorpay", eventId, OffsetDateTime.now());
            }
        } catch (RuntimeException ex) {
            if (eventId != null && !eventId.isBlank()) {
                webhookEventRepository.markFailed("razorpay", eventId);
            }
            throw ex;
        }

        return new ApiResponse<>("Payout webhook processed", eventType);
    }

    /**
     * Pulls {@code payload.<entity>.entity} (Razorpay) out of an event body,
     * falling back to the legacy {@code data.<entity>.entity} shape.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractEntity(Map<String, Object> payload, String entityKey) {
        Object container = payload.get("payload");
        if (!(container instanceof Map<?, ?>)) {
            container = payload.get("data");
        }
        if (!(container instanceof Map<?, ?> containerMap)) {
            return null;
        }
        Object wrapper = containerMap.get(entityKey);
        if (wrapper instanceof Map<?, ?> wrapperMap && wrapperMap.get("entity") instanceof Map<?, ?> entity) {
            return (Map<String, Object>) entity;
        }
        return null;
    }
}
