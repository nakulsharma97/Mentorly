# DevOps baseline

Captured on 2026-11-05 **before** any change in this task, on branch `main` at commit
`4c85abe` ("Report API failures once, and only when unexpected").

Everything below was actually executed on the machine described in
[Environment](#environment). Anything that could not be executed is listed under
[Not verified](#not-verified) instead of being claimed as passing.

## Environment

| Tool | Version / availability |
|---|---|
| OS | Windows 10 (MINGW64 / Git Bash, `DESKTOP-OQU0ENQ`) |
| Java | 21.0.11 (Oracle JDK, LTS) |
| Maven | 3.9.16 |
| Node | v24.16.0 |
| npm | 11.13.0 |
| MySQL client | 8.0 present; **no MySQL server or schema was used for these runs** |
| `redis-server` | not installed |
| **`docker`** | **not installed — every Docker result in this task is unverified** |
| **`docker compose`** | **not installed — unverified** |
| **`actionlint`** | **not installed — workflow YAML was validated with a YAML parser instead** |

## Backend — `mvn -B verify`

Run from `backend/`, no extra environment variables (CI's MySQL/Redis service
containers were **not** replicated: see [Not verified](#not-verified)).

### Run 1 — exactly `mvn -B verify` (the command CI runs)

| Item | Result |
|---|---|
| Command | `mvn -B verify` |
| Result | **BUILD FAILURE** |
| Duration | 8:02 |
| Tests | 894 run, **1 failure**, 0 errors, 4 skipped |
| Failing test | `com.mentorly.booking.BookingLifecycleIntegrationTest.givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes` |
| Assertion | `JSON path "$.data.content[0].paymentStatus" expected:<ESCROWED> but was:<PENDING>` (`BookingLifecycleIntegrationTest.java:431`) |

The failing assertion is part of an **uncommitted working-tree edit** that already
existed when this task started (`git status`: `BookingLifecycleIntegrationTest.java`,
`AdminServiceTest.java` and `SessionVisibilityIntegrationTest.java` modified).
`HEAD` asserted `$.data.content[0].payment.status`; the local edit asserts a flat
`paymentStatus` field. This is booking/payment application behaviour, which is out of
scope here, so it was **left untouched**.

Because the build stops at the test failure, JaCoCo never ran in this run.

### Run 2 — same build with only that one pre-existing failing method excluded

| Item | Result |
|---|---|
| Command | `mvn -B verify "-Dtest=!BookingLifecycleIntegrationTest#givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes" -Dsurefire.failIfNoSpecifiedTests=false` |
| Result | **BUILD SUCCESS** |
| Duration | 5:26 (warm local `~/.m2`) |
| Tests | 893 run, 0 failures, 0 errors, 4 skipped |
| JaCoCo gate | `jacoco:check` passed — enforced minimum is `LINE COVEREDRATIO 0.40` at `verify` |

### JaCoCo coverage (from `backend/target/site/jacoco/jacoco.csv`)

| Counter | Covered / total | Ratio |
|---|---|---|
| Instructions | 40 789 / 71 109 | 57.36 % |
| **Lines** | **8 072 / 14 261** | **56.60 %** |

The enforced gate is 40 %; the measured 56.60 % leaves ~16 points of headroom.

## Frontend — `npm ci && npm run lint && npm test && npm run build`

Run from `frontend/`, all with Node v24.16.0 / npm 11.13.0 and the committed
`package-lock.json`.

| Command | Result | Duration | Detail |
|---|---|---|---|
| `npm ci` | **exit 0** | ~2 min | 586 packages; lockfile unchanged |
| `npm run lint` | **exit 0** | 35 s | `eslint src --ext .js,.jsx --max-warnings=10`, 0 warnings |
| `npm test` (`vitest run`) | **exit 0** | 153 s | **47 test files, 397 tests, 0 failures** |
| `npm run build` (`vite build`) | **exit 0** | 13 s | `dist/index.html` + hashed `dist/assets/*` |
| `npm run test:coverage` | **exit 0** | 154 s | see below |

### Vitest coverage (`npm run test:coverage`)

`@vitest/coverage-v8` is already a devDependency, so no new package was needed.

| Metric | Value |
|---|---|
| Statements | 59.38 % |
| Branches | 47.57 % |
| Functions | 52.39 % |
| **Lines** | **62.46 %** |

No coverage threshold is configured yet (`vite.config.js` `test` block has no
`coverage.thresholds`), so these numbers are informational only.

## Not verified

| Thing | Why |
|---|---|
| `docker build` (any Dockerfile) | `docker` is not installed on this machine |
| `docker compose up` | `docker compose` is not installed |
| `docker run` / container health checks | same |
| GitHub Actions workflow execution | workflows cannot be run locally; only YAML structure was validated |
| Render deployment behaviour | external platform |
| `mvn -B verify` with CI's MySQL 8.4 + Redis service containers | no Redis available locally, and pointing the suite at the local MySQL 8.0 server would create/seed a schema in the user's own instance |
| `@Tag("mysql")` tests | excluded by the default surefire configuration (`excludedGroups=mysql`) |
| Playwright e2e | needs a running backend + frontend; not part of this baseline |
