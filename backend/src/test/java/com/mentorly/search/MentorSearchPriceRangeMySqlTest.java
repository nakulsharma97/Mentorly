package com.mentorly.search;

import com.mentorly.support.MySqlTestSupport;
import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Price-range filtering for mentor search, on MySQL.
 * <p>
 * {@code searchMentorsAdvanced} used two <em>independent</em> {@code EXISTS} subqueries,
 * one per bound, so each could be satisfied by a different session. A mentor offering 10
 * and 1000 therefore matched {@code [500, 600]} even though neither session is in range.
 * <p>
 * These tests create their own mentors, so they do not depend on the seed's shape.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=${TEST_MYSQL_URL:jdbc:mysql://localhost:3306/mentorly_perf"
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC}",
        "spring.datasource.username=${TEST_MYSQL_USER:root}",
        "spring.datasource.password=${TEST_MYSQL_PASSWORD:12345}",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.clean-disabled=true",
        "app.jwt.secret=VGhpc0lzQVRlc3RTZWNyZXRLZXlGb3JKV1RBbmRUZXN0aW5nMTIzNDU2Nzg5MA==",
        "app.jwt.expiration-ms=3600000",
        "app.jwt.refresh-expiration-ms=604800000",
        "app.auth.cookies.secure=false",
        "app.oauth2.redirect-url=http://localhost:5174/auth/callback",
        "app.polygon.rpc-url=http://localhost:8545"
})
@Tag("mysql")
class MentorSearchPriceRangeMySqlTest {

    private static final String WIDE_EMAIL = "perf.price.wide@example.test";
    private static final String WIDE_NAME = "Wideprice Perfz Mentor";
    private static final String NONE_EMAIL = "perf.price.none@example.test";
    private static final String NONE_NAME = "Sesseless Perfz Mentor";

    // Single, unique tokens: BOOLEAN MODE ORs space-separated terms, so a keyword like
    // "Perf Price Wide Mentor" would also match the 20,000 seeded mentors that contain
    // "mentor" or "price" and make the count assertions meaningless.
    private static final String WIDE_KEYWORD = "wideprice";
    private static final String NONE_KEYWORD = "sesseless";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    private Long wideMentorId;
    private Long sesselessMentorId;

    @BeforeEach
    void createMentors() {
        MySqlTestSupport.assertMySql(dataSource);
        cleanUp();

        wideMentorId = insertMentor(WIDE_EMAIL, WIDE_NAME, "perf.price.wide");
        insertSession(wideMentorId, "10.00");
        insertSession(wideMentorId, "1000.00");

        sesselessMentorId = insertMentor(NONE_EMAIL, NONE_NAME, "perf.price.none");
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM sessions WHERE mentor_id IN "
                + "(SELECT id FROM users WHERE email IN (?, ?))", WIDE_EMAIL, NONE_EMAIL);
        jdbcTemplate.update("DELETE FROM users WHERE email IN (?, ?)", WIDE_EMAIL, NONE_EMAIL);
    }

    private Long insertMentor(String email, String fullName, String username) {
        jdbcTemplate.update("INSERT INTO users (email, password_hash, role, full_name, username,"
                        + " username_lower, enabled, profile_completed, verification_status)"
                        + " VALUES (?, '$2a$10$perfseedperfseedperfseuJ8QdQ0Q0Q0Q0Q0Q0Q0Q0Q0Q0Q0',"
                        + " 'MENTOR', ?, ?, ?, 1, 1, 'APPROVED')",
                email, fullName, username, username);
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private void insertSession(Long mentorId, String price) {
        jdbcTemplate.update("INSERT INTO sessions (mentor_id, title, description, session_type,"
                        + " start_time, end_time, price_amount, status)"
                        + " VALUES (?, 'Range session', 'Range session', 'PUBLIC',"
                        + " NOW() + INTERVAL 10 DAY, NOW() + INTERVAL 10 DAY + INTERVAL 60 MINUTE,"
                        + " ?, 'ACCEPTED')",
                mentorId, new BigDecimal(price));
    }

    private List<User> search(String keyword, String min, String max) {
        return userRepository.searchMentorsAdvanced(
                keyword, keyword,
                min == null ? null : new BigDecimal(min),
                max == null ? null : new BigDecimal(max),
                0.0, null, null, null, "recent", 20, 0);
    }

    private boolean countIncludes(String keyword, String min, String max) {
        long matches = userRepository.countMentorsAdvanced(
                keyword, keyword,
                min == null ? null : new BigDecimal(min),
                max == null ? null : new BigDecimal(max),
                0.0, null, null, null);
        return matches > 0;
    }

    /**
     * The reported bug: 10 and 1000 must NOT match the range [500, 600].
     */
    @Test
    void mentorWithSessionsOutsideBothEndsDoesNotMatchTheRange() {
        List<User> hits = search(WIDE_KEYWORD, "500", "600");

        assertThat(hits).extracting(User::getId).doesNotContain(wideMentorId);
        assertThat(countIncludes(WIDE_KEYWORD, "500", "600"))
                .as("count query must agree with the page query")
                .isFalse();
    }

    @Test
    void mentorWithASessionInsideTheRangeMatches() {
        List<User> hits = search(WIDE_KEYWORD, "500", "1200");

        assertThat(hits).extracting(User::getId).contains(wideMentorId);
    }

    @Test
    void onlyMinPriceKeepsMentorsWithAnyExpensiveSession() {
        List<User> hits = search(WIDE_KEYWORD, "500", null);

        assertThat(hits).extracting(User::getId).contains(wideMentorId);
    }

    @Test
    void onlyMaxPriceKeepsMentorsWithAnyCheapSession() {
        List<User> hits = search(WIDE_KEYWORD, null, "500");

        assertThat(hits).extracting(User::getId).contains(wideMentorId);
    }

    @Test
    void boundaryValuesAreInclusive() {
        assertThat(search(WIDE_KEYWORD, "10", "10")).extracting(User::getId).contains(wideMentorId);
        assertThat(search(WIDE_KEYWORD, "1000", "1000")).extracting(User::getId).contains(wideMentorId);
    }

    @Test
    void mentorWithoutSessionsIsExcludedWhenAPriceFilterIsApplied() {
        assertThat(search(NONE_KEYWORD, "0", "99999")).extracting(User::getId).doesNotContain(sesselessMentorId);
        assertThat(search(NONE_KEYWORD, null, null)).extracting(User::getId).contains(sesselessMentorId);
    }
}
