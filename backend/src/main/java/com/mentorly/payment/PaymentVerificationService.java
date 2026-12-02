package com.mentorly.payment;

import com.mentorly.common.exception.ResourceNotFoundException;
import com.mentorly.notification.NotificationService;
import com.mentorly.user.User;
import com.mentorly.wallet.WalletTopUpService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.Map;

/**
 * Handles payment verification callbacks from external payment gateways.
 * Processes webhook events and idempotency-safe payment confirmations.
 */
@Service
@RequiredArgsConstructor
public class PaymentVerificationService {

    private static final Logger LOG = LoggerFactory.getLogger(PaymentVerificationService.class);

    private final PaymentService paymentService;
    private final PaymentRepository paymentRepository;
    private final WebhookEventRepository webhookEventRepository;
    private final NotificationService notificationService;
    @Lazy
    private final WalletTopUpService walletTopUpService;

    /**
     * Process a payment verification callback (from frontend redirect or webhook).
     *
     * @param paymentId        Internal payment ID
     * @param gatewayPaymentId Payment ID from the gateway (e.g. Razorpay
     *                         payment_id)
     * @param signature        Signature/hmac from gateway for verification
     * @param extraParams      Additional gateway-specific parameters
     * @param currentUser      Authenticated caller — must be the learner who paid
     *                         (or an admin), otherwise access is denied (IDOR
     *                         prevention).
     * @return Verified payment entity
     */
    @Transactional
    public Payment verifyPayment(Long paymentId, String gatewayPaymentId, String signature,
            Map<String, String> extraParams, User currentUser) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));
        paymentService.assertPaymentAccess(payment, currentUser);

        Payment verified = paymentService.verifyAndCompletePayment(paymentId, gatewayPaymentId, signature, extraParams);

        if (verified.getStatus() == PaymentStatus.ESCROWED) {
            notifyPaymentSuccess(verified);
            LOG.info("Payment verification callback succeeded: paymentId={}, gatewayPaymentId={}",
                    paymentId, gatewayPaymentId);
        } else {
            LOG.warn("Payment verification callback failed: paymentId={}, gatewayPaymentId={}, status={}",
                    paymentId, gatewayPaymentId, verified.getStatus());
        }

        return verified;
    }

    /**
     * Process a gateway webhook event (e.g. payment.captured, payment.failed).
     * Also handles wallet top-up webhooks by checking the orderId prefix.
     * Uses idempotent event processing to prevent duplicate side effects.
     *
     * @param gatewaySlug      gateway identifier ("razorpay", "stripe")
     * @param eventType        event type string
     * @param gatewayPaymentId gateway payment ID from the webhook payload
     * @param eventData        parsed webhook payload
     * @param headerEventId    event ID from X-Razorpay-Event-Id header (nullable)
     */
    @Transactional
    public Payment processWebhookEvent(String gatewaySlug, String eventType, String gatewayPaymentId,
            Map<String, Object> eventData, String headerEventId) {
        // Use shared resolver for consistent event ID extraction across
        // payment and payout webhooks.
        String eventId = WebhookEventIdResolver.resolve(headerEventId, eventData);
        LOG.info("Processing webhook: gateway={}, eventType={}, gatewayPaymentId={}, eventId={}",
                gatewaySlug, eventType, gatewayPaymentId, eventId);

        // Only a PROCESSED event is a duplicate. FAILED (processing error, or the
        // payment was not yet visible) and PROCESSING (left behind by a crash) rows
        // are reclaimed, so a provider retry is actually processed instead of being
        // discarded forever.
        if (eventId != null && !eventId.isBlank()) {
            int inserted = webhookEventRepository.insertIfAbsent(
                    gatewaySlug,
                    eventId,
                    eventType,
                    java.time.OffsetDateTime.now()
            );

            if (inserted == 0 && webhookEventRepository.reopenUnfinishedEvent(
                    gatewaySlug, eventId, java.time.OffsetDateTime.now()) == 0) {
                LOG.info("Duplicate webhook event ignored (already PROCESSED): gateway={}, eventId={}",
                        gatewaySlug, eventId);
                return null;
            }
        }

        String internalOrderId = extractOrderIdFromMetadata(eventData);
        if (internalOrderId == null) {
            internalOrderId = extractOrderIdFromRazorpayNotes(eventData);
        }

        if (internalOrderId != null && internalOrderId.startsWith("TOPUP_")) {
            try {
                if (isTopUpSuccessEvent(gatewaySlug, eventType)) {
                    walletTopUpService.handleWebhook(
                            gatewaySlug,
                            eventType,
                            internalOrderId,
                            extractGatewayOrderId(eventData),
                            extractWebhookPaymentId(eventData),
                            extractWebhookAmount(eventData),
                            extractWebhookCurrency(eventData));
                } else if (isPaymentFailureEvent(eventType)) {
                    walletTopUpService.handleFailureWebhook(gatewaySlug, internalOrderId);
                }
            } catch (RuntimeException ex) {
                // Never swallow this: mark the event FAILED in its own transaction so
                // the gateway's retry is processed, then surface the failure.
                LOG.error("Wallet top-up webhook processing failed: gateway={}, eventType={}, orderId={}, eventId={}",
                        gatewaySlug, eventType, internalOrderId, eventId, ex);
                if (eventId != null && !eventId.isBlank()) {
                    webhookEventRepository.markFailed(gatewaySlug, eventId);
                }
                throw ex;
            }
            markWebhookProcessed(gatewaySlug, eventId);
            return null;
        }

        // Events may identify a payment by its gateway ID, gateway order ID,
        // or Mentorly's internal order ID (Stripe metadata).
        if (gatewayPaymentId == null || gatewayPaymentId.isBlank()) {
            gatewayPaymentId = extractWebhookPaymentId(eventData);
        }

        Payment payment = gatewayPaymentId == null || gatewayPaymentId.isBlank()
                ? null : paymentRepository.findByPaymentId(gatewayPaymentId).orElse(null);
        if (payment == null) {
            String gatewayOrderId = extractGatewayOrderId(eventData);
            if (gatewayOrderId != null) {
                payment = paymentRepository.findByGatewayOrderId(gatewayOrderId).orElse(null);
                if (payment == null) {
                    payment = paymentRepository.findByOrderId(gatewayOrderId).orElse(null);
                }
            }
        }
        if (payment == null && internalOrderId != null) {
            payment = paymentRepository.findByOrderId(internalOrderId).orElse(null);
        }
        if (payment == null) {
            LOG.warn("Payment not found for webhook: gateway={}, eventType={}, gatewayPaymentId={}",
                    gatewaySlug, eventType, gatewayPaymentId);
            markWebhookFailed(gatewaySlug, eventId);
            return null;
        }
        payment = paymentRepository.findByIdWithLock(payment.getId()).orElse(payment);

        // A webhook that only carried the gateway order id must still record the
        // gateway payment id, so later events and status polling can find this row.
        if ((payment.getPaymentId() == null || payment.getPaymentId().isBlank())
                && gatewayPaymentId != null && !gatewayPaymentId.isBlank()) {
            payment.setPaymentId(gatewayPaymentId);
        }

        // Never allow an out-of-order failure event to downgrade captured,
        // released, completed, or refunded money.
        if (PaymentStatus.isTerminal(payment.getStatus())) {
            LOG.info("Webhook idempotent skip: paymentId={}, status={}, eventType={}",
                    payment.getId(), payment.getStatus(), eventType);
            markWebhookProcessed(gatewaySlug, eventId);
            return payment;
        }

        switch (eventType) {
            // Razorpay payment events
            case "payment.captured":
            case "payment.authorized":
                // Stripe payment events
            case "charge.captured":
            case "payment_intent.succeeded":
                if (payment.getStatus() == PaymentStatus.INITIATED
                        || payment.getStatus() == PaymentStatus.FAILED
                        || payment.getStatus() == PaymentStatus.PENDING) {
                    if (gatewayPaymentId != null && !gatewayPaymentId.isBlank()) {
                        payment.setPaymentId(gatewayPaymentId);
                    }
                    payment.setStatus(PaymentStatus.ESCROWED);
                    Payment saved = paymentRepository.save(payment);
                    notifyPaymentSuccess(saved);
                    markWebhookProcessed(gatewaySlug, eventId);
                    LOG.info("Webhook payment captured: paymentId={}, eventType={}",
                            saved.getId(), eventType);
                    return saved;
                }
                break;

            case "payment.failed":
            case "payment.expired":
            case "charge.failed":
            case "payment_intent.payment_failed":
                // A failure may only move a payment that was never captured. An
                // ESCROWED/RELEASED/COMPLETED/REFUNDED payment is already handled by
                // the terminal guard above; this keeps PENDING/FAILED untouched too.
                if (payment.getStatus() != PaymentStatus.INITIATED) {
                    markWebhookProcessed(gatewaySlug, eventId);
                    return payment;
                }
                payment.setStatus(PaymentStatus.FAILED);
                Payment saved = paymentRepository.save(payment);
                markWebhookProcessed(gatewaySlug, eventId);
                LOG.warn("Webhook payment failed: paymentId={}, eventType={}",
                        saved.getId(), eventType);
                return saved;

            default:
                LOG.info("Unhandled webhook event type: {} for gateway {}", eventType, gatewaySlug);
        }

        markWebhookProcessed(gatewaySlug, eventId);
        return payment;
    }

    /**
     * Mark a webhook event as processed in the database.
     */
    private void markWebhookProcessed(String gateway, String eventId) {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        webhookEventRepository.findByGatewayAndEventId(gateway, eventId)
                .ifPresent(event -> {
                    event.setProcessingStatus("PROCESSED");
                    event.setProcessedAt(OffsetDateTime.now());
                    webhookEventRepository.save(event);
                });
    }

    private void markWebhookFailed(String gateway, String eventId) {
        if (eventId == null || eventId.isBlank()) {
            return;
        }
        webhookEventRepository.findByGatewayAndEventId(gateway, eventId)
                .ifPresent(event -> {
                    event.setProcessingStatus("FAILED");
                    webhookEventRepository.save(event);
                });
    }

    private static boolean isPaymentFailureEvent(String eventType) {
        return "payment.failed".equals(eventType)
                || "payment.expired".equals(eventType)
                || "charge.failed".equals(eventType)
                || "payment_intent.payment_failed".equals(eventType);
    }

    private static boolean isTopUpSuccessEvent(String gateway, String eventType) {
        return "razorpay".equalsIgnoreCase(gateway) && "payment.captured".equals(eventType)
                || "stripe".equalsIgnoreCase(gateway)
                        && ("payment_intent.succeeded".equals(eventType) || "charge.captured".equals(eventType));
    }

    /**
     * Extract event ID for deduplication.
     * - Razorpay: top-level "id" field (e.g. evt_xxx) or X-Razorpay-Event-Id header
     * - Stripe: top-level "id" field (e.g. evt_xxx)
     */
    private String extractEventId(Map<String, Object> eventData, String gatewaySlug) {
        Object idObj = eventData.get("id");
        if (idObj instanceof String s && s.startsWith("evt_")) {
            return s;
        }
        return null;
    }

    /**
     * Extract the gateway order ID from Razorpay payment entities or Stripe
     * PaymentIntent events.
     */
    private String extractGatewayOrderId(Map<String, Object> eventData) {
        Object dataObj = eventData.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object paymentObj = dataMap.get("payment");
            if (paymentObj instanceof Map<?, ?> paymentMap) {
                Object entityObj = paymentMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    Object orderIdObj = entityMap.get("order_id");
                    if (orderIdObj instanceof String s) {
                        return s;
                    }
                }
            }
            Object orderObj = dataMap.get("order");
            if (orderObj instanceof Map<?, ?> orderMap) {
                Object entityObj = orderMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    Object idObj = entityMap.get("id");
                    if (idObj instanceof String id) {
                        return id;
                    }
                }
            }
            Object objectObj = dataMap.get("object");
            if (objectObj instanceof Map<?, ?> objectMap) {
                Object paymentIntentObj = objectMap.get("payment_intent");
                if (paymentIntentObj instanceof String id) {
                    return id;
                }
                Object idObj = objectMap.get("id");
                if (idObj instanceof String id) {
                    return id;
                }
            }
        }
        Object orderIdObj = eventData.get("order_id");
        if (orderIdObj instanceof String id) {
            return id;
        }
        return null;
    }

    /**
     * Extract internal_order_id from Razorpay webhook notes.
     * Razorpay: data.payment.entity.notes.internal_order_id
     */
    private String extractOrderIdFromRazorpayNotes(Map<String, Object> eventData) {
        Object dataObj = eventData.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object paymentObj = dataMap.get("payment");
            if (paymentObj instanceof Map<?, ?> paymentMap) {
                Object entityObj = paymentMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    Object notesObj = entityMap.get("notes");
                    if (notesObj instanceof Map<?, ?> notesMap) {
                        Object orderIdObj = notesMap.get("internal_order_id");
                        if (orderIdObj instanceof String s) {
                            return s;
                        }
                    }
                }
            }
            Object orderObj = dataMap.get("order");
            if (orderObj instanceof Map<?, ?> orderMap) {
                Object entityObj = orderMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    Object notesObj = entityMap.get("notes");
                    if (notesObj instanceof Map<?, ?> notesMap) {
                        Object orderIdObj = notesMap.get("internal_order_id");
                        if (orderIdObj instanceof String s) {
                            return s;
                        }
                    }
                }
            }
        }
        return null;
    }

    /**
     * Fetch the current status of a payment from its gateway adapter.
     * Used for status polling / retry when a previous callback may have timed out.
     */
    @Transactional
    public String fetchFromGateway(Payment payment) {
        try {
            // Resolve the gateway adapter and fetch status
            PaymentGateway gateway = paymentService.resolveGateway(payment.getGateway());
            if (payment.getPaymentId() != null) {
                String gatewayStatus = gateway.fetchPaymentStatus(payment.getPaymentId());
                LOG.info("Gateway status check: paymentId={}, gatewayStatus={}", payment.getId(), gatewayStatus);
                return gatewayStatus;
            }
        } catch (Exception e) {
            LOG.warn("Failed to fetch gateway status for paymentId={}: {}", payment.getId(), e.getMessage());
        }
        return null;
    }

    private void notifyPaymentSuccess(Payment payment) {
        LOG.debug("Payment succeeded: id={}, orderId={}", payment.getId(), payment.getOrderId());
    }

    /**
     * Extract internal_order_id from Stripe webhook event metadata.
     * Stripe events carry metadata at data.object.metadata.internal_order_id.
     */
    private String extractOrderIdFromMetadata(Map<String, Object> eventData) {
        Object dataObj = eventData.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object objectObj = dataMap.get("object");
            if (objectObj instanceof Map<?, ?> objectMap) {
                Object metaObj = objectMap.get("metadata");
                if (metaObj instanceof Map<?, ?> metaMap) {
                    Object orderId = metaMap.get("internal_order_id");
                    if (orderId instanceof String s) {
                        return s;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Extract the gateway payment ID from either provider's webhook shape.
     */
    private String extractWebhookPaymentId(Map<String, Object> eventData) {
        Object dataObj = eventData.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object paymentObj = dataMap.get("payment");
            if (paymentObj instanceof Map<?, ?> paymentMap) {
                Object entityObj = paymentMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    Object idVal = entityMap.get("id");
                    if (idVal instanceof String s)
                        return s;
                }
            }
            Object objectObj = dataMap.get("object");
            if (objectObj instanceof Map<?, ?> objectMap) {
                Object paymentIntentObj = objectMap.get("payment_intent");
                if (paymentIntentObj instanceof String id) {
                    return id;
                }
                Object idVal = objectMap.get("id");
                if (idVal instanceof String s) {
                    return s;
                }
            }
        }
        return null;
    }

    /**
     * Extract the provider's smallest currency unit and convert to rupees.
     */
    private java.math.BigDecimal extractWebhookAmount(Map<String, Object> eventData) {
        Object dataObj = eventData.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object paymentObj = dataMap.get("payment");
            if (paymentObj instanceof Map<?, ?> paymentMap) {
                Object entityObj = paymentMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    Object amountVal = entityMap.get("amount");
                    if (amountVal instanceof Number n) {
                        return new java.math.BigDecimal(n.toString())
                                .movePointLeft(2);
                    }
                }
            }
            Object objectObj = dataMap.get("object");
            if (objectObj instanceof Map<?, ?> objectMap) {
                Object amountVal = objectMap.get("amount_received");
                if (!(amountVal instanceof Number)) {
                    amountVal = objectMap.get("amount");
                }
                if (amountVal instanceof Number n) {
                    return new java.math.BigDecimal(n.toString()).movePointLeft(2);
                }
            }
        }
        return null;
    }

    private String extractWebhookCurrency(Map<String, Object> eventData) {
        Object dataObj = eventData.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object paymentObj = dataMap.get("payment");
            if (paymentObj instanceof Map<?, ?> paymentMap) {
                Object entityObj = paymentMap.get("entity");
                if (entityObj instanceof Map<?, ?> entityMap) {
                    Object currency = entityMap.get("currency");
                    if (currency instanceof String s) {
                        return s;
                    }
                }
            }
            Object objectObj = dataMap.get("object");
            if (objectObj instanceof Map<?, ?> objectMap) {
                Object currency = objectMap.get("currency");
                if (currency instanceof String s) {
                    return s;
                }
            }
        }
        return null;
    }
}
