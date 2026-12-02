package com.mentorly.payment;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.time.OffsetDateTime;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Spring Data repository for {@code WebhookEvent} persistence.
 * Used for durable webhook deduplication across server restarts.
 */
public interface WebhookEventRepository extends JpaRepository<WebhookEvent, Long> {

    Optional<WebhookEvent> findByGatewayAndEventId(String gateway, String eventId);

    boolean existsByGatewayAndEventId(String gateway, String eventId);
    @Transactional
    @org.springframework.data.jpa.repository.Modifying
@org.springframework.data.jpa.repository.Query(
        value = """
                INSERT IGNORE INTO webhook_events
                (gateway, event_id, event_type, received_at, processing_status)
                VALUES (:gateway, :eventId, :eventType, :receivedAt, 'PROCESSING')
                """,
        nativeQuery = true
)
int insertIfAbsent(
        @org.springframework.data.repository.query.Param("gateway") String gateway,
        @org.springframework.data.repository.query.Param("eventId") String eventId,
        @org.springframework.data.repository.query.Param("eventType") String eventType,
        @org.springframework.data.repository.query.Param("receivedAt") java.time.OffsetDateTime receivedAt
);

@Transactional
@org.springframework.data.jpa.repository.Modifying
@org.springframework.data.jpa.repository.Query("""
        UPDATE WebhookEvent e SET e.processingStatus = 'PROCESSING',
        e.processedAt = null, e.receivedAt = :receivedAt
        WHERE e.gateway = :gateway AND e.eventId = :eventId
        AND e.processingStatus <> 'PROCESSED'
        """)
int reopenUnfinishedEvent(@org.springframework.data.repository.query.Param("gateway") String gateway,
        @org.springframework.data.repository.query.Param("eventId") String eventId,
        @org.springframework.data.repository.query.Param("receivedAt") OffsetDateTime receivedAt);

@Transactional
@org.springframework.data.jpa.repository.Modifying
@org.springframework.data.jpa.repository.Query("""
        UPDATE WebhookEvent e SET e.processingStatus = 'FAILED'
        WHERE e.processingStatus = 'PROCESSING' AND e.receivedAt < :cutoff
        """)
int failStaleProcessingEvents(
        @org.springframework.data.repository.query.Param("cutoff") OffsetDateTime cutoff);

@Transactional(propagation = Propagation.REQUIRES_NEW)
@org.springframework.data.jpa.repository.Modifying
@org.springframework.data.jpa.repository.Query("""
        UPDATE WebhookEvent e SET e.processingStatus = 'PROCESSED',
        e.processedAt = :processedAt
        WHERE e.gateway = :gateway AND e.eventId = :eventId
        """)
int markProcessed(@org.springframework.data.repository.query.Param("gateway") String gateway,
        @org.springframework.data.repository.query.Param("eventId") String eventId,
        @org.springframework.data.repository.query.Param("processedAt") OffsetDateTime processedAt);

@Transactional(propagation = Propagation.REQUIRES_NEW)
@org.springframework.data.jpa.repository.Modifying
@org.springframework.data.jpa.repository.Query("""
        UPDATE WebhookEvent e SET e.processingStatus = 'FAILED'
        WHERE e.gateway = :gateway AND e.eventId = :eventId
        """)
int markFailed(@org.springframework.data.repository.query.Param("gateway") String gateway,
        @org.springframework.data.repository.query.Param("eventId") String eventId);
}
