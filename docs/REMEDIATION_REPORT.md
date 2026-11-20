# Remediation report

Evidence levels: **TESTED** (a test or command was run and its output is quoted),
**TESTED-PARTIAL** (part of the claim is covered by a run, part is not),
**READ** (found by reading, not reproduced), **UNVERIFIED** (could not be checked;
the reason is given), **DISPROVED** (the premise was wrong; nothing changed).

No row in this document is allowed to claim more than its evidence supports.

---

## Phase 0 — baseline and re-check (no behaviour changes)

Branch `phase0-baseline`. No production or test code was modified in this phase.

### Baseline, measured on this machine, 2026-11-16

| Suite | Command | Result |
|---|---|---|
| Backend | `mvn -B verify` | **BUILD SUCCESS** — 894 tests, **0 failures, 0 errors**, 4 skipped, 80 test classes; "All coverage checks have been met" |
| Backend static analysis | (part of `verify`) | Checkstyle **80** violations, PMD **455** — both report-only (`failOnViolation=false`), so they do not gate the build |
| Frontend | `npm run lint` | exit 0 |
| Frontend | `npm test` (`vitest run`) | **47 files, 397 tests passed**, exit 0 |
| Frontend | `npm run build` | exit 0, `built in 6.12s` |

Build size at baseline (`frontend/dist`): **6.1 MB total, 3.6 MB of JS**. Largest
chunks: `exceljs` 912 KB, `pdf` 420 KB, `admin` 296 KB, `canvas` 196 KB,
`vendor` 180 KB.

The single failure recorded in `docs/DEVOPS_BASELINE.md`
(`BookingLifecycleIntegrationTest.givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes`)
**passes now** — it was fixed by the `bookings.payment_status` mirror commit that
is already on `main`. Baseline is therefore green before any change in this brief.

### Which database the tests use

| Evidence | Value |
|---|---|
| Test files that pin `jdbc:h2` in their `@SpringBootTest` properties | **24** |
| Classes tagged `@Tag("mysql")` | **3**: `MySqlSchemaValidationTest`, `MentorSearchPriceRangeMySqlTest`, `MentorSearchQueryCountMySqlTest` |
| `maven-surefire-plugin` (default run) | `<excludedGroups>mysql</excludedGroups>` — the three tagged classes do **not** run in `mvn -B verify` |
| `mysql-tests` profile | `<groups>mysql</groups>`, `excludedGroups` overridden empty — runs only the tagged classes |
| `application.yml` datasource | `jdbc:mysql://localhost:3306/mentorly` unless `SPRING_DATASOURCE_URL` is set |
| CI (`backend-ci.yml`) | `mysql:8.4` (`skill_test`, root/testpass123) and `redis:7` service containers |

So: the default suite is H2; real-MySQL coverage exists only behind the tag, and
that tag is **not** part of `mvn -B verify`.

**Proposal (needs your approval, see the question at the end of the phase):** put
the Phase 1 concurrency test behind the existing `@Tag("mysql")` + `mysql-tests`
profile rather than adding Testcontainers. It needs no new dependency, no Docker
daemon, and it can run here against the local MySQL 8.0 server (which I have
already proven works for the three tagged classes: 7 tests passed locally).

### Regression check of items that look fixed (reading only, no code changed)

| Item | Covering test | Would it fail if the fix were reverted? |
|---|---|---|
| Scheduler lock release | `SchedulerLockServiceTest.runIfLeaderReleasesLockAndClosesConnectionWhenTaskThrows`, `…ReleasesTheLockOnlyAfterTheTaskReturned`, `…TerminatesConnectionWhenReleaseDoesNotSucceed`; `SchedulerLockServiceH2IntegrationTest.repeatedRunsNeverLeaveTheLockOnAPooledConnection` | **Yes** — each asserts `RELEASE_LOCK` on the same borrowed connection / `abort` on the pooled one |
| Generic login error | `AuthServiceTest.loginUnknownAccountReturnsGenericInvalidCredentials`; `AuthRateLimitIntegrationTest.disabledAccountLookAlikeAnUnknownAccountUntilThePasswordIsProven` | **Yes** — asserts the same `INVALID_CREDENTIALS` 401 for both cases |
| Per-account login throttle (V82) | `AuthRateLimitIntegrationTest.login_allowsFiveFailedAttemptsThenBlocksTheSixth`, `…blockedLoginAttempt_doesNotExtendTheWindow`, `…successfulLogin_resetsTheFailureCounter`, `…login_worksAgainAfterTheWindowExpires` | **Yes** — each drives the counter through the API. Migration `V82__account_login_attempts.sql` is present |
| `/complete` is confirmation-only | `BookingCompletionConfirmationTest.confirmSessionCompletion_rejectsIfNotAwaitingConfirmation`, `…bothConfirm_completesBooking`, `…rejectsDuplicateConfirmation`; `BookingDirectCompletionTest` | **Yes** — they assert a single participant cannot complete the booking |
| Unified cancel/refund | `BookingCancellationRefundTest.walletEscrow_refundsWalletExactlyOnce(String endpoint)` and its siblings (parameterised over **both** cancel endpoints), `repeatedCancellation_neverCreatesSecondRefundEntry` | **Yes** — the parameterisation is exactly what proves the two endpoints agree |
| Booking row lock | `BookingConcurrencyTest` (4 tests), `BookingLifecycleServiceTest` | **TESTED-PARTIAL** — the concurrency tests pass, but they run on **H2**, and none asserts that the lock itself is taken; reverting `findByIdWithLock` → `findById` could still pass them. This is a gap for Phase 1 |
| `BookingListItemResponse` | `BookingLifecycleIntegrationTest…thenPaymentSerializes` (asserts flat `paymentStatus` and `payment` absent) | **Yes** — reverting to entity serialisation fails both assertions |
| Batch mentor scoring | `MentorSearchQueryCountMySqlTest` — `[perf] search size=20 statements=6, size=50 statements=6` | **Yes**, but it is `@Tag("mysql")` and therefore **excluded from `mvn -B verify`**. Gap: nothing in the default suite catches a returned N+1 |
| Single-EXISTS price filter | `MentorSearchPriceRangeMySqlTest` (6 tests) | Same gap — MySQL-tagged only |
| `getRequestKey` / GET dedupe | `frontend/src/api/clientDedupe.test.js`, plus `clientSentry.test.js` | **Yes** for dedupe; the helper lives in `src/api/client.js` (not `services/client.js`) |
| `clearGetCache` on auth change | `frontend/src/api/clientDedupe.test.js` | **Yes** |
| `cache.js` removed | no file at `frontend/src/services/cache.js`, and no import of it anywhere in `src` | n/a — confirmed absent |

### Other baseline observations (for later phases, nothing changed)

- **7 dead test files** exist with a `.broken` suffix, so they are never compiled:
  `AuthServiceTest.java.broken`, `RefreshTokenSessionCleanupServiceTest.java.broken`,
  `BookingControllerServiceTest.java.broken`, `BookingChatWebSocketHandlerTest.java.broken`,
  `DirectChatWebSocketHandlerTest.java.broken`, `BookingPaymentWalletE2ETest.java.broken`,
  `PaymentControllerServiceTest.java.broken`. Several shadow real test classes of the
  same name. I have not deleted them (deleting files needs your approval).
- The three `@Tag("mysql")` classes were run locally in an earlier session and pass
  against MySQL 8.0 (`mentorly_perf` schema); they have **not** been run against
  `mysql:8.4`, which is what CI uses.
