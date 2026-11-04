package com.mentorly.db;

import com.mentorly.support.MySqlTestSupport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the Flyway chain works on a real MySQL and that the resulting schema matches
 * the JPA entities.
 * <p>
 * Run against an <em>empty</em> schema: Spring runs Flyway from V1 to the latest
 * migration at context startup, then Hibernate validates every entity mapping
 * ({@code ddl-auto=validate}). A drift between the migrations and the entities fails
 * the context, so reaching the test body is itself part of the assertion.
 * <p>
 * Tagged {@code mysql}; excluded from the default build. See
 * {@code scripts/perf/README.md} for the exact commands.
 */
// MOCK (the default) rather than NONE: SecurityConfig#authenticationManager needs the
// servlet security auto-configuration, which a non-web context does not provide.
@Tag("mysql")
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=${TEST_MYSQL_URL:jdbc:mysql://localhost:3306/mentorly_perf"
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC}",
        "spring.datasource.username=${TEST_MYSQL_USER:root}",
        "spring.datasource.password=${TEST_MYSQL_PASSWORD:12345}",
        // Migrated schema must satisfy the entities exactly.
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
class MySqlSchemaValidationTest {

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void migrationsApplyCleanlyAndMatchTheEntities() {
        MySqlTestSupport.assertMySql(dataSource);

        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank");

        assertThat(history)
                .as("Flyway history must be non-empty: an empty schema is migrated from V1 at startup")
                .isNotEmpty();

        List<Map<String, Object>> failed = history.stream()
                .filter(row -> !Boolean.TRUE.equals(toBoolean(row.get("success"))))
                .toList();
        assertThat(failed)
                .as("no migration may be recorded as failed")
                .isEmpty();

        // The chain must reach the latest applied version, in order. Compared
        // numerically: the chain contains a decimal version (V8.1), so a string sort
        // would order "10" before "8" and report a false failure.
        List<String> versions = history.stream()
                .map(row -> String.valueOf(row.get("version")))
                .filter(version -> version != null && !"null".equals(version))
                .toList();
        assertThat(versions).allSatisfy(version -> assertThat(version).matches("\\d+(\\.\\d+)*"));
        List<java.math.BigDecimal> numericVersions = versions.stream()
                .map(java.math.BigDecimal::new)
                .toList();
        assertThat(numericVersions)
                .as("migration versions are applied in ascending order")
                .isSorted();

        // The extended mentor full-text index (V18 + V26) must exist after the chain,
        // otherwise the search tests would be measuring a different schema.
        Integer fulltextIndexes = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.statistics "
                        + "WHERE table_schema = DATABASE() AND table_name = 'users' "
                        + "AND index_name = 'idx_mentor_fulltext' AND index_type = 'FULLTEXT'",
                Integer.class);
        assertThat(fulltextIndexes)
                .as("idx_mentor_fulltext must exist and be a FULLTEXT index")
                .isNotNull()
                .isPositive();

        // Soft delete (V81) must be present: later tests rely on the column existing.
        Integer deletedAtColumns = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = 'users' "
                        + "AND column_name = 'deleted_at'",
                Integer.class);
        assertThat(deletedAtColumns).isEqualTo(1);

        // Record the server's full-text configuration: innodb_ft_min_token_size is the
        // reason short keywords ("Go", "C", "R") need the LIKE fallback.
        Map<String, Object> fulltextSettings = jdbcTemplate.queryForMap(
                "SELECT @@version AS version, @@innodb_ft_min_token_size AS min_token_size, "
                        + "@@innodb_ft_enable_stopword AS stopwords_enabled");
        System.out.println("[mysql-schema] " + fulltextSettings);
    }

    private static Boolean toBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }
}
