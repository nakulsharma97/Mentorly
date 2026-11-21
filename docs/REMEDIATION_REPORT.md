# Remediation Report

Per-part record of the reliability / money / security / performance /
maintainability remediation. Every row states how far it was proved. Nothing here
is claimed as working without the command output that shows it.

## Evidence levels used in this document

| Level | Meaning |
|---|---|
| **TESTED** | A test or command was run here and its output is quoted or summarised. |
| **TESTED-PARTIAL** | Part of the path was executed; the remainder needs an environment this machine lacks (Docker, MySQL, a gateway, Actions). |
| **READ** | Established by reading the code, not reproduced. |
| **UNVERIFIED** | Could not be checked here; the reason is stated. |
| **DISPROVED** | The reported problem does not reproduce; the code was left unchanged. |

## Environment (limits that apply to every part)

| Thing | State |
|---|---|
| OS / shell | Windows 10, Git Bash |
| Java / Maven | Java 21.0.11, Maven 3.9.16 |
| Node | v24.16.0 (npm 11.13.0); portable v22.23.4 (npm 10.9.9) for Node-22 checks |
| Docker / docker compose | **not installed** — every image build and container run is UNVERIFIED |
| MySQL server | **8.0 reachable at 127.0.0.1:3306** (`root` / `12345`) with the throwaway `mentorly_perf` schema, already seeded with 22 000 users / 40 000 sessions. CI's service container is **8.4**: version parity is not proven. |
| GitHub Actions | cannot run locally — workflow logic is READ, YAML is parse-checked |
| Payment gateways | no live keys; gateway branches are exercised only through mocks/tests |

## Migration log

Rule: **never edit an existing `backend/src/main/resources/db/migration` file.**
New behaviour means a new file with the next free version.

| Fact | Measured 2026-11-06 | Command |
|---|---|---|
| Files in `db/migration` | **83** | `ls backend/src/main/resources/db/migration \| wc -l` |
| Highest version | **V82** (`V82__account_login_attempts.sql`) | `ls ... \| LC_ALL=C sort -V \| tail -3` |
| Next free version | **V83** | — |
| Note | a decimal version `V8.1` is present; sort versions numerically, never as strings. `MAX(version)` on the VARCHAR column returns **`9`** (string order), the real highest is **82** — order by `installed_rank` instead | measured read-only on `mentorly_perf` |

> **Correction to the brief:** it states the latest migration is V81 with 82 files.
> The folder actually holds **83 files up to V82**. The next free number for any
> migration in this work is therefore **V83**.

## Baselines (PART 0)

### Backend

| Run | Command | Result |
|---|---|---|
| Full | `mvn -B verify` | **BUILD FAILURE** — 894 tests, **1 failure**, 4 skipped, 14:59 min |
| Excluding the known failure | `mvn -B verify -Dtest='!BookingLifecycleIntegrationTest#givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes' -Dsurefire.failIfNoSpecifiedTests=false` | **BUILD SUCCESS** — 893 tests, 0 failures, 4 skipped, 14:08 min |
| After the PART 2 fix (M-01) | `mvn -B verify` | **BUILD SUCCESS** — 894 tests, **0 failures**, 4 skipped, 07:18 min; "All coverage checks have been met", Checkstyle 80 / PMD 455 still report-only |
| After PART 1 (REL-01, REL-02) | `mvn -B verify` | **BUILD SUCCESS** — **904 tests, 0 failures**, 4 skipped (10 new reliability tests) |
| After PART 3 (SEC-01) | `mvn -B verify` | **BUILD SUCCESS** — **907 tests, 0 failures**, 4 skipped; coverage gate met, Checkstyle 81 / PMD 458 still report-only |
| After PART 4 (PERF-01) | `mvn -B verify` | **BUILD SUCCESS** — **910 tests, 0 failures**, 4 skipped; coverage gate met, Checkstyle 81 / PMD 458 unchanged |
| After PART 5 (MAINT-01/02) | `mvn -B verify` | **BUILD SUCCESS** — **910 tests, 0 failures**, 4 skipped; coverage gate met |

The single failure was `BookingLifecycleIntegrationTest.givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes`
— pre-existing, in application code, and **it is why CI was red on `main` before any
of this work**. It is fixed in PART 2 as `M-01`.

Coverage from `backend/target/site/jacoco/jacoco.csv` (last run):

| Counter | Covered / total | Ratio | Gate |
|---|---|---|---|
| Lines | 8 072 / 14 261 | **56.60 %** | `LINE COVEREDRATIO ≥ 0.40` — **passing** |
| Branches | 2 741 / 6 597 | 41.55 % | none |

Static analysis at `verify` (both report-only, `failOnViolation=false`):
Checkstyle **80** violations, PMD **455**. `dependency-check-maven` is declared but
bound to no phase, so it never runs in a normal build; `security-scan.yml` runs it
weekly instead.

### Frontend

| Command | Result |
|---|---|
| `npm run lint` | exit 0 |
| `npm run test:coverage` | exit 0 — 47 files / 397 tests; statements 59.41 %, branches 47.61 %, functions 52.39 %, lines **62.50 %** (ratchet 59/47/52/62) |
| `npm run build` | exit 0 — `✓ built in 16.44s` |

### Test inventory (measured, not estimated)

| Fact | Value | Command |
|---|---|---|
| Backend test source files | 85 (83 contain `@Test`/`@ParameterizedTest`) | `find backend/src/test -name "*.java" \| wc -l` |
| `@Test` methods | 890 | `grep -rho "@Test\b" backend/src/test \| wc -l` |
| `@ParameterizedTest` methods | 6 | `grep -rho "@ParameterizedTest" backend/src/test \| wc -l` |
| Classes pinning `jdbc:h2` | 21 | `grep -rl "jdbc:h2" backend/src/test \| wc -l` |
| Classes with `@SpringBootTest` | 23 | `grep -rl "@SpringBootTest" backend/src/test \| wc -l` |
| Classes tagged `@Tag("mysql")` | 3 | `grep -rl '@Tag("mysql")' backend/src/test \| wc -l` |
| Frontend test/spec files | 60 | `find frontend/src frontend/e2e \( -name "*.test.*" -o -name "*.spec.js" \) \| wc -l` |

> **Corrections to the brief:** it states 316 main Java files, 66 backend test files
> with 813 test methods, and 58 frontend test/e2e files. Measured: **85** backend
> test files with **890** `@Test` + 6 parameterized methods, and **60** frontend
> test/spec files. The runtime case count is 894 because parameterized methods
> expand.

## PART 0 — shared test infrastructure

| ID | Problem | Evidence | Fix | Trade-off | Remains |
|---|---|---|---|---|---|
| T-00 | No agreed way to run MySQL-only tests; `@Tag("mysql")` classes could never run in CI | **TESTED** on local MySQL 8.0: the exact CI selection ran and passed (`Tests run: 7, Failures: 0, Errors: 0`) | Documented and implemented the tag `mysql` + `mysql-tests` profile route in `docs/TESTING.md`; added a `Run MySQL-only tests` step that executes the two self-contained tagged classes against the existing `mysql:8.4` service container | No Testcontainers: new dependency, needs Docker (absent), and CI already has a MySQL service | The workflow step itself has **never executed** (UNVERIFIED) and CI's server is 8.4 vs the tested 8.0. `MentorSearchQueryCountMySqlTest` stays local-only because it asserts against the 22k-row perf seed |
| T-01 | CI pays for a MySQL + Redis service container while no default test touches MySQL | **READ** (21 of 23 Spring tests pin H2; the other 3 are the tagged ones) | Covered by the T-00 step; the container is now actually queried | Adds ~1 min to `backend-ci` | Effect UNVERIFIED until the workflow runs |
| T-02 | No written record of what "green" means | TESTED | This file + `docs/TESTING.md` | — | Counts drift; re-measure per part |
| T-03 | No end-to-end checklist for the money and mentoring flows | READ | `docs/SMOKE_TEST.md` | Manual, not automated | Must be executed by hand; not run here |
| T-04 | PART 4.1 premise: mentor search runs 4 queries per mentor (N+1) | **DISPROVED on the statement-count axis** (TESTED): `MentorSearchQueryCountMySqlTest` passes — `[perf] search size=20 statements=6, size=50 statements=6` | No change made | — | A constant statement count does not prove the payload is correct; PART 4 must still run the golden equivalence test and re-read `scoreMentor` before touching it |

## PART 1 — reliability

| ID | Problem | Evidence | Fix | Trade-off | Remains |
|---|---|---|---|---|---|
| REL-01 | Every `@Scheduled` job dies on any database without MySQL advisory locks. `SchedulerLockService` runs `SELECT GET_LOCK(?, 0)` unconditionally, so on the H2 dev profile and in every `@SpringBootTest` it throws, the scheduler logs "Unexpected error occurred in scheduled task" each cycle, and the booking promotion, completion escalation and purges never run | **TESTED** — first failing test: `SchedulerLockServiceNonMySqlTest` (plain H2 pool, no alias) → 3 errors, `IllegalStateException: Could not acquire scheduler lock 'booking-lifecycle-promote'` caused by `Function "GET_LOCK" not found`. The same stack trace was already visible in every full `mvn verify` run | `SchedulerLockService` now falls back to a per-JVM `ReentrantLock` when the database rejects `GET_LOCK` as an unknown function, and caches that decision. A connectivity/permission failure is explicitly **not** treated as a missing function, so a broken MySQL deployment still fails loudly instead of silently running every job on every replica | One extra failing query on the first run against a non-MySQL database, then a warning once per process. The in-process lock is only correct for a single instance, which is exactly the H2 dev/test case | The MySQL path is unchanged and still covered by the alias-based `SchedulerLockServiceH2IntegrationTest` plus the tagged MySQL 8 test. Live multi-replica behaviour remains UNVERIFIED |
| REL-02 | Notifications are pushed to the WebSocket/STOMP transports inside the caller's transaction. A rolled-back booking, payment or dispute therefore still told both parties it happened, and a client that refetched on the push could read pre-commit state | **TESTED** — first failing tests: `NotificationAfterCommitTest.thePushWaitsForTheCommit` and `aRolledBackTransactionNeverPushes` (both `Never wanted here: webSocketHandler.broadcastToUser`) | `NotificationService` now registers the push as a transaction synchronization and delivers in `afterCommit`; callers without a transaction still get an immediate push. Failing pushes are logged rather than propagated, matching the existing STOMP rule | Delivery is now coupled to commit, so a very long transaction delays the realtime alert by its duration | Email delivery still runs inside the transaction (unchanged). Multi-transport ordering between the legacy handler and STOMP is unchanged |

## PART 2 — money correctness

| ID | Problem | Evidence | Fix | Trade-off | Remains |
|---|---|---|---|---|---|
| M-01 | `bookings.payment_status` was never written after its `PENDING` default, so a booking with money already in escrow still reported `PENDING` to `GET /api/v1/bookings` — and to the two gates that read that column (`Booking.isApprovedForJoin()`, the live-session join check) | **TESTED** — first failing check: `BookingLifecycleIntegrationTest.givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes` → `JSON path "$.data.content[0].paymentStatus" expected:<ESCROWED> but was:<PENDING>`. Cause confirmed by search: no `setPaymentStatus` call existed anywhere in `backend/src/main` | Mirror `payments.status` onto the booking at every money transition: `holdEscrowForAcceptedBooking`, `releaseEscrowForCompletedBooking` and `refundEscrowForCancelledBooking` in `BookingLifecycleService`; order creation, gateway verify (both outcomes), refund, cancellation refund and the admin status override in `PaymentService` (via the new `BookingRepository.findFirstByPaymentId`). The already-linked hold path stays a pure read | One extra booking UPDATE per money transition; `holdEscrow…` still deliberately writes nothing when a payment row already exists (two unit tests pin that) | Bookings written **before** this change keep a stale `PENDING` until their payment next changes — no backfill migration was added (it would consume V83 and nothing asks for one). Live gateway flows remain UNVERIFIED |

## PART 3 — security

| ID | Problem | Evidence | Fix | Trade-off | Remains |
|---|---|---|---|---|---|
| SEC-01 | The rate limiter keeps one counter per `path::clientIp` in a `ConcurrentHashMap` and never removes any of them, so the map grows for the life of the process. `/api/v1/search/**` is reachable anonymously, so a flood of distinct source addresses inflates it until the heap is gone — the rate limiter becomes the way to take the API down | **TESTED** — first failing tests: `EndpointRateLimitFilterRetentionTest.expiredClientWindowsAreReclaimed` (`still tracking 5001`) and `theWindowStoreIsBoundedUnderAFloodOfDistinctClients` (`it holds 12000`) | Expired windows (older than the one-minute window) are swept once the map is large, at most once a second so a flood cannot turn every request into an O(n) walk. A hard cap bounds memory if a flood of distinct clients still pushes past it | Sweeping is lazy: memory peaks at the cap (10 000 windows) before it is reclaimed. Above the cap the windows are cleared, so per-client limiting stops applying during such a flood — bounded memory was chosen over unbounded limiting | The counters are per-JVM, so N replicas multiply the effective limit by N. A shared (Redis) store is the real fix and was not attempted |
| SEC-02 | _Candidate:_ cookie-authenticated state changes without CSRF protection (`csrf().disable()`) | **DISPROVED** (READ): `JwtAuthenticationFilter.isCookieOriginTrusted` only honours the `access_token` cookie when `Origin` (or, for state-changing methods, `Referer`) matches an allowed origin, rejects the `null` origin literal, and demands proof of origin on POST/PUT/PATCH/DELETE. `JwtAuthenticationFilterCookieOriginTest` pins all of it | No change | — | Bearer-token requests are unaffected by design |
| SEC-03 | _Candidate:_ self-service privilege escalation via `PUT /api/v1/users/me/role` | **DISPROVED** (READ): `UserController.updateRole` rejects `UserRole.ADMIN` outright and clears mentor verification on a downgrade | No change | — | An admin can still change roles through the admin surface, which is intended |

## PART 4 — performance

| ID | Problem | Evidence | Fix | Trade-off | Remains |
|---|---|---|---|---|---|
| PERF-01 | Broadcast audience resolution hydrated whole `User` entities only to read their ids: `findAll()` for the "all users" scope (the entire users table, every column, in the persistence context), and the full-entity query for every role / verification / skill scope | **TESTED** — first failing tests: `AdminNotificationAudienceTest` (3/3 red: `expected: <[11, 12, 13]> but was: <[]>` because the id queries were never used) | Added id projections to `UserRepository` (`findEnabledUserIds`, `…ByRoleDesc`, `…ByRoleAndMentorVerified`, `…ByRoleAndSkill`, `…ByIdIn`) and switched `resolveAudience` to collect ids. Audience order on the role queries is preserved with the same `lastActiveAt DESC` ordering | One extra repository method per scope; `SESSION_PARTICIPANTS` and `VERIFICATION_REQUESTS` still walk their (bounded) entities because they filter on the related row | **No wall-clock benchmark was run.** The measured fact is the work removed: the audience no longer loads user rows at all — it reads ids. Payload/throughput numbers are UNVERIFIED. `SKILLS` matching still uses `LIKE '%…%'`, which cannot use an index |
| PERF-02 | _Premise from the brief:_ mentor search runs 4 queries per mentor on page 1 (N+1) | **DISPROVED** (TESTED, see T-04): `MentorSearchQueryCountMySqlTest` passes with a constant statement count — `[perf] search size=20 statements=6, size=50 statements=6` | No change | — | Statement count is not row count: the 22k-row seed shows constant statements, but response-time and payload were not measured |

## PART 5 — maintainability

| ID | Problem | Evidence | Fix | Trade-off | Remains |
|---|---|---|---|---|---|
| MAINT-01 | 86 classes opened with a placeholder Javadoc (`Encapsulates admin setting.`, `Encapsulates booking business logic.`) that restated the class name. In several files it sat on top of the real Javadoc, so the first thing a reader (or an IDE tooltip) showed was noise, and genuine documentation started one paragraph later | **TESTED (count)** — 86 classes matched `/\*\*\n \* Encapsulates …\.\n \*/` before; **0** after. `mvn -DskipTests compile` clean, full suite green after the removal | Removed the 84 single-line placeholder blocks outright; the two that were the opening line of a real Javadoc (`StompWebSocketConfig`, `FavoriteMentorService`) were rewritten into actual summaries | None — comments only, no code touched. 252 deleted lines across 84 files makes this diff noisy to review | No automated guard stops the pattern from returning; a source-hygiene check would be the follow-up |
| MAINT-02 | `docs/PRODUCTION_READINESS_GAP_ANALYSIS.md` claimed "Flyway migrations (V1-V15)" (83 files, `V1` … `V82`) and "simulated gateway adapters" (Razorpay and Stripe adapters are real; only the tests mock them) | **READ** — the two claims contradicted `backend/src/main/resources/db/migration/` and `payment/RazorpayAdapter.java` / `StripeAdapter.java` | Corrected both claims | — | The rest of that document was not re-audited line by line |
| MAINT-03 | _Candidate:_ the 10 % platform fee is duplicated in the admin payout path | **DISPROVED** (READ): `PlatformFee` owns the arithmetic and both `BookingLifecycleService.releaseEscrowForCompletedBooking` and `AdminService.releasePayment` read `app.booking.platform-fee-percent` with `PlatformFee.DEFAULT_PERCENT` as the fallback. No hardcoded `0.10` remains in the money code | No change | — | A configured value different from 10 % is not covered by an integration test |

## Still UNVERIFIED or open

| Item | Why |
|---|---|
| Docker builds of every Dockerfile | `docker` is not installed on this machine |
| `docker compose up` (incl. `mysql:8.4` auth-plugin flag) | `docker compose` is not installed |
| `@Tag("mysql")` suites passing on **MySQL 8.4** | tested only against the local **8.0** server |
| The new `Run MySQL-only tests` CI step | GitHub Actions cannot be run locally |
| Render `autoDeploy` default | external platform, not checked against Render docs |
| Live Razorpay / Stripe calls, webhook delivery | no live keys; tests use mocks |
| Production MySQL version | not observable from here |
