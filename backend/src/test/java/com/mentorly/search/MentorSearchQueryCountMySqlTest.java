package com.mentorly.search;

import com.mentorly.booking.BookingRepository;
import com.mentorly.booking.BookingStatus;
import com.mentorly.review.MentorReviewRepository;
import com.mentorly.session.SessionRepository;
import com.mentorly.support.MySqlTestSupport;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Query-count and golden-output tests for {@code GET /api/v1/search/mentors}, run
 * against a disposable MySQL schema (see {@link MySqlTestSupport}).
 * <p>
 * Every test inserts the mentor rows it needs, so the class passes both on a freshly
 * migrated, empty schema and on one pre-populated by
 * {@code scripts/perf/seed_mentors.sql}. Nothing here depends on the seed or on rows
 * left behind by another test class.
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
        // Schema is already migrated; Flyway revalidates the history.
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

    private static final String UNREVIEWED_EMAIL = "perf.rating.default@example.test";
    private static final String UNREVIEWED_NAME = "Unreviewed Ratingdefault Mentor";
    private static final String UNREVIEWED_USERNAME = "perf.rating.default";

    // Single, unique token. BOOLEAN MODE ORs space-separated terms, so searching for
    // the whole name would also match every mentor through the word "Mentor" and push
    // this one out of the page. No other fixture contains "ratingdefault".
    private static final String UNREVIEWED_KEYWORD = "ratingdefault";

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
    private JdbcTemplate jdbcTemplate;

    private Statistics statistics;
    private Long unreviewedMentorId;

    @BeforeEach
    void setUp() {
        MySqlTestSupport.assertMySql(dataSource);
        statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        unreviewedMentorId = insertUnreviewedMentor();
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM users WHERE email = ?", UNREVIEWED_EMAIL);
    }

    /**
     * Inserts an APPROVED mentor with no reviews and no sessions. Only the columns the
     * migrations leave NOT NULL without a default are set; everything else comes from
     * the schema defaults, exactly like the fixtures in
     * {@link MentorSearchPriceRangeMySqlTest}.
     */
    private Long insertUnreviewedMentor() {
        // A run that died between the insert and the cleanup must not break the next one.
        jdbcTemplate.update("DELETE FROM users WHERE email = ?", UNREVIEWED_EMAIL);
        jdbcTemplate.update("INSERT INTO users (email, password_hash, role, full_name, username,"
                        + " username_lower, enabled, profile_completed, verification_status)"
                        + " VALUES (?, '$2a$10$perfseedperfseedperfseuJ8QdQ0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0',"
                        + " 'MENTOR', ?, ?, ?, 1, 1, 'APPROVED')",
                UNREVIEWED_EMAIL, UNREVIEWED_NAME, UNREVIEWED_USERNAME, UNREVIEWED_USERNAME);
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class,
                UNREVIEWED_EMAIL);
    }

    private long statementCountForPage(int size) {
        statistics.clear();
        controller.searchMentors(null, null, null, null, 0, size);
        return statistics.getPrepareStatementCount();
    }

    @Test
    void statementCountIsIndependentOfPageSize() {
        // Warm up with a search that is not measured. The first call prepares Hibernate's
        // query plans and other one-time statements; on a small schema that one-off cost
        // would otherwise be charged to whichever page size happens to run first, making
        // the comparison depend on data volume instead of on page size.
        statementCountForPage(20);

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
     * payload — including mentors with no reviews and no sessions. The mentor inserted
     * in {@link #setUp()} keeps the result non-empty on an otherwise empty schema.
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
     * The mentor is created by this test rather than picked from the perf seed, so the
     * assertion holds on a freshly migrated schema. It has no sessions either, so the
     * null-price default is covered by the equality assertions in
     * {@link #batchScoringMatchesPerMentorAggregates()}.
     */
    @Test
    void mentorWithoutReviewsUsesRatingDefault() {
        List<MentorSearchController.MentorSearchResult> content =
                controller.searchMentors(UNREVIEWED_KEYWORD, null, null, null, 0, 20)
                        .data().getContent();

        assertThat(content)
                .extracting(MentorSearchController.MentorSearchResult::mentorId)
                .as("search for '%s' must return mentor %d", UNREVIEWED_KEYWORD, unreviewedMentorId)
                .contains(unreviewedMentorId);

        MentorSearchController.MentorSearchResult result = content.stream()
                .filter(row -> row.mentorId().equals(unreviewedMentorId))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "search for '" + UNREVIEWED_KEYWORD + "' did not return mentor "
                                + unreviewedMentorId));

        assertThat(result.totalReviews()).isZero();
        assertThat(result.averageRating()).isEqualTo(0.0);
    }
}
