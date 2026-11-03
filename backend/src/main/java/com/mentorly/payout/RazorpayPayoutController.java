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

        // Extract the nested event data (transfer object)
        Object dataObj = payload.get("data");
        Map<String, Object> eventData = null;
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object entityObj = dataMap.get("entity");
            if (entityObj instanceof Map<?, ?> entityMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> casted = (Map<String, Object>) entityMap;
                eventData = casted;
            }
        }

        // Also handle account.updated events (nested differently)
        if (eventData == null && dataObj instanceof Map<?, ?> dataMap) {
            Object paymentObj = dataMap.get("transfer");
            if (paymentObj instanceof Map<?, ?> transferMap) {
                Object entityObj = transferMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> casted = (Map<String, Object>) entityMap;
                    eventData = casted;
                }
            }
        }

        try {
            switch (eventType) {
                case "transfer.processed":
                    if (eventData != null) {
                        razorpayRouteService.handleTransferPaid(eventData);
                    }
                    break;
                case "transfer.failed":
                    if (eventData != null) {
                        razorpayRouteService.handleTransferFailed(eventData);
                    }
                    break;
                case "account.updated":
                    Object accountDataObj = payload.get("data");
                    if (accountDataObj instanceof Map<?, ?> dm
                            && dm.get("entity") instanceof Map<?, ?> entityMap) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> accountEvent = (Map<String, Object>) entityMap;
                        razorpayRouteService.handleAccountUpdated(accountEvent);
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
}
