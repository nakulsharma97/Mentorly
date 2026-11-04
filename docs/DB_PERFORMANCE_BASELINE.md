# Database & search performance baseline

Measured on a **throwaway local database**, never production or a shared instance.

| | |
|---|---|
| Server | MySQL **8.0.46** (`localhost:3306`, `mentorly_perf`) |
| Schema | Flyway V1 → V82, applied to an empty schema (83 migrations incl. `V8.1`) |
| Data | `scripts/perf/seed_mentors.sql` — 20,000 APPROVED mentors, 2,000 learners, 40,000 sessions, 40,000 bookings, 36,000 reviews |
| Engine | InnoDB, `utf8mb4_unicode_ci` |
| CI server | MySQL **8.4** (`.github/workflows/backend-ci.yml` service container) |
| Production server | **Not pinned in this repo.** `render.yaml` points at Aiven for MySQL (free tier); the version must be read from the Aiven service Overview. Do not assume it matches 8.0.46. |

## Full-text configuration

```
@@version                = 8.0.46
@@innodb_ft_min_token_size = 3
@@innodb_ft_enable_stopword = 1
```

`innodb_ft_min_token_size = 3` is the reason the mentor search needs a `LIKE` fallback:
tokens shorter than three characters (`Go`, `C`, `R`, `AI`) are **not tokenised into the
full-text index at all**, so `MATCH ... AGAINST` can never find them.

Check the production value with:

```sql
SHOW VARIABLES LIKE 'innodb_ft_min_token_size';
SHOW VARIABLES LIKE 'innodb_ft_enable_stopword';
```

Both are server settings (`--innodb-ft-min-token-size`), not schema settings — changing
them requires a server restart and an `OPTIMIZE TABLE users` rebuild, and cannot be done
from a Flyway migration.

## Reproducing

```bash
# 1. disposable schema
mysql -u root -p -e "DROP DATABASE IF EXISTS mentorly_perf;
                     CREATE DATABASE mentorly_perf CHARACTER SET utf8mb4
                     COLLATE utf8mb4_unicode_ci;"

# 2. migrations (Flyway runs from V1; Hibernate then validates the entities)
cd backend
TEST_MYSQL_URL='jdbc:mysql://localhost:3306/mentorly_perf?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC' \
  mvn test -Pmysql-tests -Dtest=MySqlSchemaValidationTest

# 3. seed (never runs automatically)
mysql -u root -p mentorly_perf < ../scripts/perf/seed_mentors.sql
```

`mvn test -Pmysql-tests` runs only `@Tag("mysql")` tests; the default build excludes them,
so a machine without MySQL still gets a green `mvn verify`.

## Baseline: `GET /api/v1/search/mentors`

All timings are wall-clock from the `mysql` client **including ~20 ms of client startup**,
so treat them as relative. Three runs each, `keyword = 'java'` on 20,000 mentors.

| Query | Plan | Rows examined | Time (ms) |
|---|---|---|---|
| Keyword only (`q1`) | `type=ref` on `idx_users_role_last_active`; `Using where; Using filesort` | **11,000** (`filtered=0.10%`) | 313 / 482 / 392 |
| Keyword + price 500–600 (`q2`) | same ref access (**10,576** rows) + two `FirstMatch` EXISTS on `idx_sessions_mentor_status`; `Using temporary; Using filesort` | 10,576 | **1,326 / 1,220 / 1,566** |
| Count only (`q3`) | same ref access | 10,576 | 283 / 289 / 302 |
| `keyword = 'Go'` (`q4`, 2-char token) | same ref access | ~11,000 | 433 / 429 / 584 |

`EXPLAIN ANALYZE` for `q1`: `-> Limit: 20 row(s) (cost=1.85 rows=20) (actual time=170..171 rows=20 loops=1)`.

### What this shows

1. **`idx_mentor_fulltext` is not used.** The plan is `ref` on
   `idx_users_role_last_active` with `filtered=0.10%`: MySQL walks ~11,000 mentor rows and
   evaluates every `MATCH`/`LIKE` predicate on each one, then sorts them. The `OR` of a
   `MATCH` with six leading-wildcard `LOWER(col) LIKE '%…%'` predicates cannot be served by
   the FULLTEXT index.
2. **The price filter costs ~4x.** Two independent `EXISTS` subqueries per candidate row
   (plus a temporary table for the `DISTINCT`) take the same query from ~400 ms to
   ~1,300 ms — and, separately, they are also incorrect (see Item 2).
3. **Short keywords are not faster.** `'Go'` cannot use FULLTEXT (min token size 3), so it
   is purely a scan; it measured *slower* than `'java'`, which at least short-circuits on
   the `MATCH`.
4. **The count query is as expensive as the page query** (~290 ms for `q3`), because it
   repeats the same unfilterable predicate over the same 10,576 rows. Any list request pays
   it twice.

## Mentor search statement count (Item 1)

Counted with Hibernate statistics around the real controller bean
(`MentorSearchQueryCountMySqlTest`, `@Tag("mysql")`), no keyword, first page.

| Page size | Before | After |
|---|---|---|
| 20 mentors | **82 statements** | **6** |
| 50 mentors | **202 statements** | **6** |

The old code ran four aggregates per mentor (`averageRatingByMentorId`,
`countByMentorId`, `findMinPriceByMentorId`,
`countBySessionMentorIdAndBookingStatus`), i.e. `2 + 4N`. The batch version issues
two page/count statements plus four `GROUP BY` statements and is constant.

## Price-range filter (Item 2)

`searchMentorsAdvanced` and `countMentorsAdvanced` used two independent `EXISTS`
subqueries, one per bound, so each bound could be satisfied by a **different** session.
Measured on the seed, asking for `[500, 600]`:

| | |
|---|---|
| Mentors matched by the old predicate that own **no** session in `[500, 600]` | **13,980 of 20,000** |
| Example | mentor `2301` — sessions `41.00` and `601.00` |

The two bounds are now applied to the **same** session row (and skipped entirely when
neither bound is given, so mentors without sessions still appear unfiltered).

## Not yet measured here

Recorded so the gap is explicit rather than implied:

- **HTTP-level SQL statement counts for `GET /api/v1/bookings?size=200` and the learner
  dashboard** (mentor search is covered above) — these belong to Item 5.
- **HikariCP saturation** (`p95`, `pending`, `acquire time` at concurrency 5/15/25) — Item 7.
