package com.mentorly.sessionrequest;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * Spring Data repository for {@code SessionRequest} persistence.
 */
public interface SessionRequestRepository extends JpaRepository<SessionRequest, Long> {

    List<SessionRequest> findByMentorIdAndStatusOrderByCreatedAtDesc(Long mentorId, SessionRequestStatus status);

    List<SessionRequest> findByLearnerIdOrderByCreatedAtDesc(Long learnerId);

    /** Paged learner history — the HTTP list must never return every request ever made. */
    Page<SessionRequest> findByLearnerIdOrderByCreatedAtDesc(Long learnerId, Pageable pageable);

    /**
     * One paged mentor queue: pending requests plus the ones already replied to.
     * This used to be two unbounded list queries merged in memory; a single
     * paged query keeps the same set (a pending request cannot have a reply) with
     * a bounded result and real pagination.
     */
    @Query("SELECT r FROM SessionRequest r "
            + "WHERE r.mentor.id = :mentorId "
            + "AND (r.status = :pendingStatus OR r.replyMessage IS NOT NULL) "
            + "ORDER BY r.createdAt DESC")
    Page<SessionRequest> findMentorQueue(@Param("mentorId") Long mentorId,
            @Param("pendingStatus") SessionRequestStatus pendingStatus,
            Pageable pageable);

    Optional<SessionRequest> findByIdAndMentorId(Long id, Long mentorId);

    Optional<SessionRequest> findByIdAndLearnerId(Long id, Long learnerId);

    boolean existsByLearnerIdAndMentorIdAndStatus(Long learnerId, Long mentorId, SessionRequestStatus status);

    List<SessionRequest> findByMentorIdAndReplyMessageIsNotNull(Long mentorId);
}
