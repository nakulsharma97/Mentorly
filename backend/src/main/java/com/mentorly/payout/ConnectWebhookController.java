package com.mentorly.payout;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mentorly.common.ApiResponse;
import com.mentorly.payment.WebhookEvent;
import com.mentorly.payment.WebhookEventIdResolver;
import com.mentorly.payment.WebhookEventRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Handles Stripe Connect webhook events — separate endpoint from the
 * regular payment webhooks because Connect events are signed with a
 * different webhook secret.
 */
@RestController
@RequestMapping("/api/v1/payments/webhook")
@RequiredArgsConstructor
public class ConnectWebhookController {

    private static final Logger LOG = LoggerFactory.getLogger(ConnectWebhookController.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final StripeConnectService stripeConnectService;
    private final WebhookEventRepository webhookEventRepository;

    /**
     * Stripe Connect webhook endpoint. Signature is verified using the
     * Connect-specific webhook secret (not the regular payment secret).
     */
    @PostMapping("/stripe-connect")
    public ApiResponse<String> handleConnectWebhook(
            @RequestHeader(value = "Stripe-Signature", required = false, defaultValue = "")
            String stripeSignatureHeader,
            @RequestBody String rawBody) {

        // Verify signature with Connect-specific secret
        if (!stripeConnectService.verifyConnectWebhookSignature(rawBody, stripeSignatureHeader)) {
            LOG.warn("Connect webhook signature verification FAILED — rejecting event");
            throw new IllegalArgumentException("Invalid webhook signature");
        }
        LOG.info("Connect webhook signature verified");

        // Parse payload
        Map<String, Object> payload;
        try {
            payload = OBJECT_MAPPER.readValue(rawBody, new TypeReference<>() { });
        } catch (Exception e) {
            LOG.warn("Failed to parse Connect webhook payload JSON", e);
            throw new IllegalArgumentException("Invalid webhook payload format");
        }

        String eventType = payload.get("type") instanceof String s ? s : "unknown";
        LOG.info("Processing Connect webhook: eventType={}", eventType);
        String eventId = WebhookEventIdResolver.resolve(null, payload);
        if (eventId != null && !eventId.isBlank()) {
            int inserted = webhookEventRepository.insertIfAbsent(
                    "stripe-connect", eventId, eventType, java.time.OffsetDateTime.now());
            if (inserted == 0) {
                WebhookEvent existing = webhookEventRepository
                        .findByGatewayAndEventId("stripe-connect", eventId).orElse(null);
                if (existing == null || !"FAILED".equals(existing.getProcessingStatus())) {
                    return new ApiResponse<>("Duplicate event acknowledged", "duplicate");
                }
            }
        }

        Object dataObj = payload.get("data");
        Map<String, Object> eventData = extractEventData(dataObj);
        try {
            // Stripe Transfer events are transfer.created, transfer.reversed and
            // transfer.updated. There is no transfer.paid or transfer.failed —
            // payout.paid/payout.failed belong to Payout objects (bank payouts
            // from a connected account), not to platform -> mentor transfers.
            // https://docs.stripe.com/api/events/types
            switch (eventType) {
                case "account.updated" -> stripeConnectService.handleAccountUpdated(eventData);
                case "transfer.created" -> stripeConnectService.handleTransferPaid(eventData);
                case "transfer.reversed" -> stripeConnectService.handleTransferFailed(eventData);
                default -> LOG.info("Ignoring unhandled Connect event: {}", eventType);
            }
            if (eventId != null && !eventId.isBlank()) {
                webhookEventRepository.markProcessed("stripe-connect", eventId,
                        java.time.OffsetDateTime.now());
            }
        } catch (RuntimeException ex) {
            if (eventId != null && !eventId.isBlank()) {
                webhookEventRepository.markFailed("stripe-connect", eventId);
            }
            throw ex;
        }

        return new ApiResponse<>("Connect webhook processed", eventType);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractEventData(Object dataObj) {
        if (!(dataObj instanceof Map<?, ?> dm)) {
            return null;
        }
        Object inner = dm.containsKey("object") ? dm.get("object") : dm;
        return inner instanceof Map ? (Map<String, Object>) inner : null;
    }
}
