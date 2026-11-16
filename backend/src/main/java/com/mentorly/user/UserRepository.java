package com.mentorly.user;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Spring Data repository for {@code User} persistence.
 */
public interface UserRepository extends JpaRepository<User, Long> {

      @Lock(LockModeType.PESSIMISTIC_WRITE)
      @Query("SELECT u FROM User u WHERE u.id = :userId")
      Optional<User> findByIdWithLock(@Param("userId") Long userId);

      Optional<User> findByEmail(String email);

      Optional<User> findByUsername(String username);

      boolean existsByUsername(String username);

      /**
       * Finds a user by the normalized (lowercased) username. This is the
       * canonical case-insensitive lookup used by login and availability checks.
       */
      Optional<User> findByUsernameLower(String usernameLower);

      boolean existsByUsernameLower(String usernameLower);

      Optional<User> findByPasswordResetToken(String passwordResetToken);

      boolean existsByEmail(String email);

      long countByRole(UserRole role);

      /**
       * Enabled, non-deleted accounts with the given role. Used to refuse
       * disabling/deleting the last enabled admin.
       */
      long countByRoleAndEnabledTrueAndDeletedAtIsNull(UserRole role);

      long countByEnabledFalse();

      long countByMentorVerifiedTrue();

      /**
       * Recent signups (newest first) — feeds the admin dashboard recent-activity
       * timeline without loading the full user table.
       */
      List<User> findTop5ByOrderByCreatedAtDesc();

      /**
       * Signups per day for the last N days — returns [DATE, count] ascending,
       * used by the daily-signup trend and activity heatmap.
       */
      @Query(value = "SELECT DATE(u.created_at) AS d, COUNT(*) AS cnt FROM users u "
                  + "WHERE u.created_at >= :since GROUP BY DATE(u.created_at) ORDER BY d ASC", nativeQuery = true)
      List<Object[]> countDailySignups(@Param("since") OffsetDateTime since);

      /**
       * Daily active users (last_active_at) — returns [DATE, count] ascending,
       * used by the daily-login trend on the admin dashboard.
       */
      @Query(value = "SELECT DATE(u.last_active_at) AS d, COUNT(*) AS cnt FROM users u "
                  + "WHERE u.last_active_at >= :since GROUP BY DATE(u.last_active_at) ORDER BY d ASC", nativeQuery = true)
      List<Object[]> countDailyActive(@Param("since") OffsetDateTime since);

      List<User> findByRole(UserRole role);

      Page<User> findByRole(UserRole role, Pageable pageable);

      List<User> findByRoleAndEnabledTrueOrderByLastActiveAtDesc(UserRole role);

      // ── Id projections for audience resolution ────────────────────────────
      // A broadcast only needs user IDs, but resolving them through the entity
      // queries above hydrates a full row (every column, ~40 fields) per user —
      // and the "all users" audience hydrated the entire table. These return
      // ids only, so the cost is the index + id, not the entity.

      @Query("SELECT u.id FROM User u WHERE u.enabled = true")
      List<Long> findEnabledUserIds();

      @Query("SELECT u.id FROM User u WHERE u.enabled = true AND u.role = :role "
              + "ORDER BY u.lastActiveAt DESC")
      List<Long> findEnabledUserIdsByRoleDesc(@Param("role") UserRole role);

      @Query("SELECT u.id FROM User u WHERE u.enabled = true AND u.role = :role "
              + "AND u.mentorVerified = :verified")
      List<Long> findEnabledUserIdsByRoleAndMentorVerified(@Param("role") UserRole role,
              @Param("verified") boolean verified);

      @Query("SELECT u.id FROM User u WHERE u.enabled = true AND u.role = :role "
              + "AND LOWER(u.skills) LIKE LOWER(CONCAT('%', :skill, '%')) "
              + "ORDER BY u.lastActiveAt DESC")
      List<Long> findEnabledUserIdsByRoleAndSkill(@Param("role") UserRole role,
              @Param("skill") String skill);

      @Query("SELECT u.id FROM User u WHERE u.enabled = true AND u.id IN :ids")
      List<Long> findEnabledUserIdsByIdIn(@Param("ids") java.util.Collection<Long> ids);

      /**
       * Paginated mentor-directory query for the search endpoint's no-criteria
       * branch. Filters enabled + profile-completed + APPROVED mentors entirely
       * in SQL (mirrors {@code User::isApprovedMentor}) so the previous
       * in-memory scan of ALL mentors is gone. The count comes for free with
       * the derived Page.
       */
      Page<User> findByRoleAndEnabledTrueAndProfileCompletedTrueAndVerificationStatusOrderByLastActiveAtDesc(
                  UserRole role,
                  com.mentorly.user.MentorVerificationStatus status,
                  Pageable pageable);

      /**
       * Verified mentors (role MENTOR + mentorVerified) — broadcast audience scope.
       */
      List<User> findByRoleAndMentorVerifiedTrueAndEnabledTrue(UserRole role);

      /** Mentors that are NOT yet verified — broadcast audience scope. */
      List<User> findByRoleAndMentorVerifiedFalseAndEnabledTrue(UserRole role);

      List<User> findByRoleAndEnabledTrueAndSkillsContainingIgnoreCaseOrderByLastActiveAtDesc(UserRole role,
                  String skill);

      List<User> findByRoleAndEnabledTrueAndLastActiveAtAfterOrderByLastActiveAtDesc(UserRole role,
                  OffsetDateTime cutoff);

      long countByLastActiveAtAfter(OffsetDateTime cutoff);

      /**
       * Active users of a specific role since a cutoff — feeds monitoring “online
       * mentors/learners”.
       */
      long countByRoleAndLastActiveAtAfter(UserRole role, OffsetDateTime cutoff);

      long countByCreatedAtAfter(OffsetDateTime cutoff);

      /**
       * Returns the raw (comma/newline separated) skills column for every
       * mentor so the admin analytics dashboard can rank the most in-demand
       * skills without loading full user entities.
       *
       * @return non-null skills strings, one per mentor who has set skills
       */
      @Query("SELECT u.skills FROM User u WHERE u.role = :role AND u.skills IS NOT NULL AND u.skills <> ''")
      List<String> findSkillsByRole(@Param("role") UserRole role);

      @Modifying
      @Query("UPDATE User u SET u.lastActiveAt = :now WHERE u.email = :email")
      int updateLastActiveAt(@Param("email") String email, @Param("now") OffsetDateTime now);

      // ── Bulk operations (avoids N+1 for admin actions) ──

      @Modifying
      @Query("UPDATE User u SET u.enabled = :enabled WHERE u.id IN :ids")
      int updateEnabledBatch(@Param("ids") List<Long> ids, @Param("enabled") boolean enabled);

      @Modifying
      @Query("UPDATE User u SET u.role = :role WHERE u.id IN :ids")
      int updateRoleBatch(@Param("ids") List<Long> ids, @Param("role") UserRole role);

      @Modifying
      @Query("UPDATE User u SET u.mentorVerified = false WHERE u.id IN :ids")
      int resetMentorVerifiedBatch(@Param("ids") List<Long> ids);

      // ── Admin pagination queries ──
      /**
       * Admin user list. Soft-deleted accounts are excluded here and only here:
       * disabled-but-not-deleted accounts stay visible so admins can still
       * re-enable them.
       */
      @Query("SELECT u FROM User u WHERE "
                  + "u.deletedAt IS NULL "
                  + "AND (:role IS NULL OR u.role = :role) "
                  + "AND (:q IS NULL OR :q = '' "
                  + "OR LOWER(u.fullName) LIKE LOWER(CONCAT('%', COALESCE(:q, ''), '%')) "
                  + "OR LOWER(u.email) LIKE LOWER(CONCAT('%', COALESCE(:q, ''), '%')) "
                  + "OR LOWER(u.username) LIKE LOWER(CONCAT('%', COALESCE(:q, ''), '%')))")
      Page<User> findByFilters(@Param("role") UserRole role,
                  @Param("q") String q,
                  Pageable pageable);

      /**
       * Backend-driven mentor search with keyword matching, price / rating /
       * experience filters, "online now" and "saved by learner" scopes, and a
       * server-side {@code sort} switch. Every filter is optional: pass
       * {@code null} (or 0) to disable it. Sorting is resolved entirely in SQL so
       * the frontend never re-orders results.
       *
       * <p>
       * Supported {@code sort} values: {@code rating}, {@code experience},
       * {@code price}, {@code availability}, {@code newest}. Any other value
       * (including {@code recent}) falls back to most-recently-active first.
       */
      /**
       * Search users (both MENTOR and LEARNER) by name, email, or about_me.
       * Used by the global topbar search to find people quickly.
       */
      @Query(value = """
                  SELECT DISTINCT u.* FROM users u
                  WHERE u.enabled = true
                    AND u.role <> 'ADMIN'
                    AND (u.role <> 'MENTOR' OR u.verification_status = 'APPROVED')
                    AND (
                          LOWER(u.full_name) LIKE LOWER(CONCAT('%', :keyword, '%'))
                          OR LOWER(u.email) LIKE LOWER(CONCAT('%', :keyword, '%'))
                          OR LOWER(u.username) LIKE LOWER(CONCAT('%', :keyword, '%'))
                    )
                  ORDER BY
                    CASE WHEN u.role = 'MENTOR' THEN 0 ELSE 1 END,
                    u.last_active_at DESC
                  LIMIT :limit
                  """, nativeQuery = true)
      List<User> searchUsersByName(@Param("keyword") String keyword, @Param("limit") int limit);

      /**
       * Rich people search for messaging/new-conversation discovery.
       * Matches by name, username, email, role, skills, about, company and
       * headline.
       */
      @Query(value = """
                  SELECT DISTINCT u.* FROM users u
                  WHERE u.enabled = true
                        AND u.role <> 'ADMIN'
                        AND (
                                          :keyword IS NULL OR :keyword = ''
                                          OR LOWER(u.full_name) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR LOWER(u.email) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR LOWER(u.username) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR LOWER(COALESCE(u.skills, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR LOWER(COALESCE(u.about_me, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR LOWER(COALESCE(u.company, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR LOWER(COALESCE(u.headline, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR LOWER(COALESCE(u.role, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                                          OR CAST(COALESCE(u.years_of_experience, 0) AS CHAR) LIKE CONCAT('%', :keyword, '%')
                        )
                  ORDER BY
                        CASE WHEN u.role = 'MENTOR' THEN 0 ELSE 1 END,
                        u.last_active_at DESC,
                        u.created_at DESC
                  LIMIT :limit
                  """, nativeQuery = true)
      List<User> searchUsersForMessaging(@Param("keyword") String keyword, @Param("limit") int limit);

      /**
       * Suggested users when the search box is empty.
       */
      @Query(value = """
                  SELECT u.* FROM users u
                  WHERE u.enabled = true
                        AND u.role <> 'ADMIN'
                  ORDER BY
                        CASE WHEN u.role = 'MENTOR' THEN 0 ELSE 1 END,
                        u.last_active_at DESC,
                        u.created_at DESC
                  LIMIT :limit
                  """, nativeQuery = true)
      List<User> findSuggestedForMessaging(@Param("limit") int limit);

      /**
       * Backend-driven mentor search with keyword matching, price / rating /
       * experience filters, "online now" and "saved by learner" scopes, and a
       * server-side {@code sort} switch. Every filter is optional: pass
       * {@code null} (or 0) to disable it. Sorting is resolved entirely in SQL so
       * the frontend never re-orders results.
       *
       * <p>
       * Supported {@code sort} values: {@code rating}, {@code experience},
       * {@code price}, {@code availability}, {@code newest}. Any other value
       * (including {@code recent}) falls back to most-recently-active first.
       */
      @Query(value = """
                  SELECT DISTINCT u.* FROM users u
                  WHERE u.role = 'MENTOR'
                    AND u.enabled = true
                    AND u.profile_completed = true
                    AND u.verification_status = 'APPROVED'
                    AND (
                          :keyword IS NULL OR :keyword = ''
                          OR MATCH(u.full_name, u.about_me, u.skills, u.company, u.headline)
                               AGAINST (:keyword IN BOOLEAN MODE)
                          OR LOWER(u.full_name) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.email) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.skills) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.about_me) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.company) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.headline) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                    )
                    AND (
                          (:minPrice IS NULL AND :maxPrice IS NULL)
                          OR EXISTS (
                                  SELECT 1 FROM sessions s
                                  WHERE s.mentor_id = u.id
                                    AND s.status IN ('PENDING', 'ACCEPTED')
                                    AND (:minPrice IS NULL OR s.price_amount >= :minPrice)
                                    AND (:maxPrice IS NULL OR s.price_amount <= :maxPrice)
                          )
                    )
                    AND (
                          :minRating IS NULL OR :minRating = 0
                          OR (
                                  SELECT COALESCE(AVG(r.rating), 0)
                                  FROM mentor_reviews r
                                  WHERE r.mentor_id = u.id
                          ) >= :minRating
                    )
                    AND (
                          :minExperience IS NULL OR :minExperience = 0
                          OR COALESCE(u.years_of_experience, 0) >= :minExperience
                    )
                    AND (
                          :onlineCutoff IS NULL
                          OR u.last_active_at >= :onlineCutoff
                    )
                    AND (
                          :savedLearnerId IS NULL
                          OR EXISTS (
                                  SELECT 1 FROM saved_mentors sm
                                  WHERE sm.mentor_id = u.id
                                    AND sm.learner_id = :savedLearnerId
                          )
                    )
                  ORDER BY
                    CASE WHEN :sort = 'rating' THEN (
                          SELECT COALESCE(AVG(r.rating), 0)
                          FROM mentor_reviews r WHERE r.mentor_id = u.id
                    ) END DESC,
                    CASE WHEN :sort = 'experience' THEN COALESCE(u.years_of_experience, 0) END DESC,
                    CASE WHEN :sort = 'price' THEN (
                          SELECT COALESCE(MIN(s.price_amount), 999999)
                          FROM sessions s
                          WHERE s.mentor_id = u.id
                            AND s.status IN ('PENDING', 'ACCEPTED')
                    ) END ASC,
                    CASE WHEN :sort = 'newest' THEN u.created_at END DESC,
                    CASE
                          WHEN :keyword IS NOT NULL AND :keyword != ''
                          THEN MATCH(u.full_name, u.about_me, u.skills, u.company, u.headline)
                                  AGAINST (:keyword IN BOOLEAN MODE)
                          ELSE NULL
                    END DESC,
                    u.last_active_at DESC
                  LIMIT :pageSize OFFSET :offset
                  """, nativeQuery = true)
      List<User> searchMentorsAdvanced(
                  @Param("keyword") String keyword,
                  @Param("likeKeyword") String likeKeyword,
                  @Param("minPrice") BigDecimal minPrice,
                  @Param("maxPrice") BigDecimal maxPrice,
                  @Param("minRating") Double minRating,
                  @Param("minExperience") Integer minExperience,
                  @Param("onlineCutoff") OffsetDateTime onlineCutoff,
                  @Param("savedLearnerId") Long savedLearnerId,
                  @Param("sort") String sort,
                  @Param("pageSize") int pageSize,
                  @Param("offset") int offset);

      /**
       * Total mentor count for the SAME WHERE clause as
       * {@link #searchMentorsAdvanced} (native COUNT over the identical
       * filters). Lets the search endpoint build a real {@code Page} with
       * accurate totalElements/totalPages instead of returning a bare list.
       */
      @Query(value = """
                  SELECT COUNT(DISTINCT u.id) FROM users u
                  WHERE u.role = 'MENTOR'
                    AND u.enabled = true
                    AND u.profile_completed = true
                    AND u.verification_status = 'APPROVED'
                    AND (
                          :keyword IS NULL OR :keyword = ''
                          OR MATCH(u.full_name, u.about_me, u.skills, u.company, u.headline)
                               AGAINST (:keyword IN BOOLEAN MODE)
                          OR LOWER(u.full_name) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.email) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.skills) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.about_me) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.company) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                          OR LOWER(u.headline) LIKE LOWER(CONCAT('%', :likeKeyword, '%'))
                    )
                    AND (
                          (:minPrice IS NULL AND :maxPrice IS NULL)
                          OR EXISTS (
                                  SELECT 1 FROM sessions s
                                  WHERE s.mentor_id = u.id
                                    AND s.status IN ('PENDING', 'ACCEPTED')
                                    AND (:minPrice IS NULL OR s.price_amount >= :minPrice)
                                    AND (:maxPrice IS NULL OR s.price_amount <= :maxPrice)
                          )
                    )
                    AND (
                          :minRating IS NULL OR :minRating = 0
                          OR (
                                  SELECT COALESCE(AVG(r.rating), 0)
                                  FROM mentor_reviews r
                                  WHERE r.mentor_id = u.id
                          ) >= :minRating
                    )
                    AND (
                          :minExperience IS NULL OR :minExperience = 0
                          OR COALESCE(u.years_of_experience, 0) >= :minExperience
                    )
                    AND (
                          :onlineCutoff IS NULL
                          OR u.last_active_at >= :onlineCutoff
                    )
                    AND (
                          :savedLearnerId IS NULL
                          OR EXISTS (
                                  SELECT 1 FROM saved_mentors sm
                                  WHERE sm.mentor_id = u.id
                                    AND sm.learner_id = :savedLearnerId
                          )
                    )
                  """, nativeQuery = true)
      long countMentorsAdvanced(
                  @Param("keyword") String keyword,
                  @Param("likeKeyword") String likeKeyword,
                  @Param("minPrice") BigDecimal minPrice,
                  @Param("maxPrice") BigDecimal maxPrice,
                  @Param("minRating") Double minRating,
                  @Param("minExperience") Integer minExperience,
                  @Param("onlineCutoff") OffsetDateTime onlineCutoff,
                  @Param("savedLearnerId") Long savedLearnerId);
}
