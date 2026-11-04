# scripts/perf

Local-only tooling for the database/search performance work. **Nothing in here runs
automatically** — no Maven plugin, no CI step, no profile executes these files. You have to
invoke them by hand, against a disposable schema.

## Files

| File | Purpose |
|---|---|
| `seed_mentors.sql` | Fills an already-migrated schema with ~22k users (20k APPROVED mentors + 2k learners), 40k sessions, 40k COMPLETED bookings and 36k reviews. |

## Why a `mysql` tag instead of Testcontainers

The mentor-search queries use `MATCH ... AGAINST`, which does not exist on H2, so they
cannot be covered by the default test suite. Testcontainers was rejected because **Docker is
not installed on this development machine** (`docker: command not found`), while CI already
provisions a real MySQL 8.4 service container. The chosen route is a JUnit tag:

- `backend/src/test/java/**` tests annotated `@Tag("mysql")` are **excluded** from the
  default build (`maven-surefire-plugin` → `<excludedGroups>mysql</excludedGroups>`).
- The `mysql-tests` profile runs *only* those (`<groups>mysql</groups>`).

```bash
cd backend
mvn test -Pmysql-tests -Dtest=MySqlSchemaValidationTest   # migrate an empty schema
```

Connection details come from `MySqlTestSupport`, which reads `TEST_MYSQL_URL`,
`TEST_MYSQL_USER`, `TEST_MYSQL_PASSWORD` and otherwise falls back to
`jdbc:mysql://localhost:3306/mentorly_perf`, `root` / `12345`. It refuses to run against a
non-MySQL datasource or a MySQL 5.x server.

> Point `TEST_MYSQL_URL` at a **throwaway** schema. These tests insert rows.

## Seeding

```bash
mysql -u root -p -e "DROP DATABASE IF EXISTS mentorly_perf;
                     CREATE DATABASE mentorly_perf CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"

cd backend
TEST_MYSQL_URL='jdbc:mysql://localhost:3306/mentorly_perf?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC' \
  mvn test -Pmysql-tests -Dtest=MySqlSchemaValidationTest

mysql -u root -p mentorly_perf < ../scripts/perf/seed_mentors.sql
```

Takes ~15 s and prints the row counts it created. It is idempotent only after dropping the
schema; on a populated schema the unique `email` / `username` keys reject the second run.

### What the data is shaped for

- **Two sessions per mentor at deliberately different prices** — a cheap one (20–139) and a
  premium one (300–1299). That is what exposes the two-`EXISTS` price-range bug: a mentor
  whose sessions are 139 and 900 "matches" `[500, 600]` even though no session is in range.
- **Skills cycles through short tokens** (`Go`, `C`, `C++`, `R`, `AI`) as well as long ones
  (`Java, Spring Boot, MySQL`), so `innodb_ft_min_token_size = 3` behaviour is exercised.
- **10% of mentors get no reviews** and are still returned, which pins the `0.0` / `0` / `null`
  defaults that the golden search test asserts.
- Learner ids are **not** contiguous (earlier migrations already seed users), so the seed
  maps learners by row number, never by arithmetic on `id`.

## Baselines

Captured numbers and the exact reproduction steps live in
[`docs/DB_PERFORMANCE_BASELINE.md`](../../docs/DB_PERFORMANCE_BASELINE.md).
