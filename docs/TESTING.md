# Testing — how tests actually run

Last verified: 2026-11-06 (commands and counts below were produced on that day; see
`docs/REMEDIATION_REPORT.md` for the measured baselines).

## The three kinds of backend test

| Kind | How it runs | Count (2026-11-06) |
|---|---|---|
| Plain unit tests (Mockito, no Spring context) | default `mvn test` | majority of the 83 test classes |
| Integration tests on **H2 in-memory** | default `mvn test`; each class pins `jdbc:h2:mem:<name>` in `@TestPropertySource` / `@DynamicPropertySource` | **21 classes** pin `jdbc:h2` |
| Integration tests on **real MySQL 8** | `mvn test -Pmysql-tests`, `@Tag("mysql")` | **3 classes** |

`@SpringBootTest` appears in 23 classes. 20 of them pin H2, the other 3 are the
`@Tag("mysql")` classes, so **no default-suite test ever touches MySQL**.

## The one MySQL strategy (decided, no new dependency)

**JUnit tag `mysql` + the existing `mysql-tests` Maven profile + a real MySQL 8
server.** No Testcontainers, no embedded MySQL.

- `maven-surefire-plugin` sets `<excludedGroups>mysql</excludedGroups>`, so
  `mvn verify` stays green on a machine without a database.
- The `mysql-tests` profile flips that to `<groups>mysql</groups>`, so it runs
  *only* the tagged classes.
- Connection comes from `TEST_MYSQL_URL` / `TEST_MYSQL_USER` /
  `TEST_MYSQL_PASSWORD`, defaulting in code to
  `jdbc:mysql://localhost:3306/mentorly_perf`, `root` / `12345`.
  `MySqlTestSupport.assertMySql` refuses a non-MySQL product and any MySQL 5.x.

**Why not Testcontainers:** it is a new dependency (needs approval), it requires
Docker on the developer machine (there is none — `docker: command not found`), and
CI already provisions a `mysql:8.4` service container. The tag+profile route adds
no dependency and reuses both.

**Why MySQL at all:** the mentor-search predicates use `MATCH ... AGAINST`, and the
perf tests use `EXPLAIN` plus `innodb_ft_min_token_size`; H2 does not implement
`MATCH ... AGAINST`, so those tests cannot run on H2 even in MySQL compatibility
mode. `SELECT ... FOR UPDATE` and generated-column behaviour also differ enough
that a real server is the only honest target.

## Commands

```bash
# Everything that needs no database (this is what CI and PRs run first)
cd backend && mvn -B verify

# MySQL-only tests against a throwaway schema
mysql -u root -p -e "DROP DATABASE IF EXISTS mentorly_perf;
                     CREATE DATABASE mentorly_perf CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
cd backend
TEST_MYSQL_URL='jdbc:mysql://localhost:3306/mentorly_perf?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC' \
TEST_MYSQL_USER=root TEST_MYSQL_PASSWORD='<password>' \
  mvn test -Pmysql-tests

# One class only
TEST_MYSQL_URL=... mvn test -Pmysql-tests -Dtest=MySqlSchemaValidationTest
```

`scripts/perf/README.md` covers seeding ~22k mentors for the query-count and
EXPLAIN tests. **Nothing in `scripts/perf/` runs automatically** and it must never
be pointed at production or a shared database.

## The three tagged classes

| Class | Needs | In CI? |
|---|---|---|
| `db/MySqlSchemaValidationTest` | an **empty** schema (Spring runs Flyway V1 → latest at startup, then Hibernate `ddl-auto=validate`); asserts the FULLTEXT index and `users.deleted_at` exist | **yes** |
| `search/MentorSearchPriceRangeMySqlTest` | creates and deletes its own mentors/sessions | **yes** |
| `search/MentorSearchQueryCountMySqlTest` | the **~22k-row perf seed** ("schema is already migrated and seeded", asserts `content.isNotEmpty()`) | **no** — local only, by design. It passes locally: `[perf] search size=20 statements=6, size=50 statements=6` |

## CI

`backend-ci.yml` starts `mysql:8.4` and `redis:7-alpine` service containers and runs
`mvn -B verify` against MySQL via `SPRING_DATASOURCE_URL`. Because every
integration test overrides the datasource with H2, that container was **unused**
before PART 0. The job now also runs:

```yaml
- name: Run MySQL-only tests
  run: mvn -B test -Pmysql-tests -Dtest='MySqlSchemaValidationTest,MentorSearchPriceRangeMySqlTest'
  env:
    TEST_MYSQL_URL: jdbc:mysql://127.0.0.1:3306/skill_test?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC
    TEST_MYSQL_USER: root
    TEST_MYSQL_PASSWORD: testpass123
```

(`skill_test` is the service container's database; it is empty because no default
test touches MySQL, which is exactly what `MySqlSchemaValidationTest` wants.)

**Status: TESTED locally on MySQL 8.0; UNVERIFIED in CI.** The step needs no
Docker, only a MySQL server, and one is reachable at `127.0.0.1:3306`. The exact
test selection above was run on 2026-11-06 against the throwaway `mentorly_perf`
schema:

```
[INFO] Tests run: 7, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

Still unverified: the workflow itself has never executed, and CI's server is
`mysql:8.4` while the local one is **8.0**.

## Frontend

```bash
cd frontend
npm run lint
npm run test:coverage   # enforces the ratchet in vite.config.js: 59 / 47 / 52 / 62
npm run build
```

Playwright (`npm run test:e2e`) needs a running backend; `frontend-ci.yml` runs it
only when the `PLAYWRIGHT_BACKEND_URL` secret is configured.
