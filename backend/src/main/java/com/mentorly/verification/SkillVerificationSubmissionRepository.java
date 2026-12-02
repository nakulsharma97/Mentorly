package com.mentorly.verification;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * Spring Data repository for {@code SkillVerificationSubmission} persistence.
 */
public interface SkillVerificationSubmissionRepository extends JpaRepository<SkillVerificationSubmission, Long> {
    List<SkillVerificationSubmission> findByLearnerId(Long learnerId);

    /** Bounded page of a learner's submissions. */
    List<SkillVerificationSubmission> findByLearnerId(Long learnerId, Pageable pageable);

    List<SkillVerificationSubmission> findByTaskMentorId(Long mentorId);

    /** Bounded page of submissions against a mentor's tasks. */
    List<SkillVerificationSubmission> findByTaskMentorId(Long mentorId, Pageable pageable);
}
