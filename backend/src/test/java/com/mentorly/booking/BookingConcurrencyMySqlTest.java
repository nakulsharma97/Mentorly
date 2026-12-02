package com.mentorly.booking;

import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import com.mentorly.support.MySqlTestSupport;

/**
 * The same races as {@link BookingConcurrencyTest}, executed against real MySQL.
 *
 * <p>H2 implements {@code SELECT ... FOR UPDATE}, but its lock escalation and lost-update
 * detection differ from InnoDB, so the H2 run alone does not prove the row lock works where it
 * matters. This subclass reuses the shared fixtures unchanged and only swaps the datasource.
 * Rounds are reduced to keep the suite short; every assertion is the same.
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
class BookingConcurrencyMySqlTest extends BookingConcurrencyTestSupport {

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void assertRealMySql() {
        MySqlTestSupport.assertMySql(dataSource);
    }

    @Override
    protected int raceRounds() {
        return 3;
    }

    @Override
    protected void cleanUpCreatedRows() {
        createdBookingIds.forEach(id -> runQuietly(() -> bookingRepository.deleteById(id)));
        createdSessionIds.forEach(id -> runQuietly(() -> sessionRepository.deleteById(id)));
        createdUserIds.forEach(id -> runQuietly(() -> userRepository.deleteById(id)));
    }

    private void runQuietly(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
            // A leftover row must not mask the assertion that actually failed.
        }
    }
}
