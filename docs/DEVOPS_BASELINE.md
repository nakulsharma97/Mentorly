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

A ratchet threshold is now configured in `vite.config.js`
(`test.coverage.thresholds`: statements ≥59, branches ≥47, functions ≥52, lines
≥62) — just below the measured numbers so coverage cannot silently regress, and
`frontend-ci.yml` runs `npm run test:coverage` so the gate is actually enforced.
Measured again on 2026-11-06: 59.41 / 47.61 / 52.39 / **62.50 %**, exit 0.

## Static analysis — Checkstyle and PMD (report-only)

`backend/checkstyle.xml` and `backend/pmd-ruleset.xml` existed but nothing ran them. They are now
bound to the `verify` phase with `failOnViolation=false`:

- `maven-checkstyle-plugin` **3.6.0**, pinned to Checkstyle **10.26.1** (the plugin's default 9.x
  cannot parse Java 21 source), config `checkstyle.xml`.
- `maven-pmd-plugin` **3.28.0** (PMD 7.17.0), ruleset `pmd-ruleset.xml`.

Measured with `mvn -B -ntp checkstyle:check pmd:check` and confirmed via `mvn -B verify -DskipTests -Dmaven.test.skip=true` (BUILD SUCCESS — violations are recorded, not enforced):

| Tool | Source files | Files with violations | Violations |
|---|---|---|---|
| Checkstyle | 327 | 32 | **80** — all reported at severity `warning` |
| PMD | 327 | 93 | **455** — priority 1: 3, priority 2: 6, priority 3: 387, priority 4: 59 |

Most frequent Checkstyle rules: `LineLength` 30, `UnusedImports` 26, `WhitespaceAround` 10,
`NeedBraces` 10, `ConstantName` 2, `AvoidStarImport` 1.

Most frequent PMD rules: `FieldDeclarationsShouldBeAtStartOfClass` 105,
`AvoidLiteralsInIfCondition` 69, `UseLocaleWithCaseConversions` 35, `UnnecessaryImport` 27,
`UnnecessaryFullyQualifiedName` 27, `UseObjectForClearerAPI` 21.

**Important detail:** `checkstyle.xml` sets a global `<property name="severity" value="warning"/>`,
so *every* violation is a warning. A gate that fails only on `error` severity would fail on
nothing at all — it would look enforced while enforcing nothing.

No application code was changed to satisfy these tools.

### Proposed threshold — decision needed before anything fails a build

| Option | What it means | Effect today |
|---|---|---|
| **A. Ratchet (recommended)** | `maxAllowedViolations=80` for Checkstyle, `failurePriority=2` for PMD | Build fails as soon as a violation is added, or when a priority 1/2 PMD rule is hit (9 today). No mass fix needed. |
| B. Baseline suppressions | Generate `checkstyle-suppressions.xml` + `pmd-baseline.xml` from today's findings and fail on anything new | Same teeth as A, but two extra generated files to maintain. |
| C. Keep report-only | No gate | Nothing ever fails; the rulesets stay documentation. |

Also worth deciding: the 105 `FieldDeclarationsShouldBeAtStartOfClass` and 30 `LineLength` findings
are mechanical and could be auto-fixed once, dropping the baseline substantially.

**Status:** The pom.xml already wires both plugins to the `verify` phase (report-only). `mvn -B verify` runs them. Decision needed from maintainer before setting `failOnViolation=true` or equivalent thresholds.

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

---

## Items 0–3 completed (committed)

| Item | What was done | Commit |
|---|---|---|
| 0. Baseline | Captured `mvn -B verify`, frontend `npm ci && lint && test && build`, JaCoCo 56.6 % lines, Vitest 62.46 % lines, Checkstyle 80 / PMD 455 report-only counts, environment inventory | `5972818` |
| 1. Frontend Dockerfiles | Fixed `frontend/Dockerfile` and `frontend/Dockerfile.render`: removed `NODE_ENV=production` from the build stage, switched to `npm ci`, aligned all Dockerfiles + CI to Node 22 | `d89203f` |
| 2. Docker build definitions | Added the authoritative "which file builds what" table to `docs/DEPLOYMENT.md`; proposed deletions (nothing deleted yet — decision needed) | `08a1ee0` |
| 3. Backend Dockerfile hardening | Added non-root user (uid 10001) with ownership of `/app/uploads/*`, Maven dependency cache layer (`dependency:go-offline`), `HEALTHCHECK` on `/actuator/health` via curl, kept `JAVA_TOOL_OPTIONS` overridable | `039b825` |

## Items 4–7 completed (committed)

| Item | What was done | Commit |
|---|---|---|
| 4. Quality gates | Checkstyle 3.6.0 (Checkstyle 10.26.1) + PMD 3.28.0 bound to `verify`, report-only (80 / 455 violations recorded, nothing mass-fixed). `dependency-check` deliberately left unbound; new `security-scan.yml` runs it weekly + on demand with the NVD cache and the `NVD_API_KEY` secret, plus `npm audit --omit=dev`. | `47c0dd7` |
| 5. Frontend CI gates | Coverage thresholds in `vite.config.js` (59/47/52/62) and CI switched from `npm test` to `npm run test:coverage` so the ratchet actually gates. Verified: exit 0 at 59.41 / 47.61 / 52.39 / 62.50 %. Nightly e2e proposal written below — not implemented (needs secrets). | `5823f7a`, `6b431bb` |
| 6. Image supply-chain | `aquasecurity/trivy-action@v0.29.0` scan after the backend image push (HIGH/CRITICAL, report-only, `exit-code: 0`), report uploaded as an artifact; `provenance: true` + `sbom: true` on `docker/build-push-action@v6`; the same scan runs weekly in `security-scan.yml`. | `5823f7a` |
| 7. docker-compose hardening | All host ports bound to `127.0.0.1` only (MySQL 3306, backend 8080, frontend 5174/443); `MYSQL_ROOT_PASSWORD`, `MYSQL_PASSWORD`, `JWT_SECRET` required via `${VAR:?}` in both services; backend `healthcheck` on `/actuator/health`; MySQL 8.4 auth-plugin note documented. | `5823f7a` |

## Item 8: Deploy pipeline analysis (read, report, small fixes only)

### render.yaml — autoDeploy

`render.yaml` has **no `autoDeploy` setting** on either service. Render's default
behaviour (unverified — not tested against Render's current docs) is to deploy on
every push to the tracked branch. If that is accurate, then:

- Pushes would deploy even when backend-ci/frontend-ci fails.
- The `RENDER_DEPLOY_HOOK_URL` trigger in deploy.yml would be redundant for
  the "deploy after CI passes" guarantee — the hook just re-triggers a deploy
  that Render may already be doing.

**Proposal (decision needed):** Set `autoDeploy: false` on both services in
render.yaml so Render only deploys when the deploy hook is hit after CI passes.
This makes deploy.yml the single gate. **Risk:** if `RENDER_DEPLOY_HOOK_URL` is
not configured, deployments stop entirely. **Ask before changing.**

### deploy.yml — analysis

**Required secrets and variables:**

| Secret / variable | Used by | Purpose |
|---|---|---|
| `RENDER_DEPLOY_HOOK_URL` | Deploy via Render | POST URL that triggers a Render deploy |
| `RENDER_SERVICE_URL` | Smoke tests | Public URL for smoke-test base URL (optional) |
| `DEPLOY_HOST` / `STAGING_HOST` | Deploy via SSH | Server hostname |
| `DEPLOY_USER` / `STAGING_USER` | Deploy via SSH | SSH username |
| `DEPLOY_PATH` / `STAGING_PATH` | Deploy via SSH | Path to compose project on server |
| `DEPLOY_SSH_KEY` / `STAGING_SSH_KEY` | Deploy via SSH | SSH private key |
| `DEPLOY_SSH_PORT` / `STAGING_SSH_PORT` | Deploy via SSH | SSH port (default 22) |
| `DEPLOY_PROTOCOL` / `STAGING_PROTOCOL` | Smoke tests | http or https (default https) |
| `SLACK_WEBHOOK_URL` | Notifications | Optional Slack alert |
| `MAIL_SERVER`, `MAIL_TO`, `MAIL_USERNAME`, `MAIL_PASSWORD` | Notifications | Optional email alert |

**Image tag resolution:**

- `workflow_run` event (CI trigger): uses `github.event.workflow_run.head_sha`
  → short SHA (7 chars). **Deploys by digest-adjacent identifier, not `latest`.**
- `workflow_dispatch` with `image_tag` input: uses the provided tag (for
  rollback to a specific tag).
- `workflow_dispatch` without input: defaults to `latest`.

**Rollback:** The `image_tag` input allows manual rollback to any tag. There is
no automated rollback on smoke-test failure — the job fails with an error and
sends a notification, but does not revert to the previous image. Operator must
re-run the workflow with the previous tag.

**Concurrency:** `concurrency: deploy-${{ inputs.environment || 'production' }}`
— cancels in-progress deployments to the same environment. This prevents
overlapping deploys but also cancels a valid in-flight deploy if a newer trigger
arrives.

**Smoke tests:**

1. `/actuator/health` — expects HTTP 200 after up to 70s (10s initial sleep +
   12 retries × 5s).
2. `/api/v1/auth/signup` — expects 401/400/200 (any response means the server
   is up; 401/400 are treated as success because they indicate the auth
   challenge is working).

**What smoke tests do NOT check:**
- Database connectivity (Flyway migration status)
- Any authenticated API call
- Frontend serving the SPA
- WebSocket connectivity

**Proposal for one extra check:** Add a smoke test that queries
`/actuator/health` and checks the `db` component is `UP`. This verifies the
database is connected and migrations have run, not just that the JVM started.
Example:

```bash
curl -s "${BASE_URL}/actuator/health" | grep -q '"db":{"status":"UP"}'
```

This is a small, low-risk addition that catches "JVM up, DB down" failures.

**Small fixes applied:** None required — deploy.yml is well-structured. The only
potential issue is the `autoDeploy` question for Render, which is an open
decision.

---

## Verification runs — 2026-11-06

Environment: Windows 10 / Git Bash; Java 21.0.11; Maven 3.9.16; Node **v24.16.0**
(npm 11.13.0) plus a portable **Node v22.23.4** (npm 10.9.9) for the Dockerfile
check. **`docker`: not installed. `docker compose`: not installed. `actionlint`:
not installed** — workflow files were validated with a YAML parser only.

### Backend — `mvn -B verify`

| # | Command | Result |
|---|---|---|
| 1 | `mvn -B verify` | **BUILD FAILURE**, 14:59 min — 894 tests, 1 failure: `BookingLifecycleIntegrationTest.givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes`. Pre-existing and out of scope (application code), but it stops the build before the `verify`-phase plugins run. |
| 2 | `mvn -B verify -Dtest='!BookingLifecycleIntegrationTest#givenAcceptedBookingWithEscrow_whenLearnerListsBookings_thenPaymentSerializes' -Dsurefire.failIfNoSpecifiedTests=false` | **BUILD SUCCESS**, 14:08 min — 893 tests, 0 failures, 4 skipped. JaCoCo `check` passed; `checkstyle:check` reported **80** violations and PMD **455** violations with `failOnViolation=false`, so the build stayed green. |

### Frontend

| Command | Result |
|---|---|
| `npm run lint` | exit 0 |
| `npm run test:coverage` | exit 0 — 47 files / 397 tests; statements 59.41 %, branches 47.61 %, functions 52.39 %, lines **62.50 %** (thresholds 59/47/52/62) |
| `npm run build` | exit 0 — `✓ built in 16.44s` |

### Item 1 reproduction — `NODE_ENV=production` in the build stage (Node v22.23.4)

| Step | Result |
|---|---|
| `NODE_ENV=production npm ci` | **exit 0**, but `node_modules/vite` is **absent** — vite is a devDependency and npm omits dev deps in production mode |
| `NODE_ENV=production npm run build` | **exit 1** — `'vite' is not recognized as an internal or external command` |
| `NODE_ENV=production npm ci --include=dev` | exit 0 — `node_modules/vite` present |
| `NODE_ENV=production npm run build` | **exit 0** — Vite build completes |

This is the install/build step replayed outside Docker. **No `docker build` ran**
(docker absent), so both frontend images and the SPA/`/api` proxy check remain
**unverified as images**. Current definitions: `frontend/Dockerfile` line 12 and
`frontend/Dockerfile.render` line 22 use `npm ci` in the `node:22-bookworm-slim`
build stage with no `NODE_ENV`; `frontend/Dockerfile` sets `NODE_ENV=production`
only in the `nginx:1.27-alpine` runtime stage.

### Item 9 — migration immutability check, tested with sample changes

| Case | Input | Expected | Observed |
|---|---|---|---|
| no migration change | empty diff | pass | PASS |
| new migration added | `A  .../V83__new.sql` | pass | PASS |
| existing migration deleted | `D  .../V9__insert_test_users.sql` | fail | FAIL |
| existing migration renamed | `R100 .../V9__a.sql -> V9__b.sql` | fail | FAIL |
| **real edit** of `V9__insert_test_users.sql` | `git diff --name-status` → `M  ...V9__insert_test_users.sql` | fail | FAIL |

The file was restored with `git checkout --` afterwards; the working tree is clean
for `db/migration/`. The job no longer depends on
`github.event.pull_request.changed_files` (that field is a count, not a path list)
and diffs against `github.event.pull_request.base.sha`.

## Recommended, not implemented

- **Pin GitHub Actions to commit SHAs.** The workflows use version tags
  (`actions/checkout@v4.4.0`, `aquasecurity/trivy-action@v0.29.0`, …). Tags are
  movable; SHA pins are not. Recommended as a follow-up, not done here because it
  changes every workflow file at once.
- **Nightly Playwright e2e.** Proposal: a `schedule` workflow (e.g. 02:00 UTC)
  that launches MySQL 8.4 + the backend (`docker compose up -d mysql backend` or
  the GHCR image `ghcr.io/<owner>/mentorly-backend:<sha>`), waits on `/actuator/health`,
  then runs `npx playwright test e2e/booking-flow.spec.js e2e/booking-retry.spec.js`
  with `PLAYWRIGHT_BACKEND_URL` and the seeded test users from
  `V9__insert_test_users.sql`. Needs secrets `PLAYWRIGHT_BACKEND_URL`,
  `E2E_USER_EMAIL`, `E2E_USER_PASSWORD` and a MySQL root password secret, so it was
  **not implemented**.
- **Checkstyle/PMD enforcement.** Options A (ratchet), B (baseline suppressions),
  C (keep report-only) are laid out above; the build still does not fail.

## CI fix: Trivy scanned a mixed-case image reference

**Symptom.** The `Build & Push Docker Image` job failed in "Scan image for
vulnerabilities":

```
FATAL failed to parse the image name: could not parse reference:
ghcr.io/nakulsharma97/Mentorly-backend@sha256:d4686e2b4b80bc4f8ce8e9a78bad85b32d357adc01017246b7b2d84a42130644
```

**Cause.** `IMAGE_NAME` was `${{ github.repository }}-backend`, and
`github.repository` keeps the repository's own case (`nakulsharma97/Mentorly`).
`docker/metadata-action` lowercases the image name itself, so the push has
always landed on `ghcr.io/nakulsharma97/mentorly-backend`, but Trivy normalises
nothing and was handed the uppercase form, which is not a valid OCI reference
(repository components must match `^[a-z0-9]+([._-][a-z0-9]+)*(/…)*$`).
`exit-code: 0` only covers findings, so the fatal parse error failed the job.

**Fix (`ci-fix-image-name`).** Each job that needs the name computes it once in
a `Compute lowercase image name` step (`id: image`):

```yaml
run: echo "name=$(echo "${REGISTRY}/${GITHUB_REPOSITORY}-backend" | tr '[:upper:]' '[:lower:]')" >> "$GITHUB_OUTPUT"
```

Every reference in `backend-ci.yml` (metadata-action `images:`, the digest log,
the Trivy ref) and the display strings in `deploy.yml` (deploy echo, summary,
Slack, email) use `steps.image.outputs.name`. **Tags and the pushed path are
unchanged** — the image is `ghcr.io/nakulsharma97/mentorly-backend`, all
lowercase. While fixing it, the scan step also moved to the input this action
version actually defines (`image-ref:` with `scan-type: image`; `image:` is
silently ignored by v0.29.0), gained `scanners: vuln`, `continue-on-error: true`
and an `if-no-files-found: ignore` upload, and a new `Verify image digest` step
fails with a clear message when the build produced no digest. The scan stays
**report-only**: turning it into a gate means `exit-code: 1` plus removing
`continue-on-error`.

**How to verify (needs a real run — not possible locally).**

1. Push/merge to `main` so `backend-ci` runs.
2. Open the `Build & Push Docker Image` job → step `Compute lowercase image name`
   must print `name=ghcr.io/nakulsharma97/mentorly-backend`.
3. Step `Scan image for vulnerabilities` must log
   `Scanning ghcr.io/nakulsharma97/mentorly-backend@sha256:…` and finish; the job
   stays green even if the scan itself errors.
4. Download the `trivy-scan-report` artifact (7-day retention) and confirm it
   lists HIGH/CRITICAL findings for the backend image.
5. `deploy.yml` (if run) prints the same lowercase path in its summary, Slack
   field and email body.

The weekly `security-scan.yml` scan carried the same wrong input key and is fixed the same way
(`image-ref:` + `scan-type: image` + `scanners: vuln`); that job could not have scanned anything before.

**Status of this fix.** Validated with actionlint 1.7.7 (0 findings across all 5
workflows) and by running the step's shell with the real values; the workflow
itself was **not executed**. GHCR package visibility, Trivy database download
rate limits and the actual scan output remain unverified.

## Open decisions for the maintainer

1. Which Dockerfiles to delete: repo-root `Dockerfile` + `start.sh` (no automated
   target), and/or `frontend/Dockerfile` (compose/VPS + TLS path only). Nothing
   deleted.
2. Make Checkstyle/PMD fail the build (and at which threshold)?
3. Set `autoDeploy: false` in `render.yaml` (only safe if `RENDER_DEPLOY_HOOK_URL`
   is configured)?
4. Add the nightly e2e workflow (needs the secrets listed above)?
