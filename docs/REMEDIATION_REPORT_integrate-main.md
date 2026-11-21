# Remediation report

Evidence levels: **TESTED** (a test or command was run and its output is quoted),
**TESTED-PARTIAL** (part of the claim is covered by a run, part is not),
**READ** (found by reading, not reproduced), **UNVERIFIED** (could not be checked;
the reason is given), **DISPROVED** (the premise was wrong; nothing changed).

No row in this document is allowed to claim more than its evidence supports.

---

## Integration onto `main`

`main` had already absorbed the part1–part5 work (reliability, money, security, performance, maintainability), but
the Phase 1 money fixes and the CI image-name fix were still sitting on side branches. On top of `main` @ `280ebd6`:

- merged `phase1-money` (P1 session-price trust, P2 locked read + settled-payment guard, P3 constant-time
  signature comparison, P4 inline gateway retry, the MySQL concurrency suites, the Stripe idempotency key) — no
  conflicts;
- merged `ci-fix-image-name` (lowercase registry reference computed once per job, `image-ref` instead of the
  unknown `image` input, non-blocking report-only scan, digest guard, lowercase display strings) — no conflicts;
- fixed the same wrong Trivy input in `security-scan.yml` (the weekly backend image scan used `image:`, which
  `trivy-action@v0.29.0` does not define, so that job could never have scanned anything).

### Verification on the merged tree

| Suite | Result |
|---|---|
| `mvn -B verify` | BUILD SUCCESS — 919 tests, 0 failures, 4 skipped, coverage gate met |
| `mvn -B verify -Pmysql-tests -Djacoco.skip=true` (local MySQL 8.0) | BUILD SUCCESS — 19 tests, 0 failures |
| `actionlint 1.7.7` over all 5 workflows | 0 findings |
| frontend `npm run lint` / `npm test` / `npm run build` | lint exit 0, **47/47 test files**, build OK (4.29 s) |

### What is deliberately still open

- **Six `.broken` test files** remain, untracked and gitignored (deleting one is unrecoverable from git):
  `RefreshTokenSessionCleanupServiceTest`, `BookingControllerServiceTest`, `BookingPaymentWalletE2ETest`,
  `PaymentControllerServiceTest`, `BookingChatWebSocketHandlerTest`, `DirectChatWebSocketHandlerTest`. All six are
  `com.skillswap.*` snapshots from before the package rename. Not deleted (that needs an explicit decision).
- **`MessageAppNewChat.test.jsx`** stays a known flaky test (fails only under full-suite load).
- **Live-gateway, GHCR and GitHub Actions behaviour** cannot be verified on this machine: no Docker, no Razorpay or
  Stripe keys, and workflows cannot be executed locally.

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

## Phase 1 — money fixes (P1, P2, P3, P4)

Branch `phase1-money`, five commits, nothing merged or pushed.

| ID | Problem | Evidence | Failing first | Fix | Trade-off | Remains |
|---|---|---|---|---|---|---|
| P1 | `createPaymentOrder` trusted the client amount | **TESTED** | `PaymentServiceTest.createPaymentOrderRejectsAmountThatDoesNotMatchTheSessionPrice` — on the pre-fix service the proof test `amountBelowTheSessionPriceIsRejected` failed (2 failures against HEAD, 0 after) | Reads `session.getPriceAmount()`, rejects a null/zero price and any amount that does not `compareTo` equal | The client's amount is now only a claim; a stale session price in the UI turns into a clear 400 instead of a wrong charge | none |
| P2 | Unlocked load; a second intent could replace an ESCROWED link | **TESTED** | `PaymentServiceTest.createPaymentOrderRejectsEscrowedPayment` (+ RELEASED, COMPLETED) and `createPaymentOrderAllowsNewAttemptAfterInitiatedPayment` (+ FAILED, REFUNDED) | `findByIdWithLock`, then reject when the linked payment is ESCROWED/RELEASED/COMPLETED | Locking adds a row lock on the intent path; INITIATED/FAILED/REFUNDED remain replaceable, as before | The two-thread MySQL test is not written yet (see below) |
| P3 | Signature compared with `String.equals` | **TESTED** | `SecretComparisonTest` (5 cases: equal, same-length differ, different length, null either side, case) | `SecretComparison.constantTimeEquals` via `MessageDigest.isEqual`, used at `RazorpayAdapter:170`, `RazorpayAdapter:268`, `payout/RazorpayRouteService:552` | Constant-time on equal-length input; length is still observable, which every HMAC comparison shares | Other `equals` hits in the same files are placeholder-key checks (`DEFAULT_SECRET_PLACEHOLDER.equals(...)`), not signature material — left alone |
| P4 | `@Retryable(retryFor = Exception.class)` retried after the gateway had answered | **TESTED** | `PaymentServiceTest.createPaymentOrderDoesNotRetryAfterTheGatewaySucceeded` (fails on HEAD: 3 orders, passes after: 1) | Removed the method-level `@Retryable`; the gateway call is retried up to 3 times and every attempt reuses the same `orderId`, so a retry cannot orphan a second order | Loses the framework's exponential backoff for this method; the inline retry is fixed-delay (100 ms × attempt) and only 3 attempts | A gateway that ignores the re-used order reference could still create two orders; neither adapter does that, which is **READ**, not tested against the live API |

Default-build guard for the booking row lock (Gap 1): `BookingLifecycleLockingTest` (8 methods) passes with
`findByIdWithLock` and **fails 8/8** when `loadBookingWithLock` is reverted to `findById` — both runs quoted in the
session log.

CI: `backend-ci.yml` gains a `Run MySQL-only tests` step (`mvn -B verify -Pmysql-tests -Djacoco.skip=true`) using
the same `mysql:8.4` service and credentials. **UNVERIFIED** — the workflow has not been executed here; only its
YAML and the profile it selects were checked.

Frontend callers of `POST /api/v1/payments/intent`: all four send the session price —
`BookingFlowPage.jsx:181` and `:264` (`session.priceAmount`), `LearnerSessionsPage.jsx:1197`
(`booking.session.priceAmount`), `RequestPaymentModal.jsx:54` (`sessions/{id}.priceAmount`). No mismatch found, so no
product question was raised.

### Phase 1 follow-up — MySQL concurrency tests (written and run)

The fixtures of `BookingConcurrencyTest` were extracted unchanged into `BookingConcurrencyTestSupport`; the H2 class
is now a thin subclass with the same properties and tag (4/4 still green), and `BookingConcurrencyMySqlTest` runs the
same races against MySQL 8.0 with 3 rounds instead of 8 and explicit row cleanup.

| Test | Local MySQL 8.0 | Lock reverted to `findById` |
|---|---|---|
| `simultaneousLearnerAndMentorConfirmation_recordsBothAndPaysOnce` | PASS | **FAIL** (round 0: booking not COMPLETED) |
| `simultaneousAccepts_debitTheWalletExactlyOnce` | PASS | still PASS — **DISPROVED**: the single debit is guaranteed by the escrow/payment status check, not by the booking lock |
| `simultaneousEscrowRelease_paysMentorExactlyOnce` | PASS | still PASS — same reason (payment row lock) |
| `simultaneousCancelAndAccept_leaveOneConsistentOutcome` | PASS | still PASS |
| `PaymentIntentConcurrencyMySqlTest.simultaneousIntentsCannotReplaceAnEscrowedPayment` | PASS (both intents rejected, one payment row, link unchanged) | still PASS — **DISPROVED**: the settled-status guard does the work, not the lock |

Whole tagged selection locally: **19 tests, 0 failures** (4 booking races, 5 payment-intent runs incl. the four
inherited races, 1 schema validation, 6 price range, 3 query count).

The two DISPROVED rows matter: only the confirmation race proves the booking lock on MySQL. The other two scenarios
are protected by row-level payment checks, so the lock there is defence in depth rather than the load-bearing fix.

### P4 follow-up — idempotency keys

`StripeAdapter` used the static `PaymentIntent.create(params)` with **no** idempotency key, so a retry after a lost
response could create a second remote intent. It now passes `RequestOptions` with the internal order reference as the
key (`StripeAdapter.idempotencyOptions`). TESTED in `StripeAdapterTest.createOrderBuildsCorrectPaymentIntentRequestShape`
(the request options carry the key) and in
`PaymentServiceTest.gatewayRetriesReuseTheSameOrderReference` (3 attempts, 1 distinct order
reference). What Stripe does server-side with that key is **UNVERIFIED** — no live keys here.

`RazorpayAdapter` uses `razorpayClient.orders.create(JSONObject)`; razorpay-java 1.4.10 exposes no idempotency-key
parameter on that call, and Razorpay's idempotency is an HTTP header. **UNVERIFIED** whether the SDK sends one.

### P4 follow-up — lock hold time

`createPaymentOrder` now holds the booking row lock across up to three gateway attempts with 100/200 ms sleeps.
Stripe's documented defaults are 30 s connect / 80 s read (**READ**, not measured here), so the worst case is
3 × 110 s + 0.3 s ≈ **330 s** of lock hold with one pool connection each. `render.yaml` sets
`SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=5`, so five concurrent intents on one booking can occupy the whole pool
for minutes. Razorpay's client timeouts are configurable only through its own HTTP client and are **UNVERIFIED**.
Recommendation to be agreed: move the gateway call outside the transaction (create the order, then open a short
transaction to re-check and link) rather than shortening timeouts.

### Dead `.broken` test files

`*.broken` is listed in `.gitignore`, so these files are **untracked and invisible to git**: deleting one is
unrecoverable from history. That is why the earlier "remove dead .broken test files" commit could not exist. Six
remain; all six are pre-rename snapshots whose packages are still `com.skillswap.*`, which no longer exists (the
project package is `com.mentorly`), so none of them compiles today:
`RefreshTokenSessionCleanupServiceTest`, `BookingControllerServiceTest`, `BookingPaymentWalletE2ETest`,
`PaymentControllerServiceTest`, `BookingChatWebSocketHandlerTest`, `DirectChatWebSocketHandlerTest`.

The two chat handler tests go away with the P9 cleanup. Of the other four, `BookingControllerServiceTest` targets
`BookingControllerService`, which no longer exists (superseded by `BookingLifecycleService`), so it is not worth
restoring; the remaining three duplicate behaviour that current tests already cover
(`PaymentControllerIntegrationTest`, `RefreshTokenRotationIntegrationTest`/`AuthServiceTest`, and the booking
integration tests), so none is worth restoring as-is.

### Known flaky test

`frontend/src/modules/messages/MessageAppNewChat.test.jsx` failed once in the full 47-file run during Phase 1
("selecting a user creates the conversation … even when the follow-up list refresh is stale", 38 s, `AggregateError`)
and passes **5/5** when run alone (and 47/47 in the final full run). Baseline was 47/47. It is load/timing sensitive, not fixed in this phase.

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
