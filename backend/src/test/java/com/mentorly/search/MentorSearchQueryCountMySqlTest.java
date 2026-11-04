package com.mentorly.search;

import com.mentorly.booking.BookingRepository;
import com.mentorly.booking.BookingStatus;
import com.mentorly.review.MentorReviewRepository;
import com.mentorly.session.SessionRepository;
import com.mentorly.support.MySqlTestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Query-count and golden-output tests for {@code GET /api/v1/search/mentors}, run
 * against the seeded MySQL schema (see {@code scripts/perf/seed_mentors.sql}).
 * <p>
 * The endpoint used to score every mentor on the page with four separate aggregate
 * queries, so the statement count grew linearly with {@code size}. Both tests here run
 * the real controller bean with Hibernate statistics enabled and count prepared
 * statements.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=${TEST_MYSQL_URL:jdbc:mysql://localhost:3306/mentorly_perf"
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC}",
        "spring.datasource.username=${TEST_MYSQL_USER:root}",
        "spring.datasource.password=${TEST_MYSQL_PASSWORD:12345}",
        "spring.jpa.hibernate.ddl-auto=validate",
        // Schema is already migrated and seeded; Flyway revalidates the history.
        "spring.flyway.enabled=true",
        "spring.flyway.clean-disabled=true",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "app.jwt.secret=VGhpc0lzQVRlc3RTZWNyZXRLZXlGb3JKV1RBbmRUZXN0aW5nMTIzNDU2Nzg5MA==",
        "app.jwt.expiration-ms=3600000",
        "app.jwt.refresh-expiration-ms=604800000",
        "app.auth.cookies.secure=false",
        "app.oauth2.redirect-url=http://localhost:5174/auth/callback",
        "app.polygon.rpc-url=http://localhost:8545"
})
@Tag("mysql")
class MentorSearchQueryCountMySqlTest {

    @Autowired
    private MentorSearchController controller;

    @Autowired
    private MentorReviewRepository mentorReviewRepository;

    @Autowired
    private SessionRepository sessionRepository;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Statistics statistics;

    @BeforeEach
    void setUp() {
        MySqlTestSupport.assertMySql(dataSource);
        statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    }

    private long statementCountForPage(int size) {
        statistics.clear();
        controller.searchMentors(null, null, null, null, 0, size);
        return statistics.getPrepareStatementCount();
    }

    @Test
    void statementCountIsIndependentOfPageSize() {
        long forTwenty = statementCountForPage(20);
        long forFifty = statementCountForPage(50);

        System.out.println("[perf] search size=20 statements=" + forTwenty
                + ", size=50 statements=" + forFifty);

        assertThat(forFifty)
                .as("SQL statement count must not grow with page size (20 -> %d, 50 -> %d)",
                        forTwenty, forFifty)
                .isEqualTo(forTwenty);
    }

    /**
     * Golden test: every field of every result must equal what the per-mentor
     * aggregates return, so replacing the N+1 with batch queries cannot change the
     * payload — including mentors with no reviews and no sessions.
     */
    @Test
    void batchScoringMatchesPerMentorAggregates() {
        List<MentorSearchController.MentorSearchResult> content =
                controller.searchMentors(null, null, null, null, 0, 50).data().getContent();

        assertThat(content).isNotEmpty();

        for (MentorSearchController.MentorSearchResult result : content) {
            Long mentorId = result.mentorId();

            assertThat(result.averageRating())
                    .as("averageRating for mentor %d", mentorId)
                    .isCloseTo(mentorReviewRepository.averageRatingByMentorId(mentorId).orElse(0.0),
                            within(1e-9));
            assertThat(result.totalReviews())
                    .as("totalReviews for mentor %d", mentorId)
                    .isEqualTo(mentorReviewRepository.countByMentorId(mentorId));
            assertThat(result.minSessionPrice())
                    .as("minSessionPrice for mentor %d", mentorId)
                    .isEqualTo(sessionRepository.findMinPriceByMentorId(mentorId));
            assertThat(result.totalCompletedSessions())
                    .as("totalCompletedSessions for mentor %d", mentorId)
                    .isEqualTo(bookingRepository.countBySessionMentorIdAndBookingStatus(
                            mentorId, BookingStatus.COMPLETED));
        }
    }

    /**
     * A mentor with no reviews must still serialise the documented 0.0 rating default.
     * (The seed gives every mentor sessions, so the null-price default is covered by the
     * equality assertions in {@link #batchScoringMatchesPerMentorAggregates()} rather
     * than by a row here.)
     */
    @Test
    void mentorWithoutReviewsUsesRatingDefault() {
        // Which mentors land on a given page depends on last_active_at ties, so pick a
        // known-unreviewed seeded mentor by name and search for it directly.
        // A five-digit number can never be a prefix of another seeded name, so the
        // keyword below matches exactly this mentor ("Perf Mentor 4" would also match
        // 40..49, 400.. and push it out of the page).
        Map<String, Object> unreviewed = jdbcTemplate.queryForMap(
                "SELECT u.id, u.full_name FROM users u "
                        + "WHERE u.role = 'MENTOR' "
                        + "AND u.full_name REGEXP '^Perf Mentor 1[0-9]{4}$' "
                        + "AND NOT EXISTS (SELECT 1 FROM mentor_reviews r WHERE r.mentor_id = u.id) "
                        + "LIMIT 1");
        long mentorId = ((Number) unreviewed.get("id")).longValue();
        String fullName = String.valueOf(unreviewed.get("full_name"));

        List<MentorSearchController.MentorSearchResult> content =
                controller.searchMentors(fullName, null, null, null, 0, 20).data().getContent();

        MentorSearchController.MentorSearchResult result = content.stream()
                .filter(row -> row.mentorId().equals(mentorId))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "search for '" + fullName + "' did not return mentor " + mentorId));

        assertThat(result.totalReviews()).isZero();
        assertThat(result.averageRating()).isEqualTo(0.0);
    }
}
