package com.mentorly.verification;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;

/**
 * Spring Data repository for {@code MentorVerificationRequest} persistence.
 */
public interface MentorVerificationRequestRepository extends JpaRepository<MentorVerificationRequest, Long> {
    List<MentorVerificationRequest> findByMentorIdOrderByCreatedAtDesc(Long mentorId);

    List<MentorVerificationRequest> findByStatusOrderByCreatedAtAsc(MentorVerificationRequestStatus status);

    /** Bounded moderation queue page (the queue only ever grows). */
    List<MentorVerificationRequest> findByStatusOrderByCreatedAtAsc(MentorVerificationRequestStatus status,
            Pageable pageable);

    /** Bounded personal history page. */
    List<MentorVerificationRequest> findByMentorIdOrderByCreatedAtDesc(Long mentorId, Pageable pageable);

    Optional<MentorVerificationRequest> findFirstByMentorIdAndStatusOrderByCreatedAtDesc(
            Long mentorId, MentorVerificationRequestStatus status);

    /**
     * Latest request (by creation) for a mentor regardless of status — feeds
     * the mentor dashboard status banner and duplicate-application checks.
     *
     * <p>created_at is a second-precision MySQL TIMESTAMP, so two rows written
     * within the same second tie in ORDER BY created_at DESC. The id DESC
     * tie-break (auto-increment PK) makes "latest" deterministic: the row
     * inserted last always wins the tie.
     */
    Optional<MentorVerificationRequest> findFirstByMentorIdOrderByCreatedAtDescIdDesc(Long mentorId);

    long countByStatus(MentorVerificationRequestStatus status);

    /**
     * Verification status distribution (PENDING / APPROVED / REJECTED) — feeds
     * the admin dashboard verification distribution chart.
     */
    @Query("SELECT r.status, COUNT(r) FROM MentorVerificationRequest r GROUP BY r.status")
    List<Object[]> countGroupedByStatus();
}
