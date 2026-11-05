# Deployment Readiness Guide

This guide covers the final steps to prepare your Skill Swapping Platform for production deployment.

## Pre-Deployment Checklist

### 1. Environment Configuration

- [ ] Set all required environment variables (see [ENVIRONMENT_VARIABLES.md](ENVIRONMENT_VARIABLES.md))
- [ ] Configure GitHub Secrets (see [GITHUB_SECRETS_SETUP.md](GITHUB_SECRETS_SETUP.md))
- [ ] Database backups configured on production server
- [ ] SSL/TLS certificates installed and renewed automatically
- [ ] CDN configured for static assets (optional)

### 2. Backend Verification

```bash
# Compile and run all tests
mvn clean verify

# Run the dependency security check (also scheduled weekly in security-scan.yml)
mvn org.owasp:dependency-check-maven:check

# Check code coverage (the verify phase enforces >= 40% line coverage)
mvn test jacoco:report
# Open target/site/jacoco/index.html to verify coverage >= 40%

# Build the production image (context = backend/)
docker build -f backend/Dockerfile -t mentorly-api:local ./backend
```

### 3. Frontend Verification

```bash
# Install dependencies
cd frontend
npm install

# Run tests and build
npm run test
npm run build

# Verify output size in dist/
# Should be < 500KB for main bundle after gzip

# Optional: Run E2E tests in staging
npm run test:e2e
```

### 4. Database Migrations

Ensure all Flyway migrations are applied:

```bash
# Check migration status (migrations run automatically on app start)
# Expected migrations: V1-V82 completed (83 files; V8.1 sits between V8 and V9)
```

Migration history (earliest entries):

- V1-V11: Core schema
- V12: Booking cancel reason
- V13: Auth sessions and payment idempotency
- V14: Booking idempotency keys
- V15: Audit logs

Later migrations cover meeting integration, reports/moderation, the notification broadcast
center, demo-data purge, profile completion, username uniqueness, mentor verification,
learning paths, learner dashboard, daily tasks, session visibility, email-verification OTP,
wallet top-ups/withdrawals, Razorpay accounts and payouts, webhook events, the Google
Calendar token, site reviews, user soft deletion and per-account login throttling. The
authoritative list is the directory itself:

```bash
ls backend/src/main/resources/db/migration | sort -V | tail -5
```

### 5. API Endpoint Validation

Once backend is running, verify key endpoints:

```bash
# Health check
curl http://localhost:8080/actuator/health

# Swagger UI (for manual testing)
# Open http://localhost:8080/swagger-ui.html

# Metrics endpoint (for monitoring)
curl http://localhost:8080/actuator/metrics
```

### 6. Security Review

- [ ] All security headers configured (see [SECURITY_HEADERS.md](SECURITY_HEADERS.md))
- [ ] CORS origins restricted to production domains
- [ ] JWT secret is strong (32+ characters, random)
- [ ] Database credentials are strong and not in source code
- [ ] OAuth2 client IDs/secrets configured for production apps
- [ ] No debug logs enabled in production
- [ ] Rate limiting thresholds tuned for expected load

### 7. Monitoring & Observability

- [ ] Prometheus metrics scrape configured
- [ ] Grafana dashboards created (optional but recommended)
- [ ] Error tracking (Sentry or similar) configured
- [ ] Log aggregation (ELK, DataDog, etc.) configured
- [ ] Alerts set up for critical thresholds
- [ ] On-call rotation scheduled for first 24h post-deploy

### 8. Performance Testing

```bash
# Run load test (see LOAD_TESTING_GUIDE.md for detailed setup)
# Expected performance:
# - API response time: < 500ms p95
# - Throughput: > 100 requests/sec
# - Error rate: < 0.1%
```

### 9. Rollback Plan

- [ ] Rollback procedure documented and tested
- [ ] Previous database backup available
- [ ] Docker images tagged for quick rollback
- [ ] Feature flags configured (if using)
- [ ] Runbook linked in incident channel

See [MIGRATION_ROLLBACK_PLAYBOOK.md](MIGRATION_ROLLBACK_PLAYBOOK.md) for detailed rollback steps.

### 10. Audit & Compliance

- [ ] Audit logging enabled (see [AUDIT_LOGGING.md](AUDIT_LOGGING.md))
- [ ] Privacy policy reviewed and linked
- [ ] GDPR compliance checked (if applicable)
- [ ] Data retention policy implemented
- [ ] PCI-DSS compliance verified (if handling payments)

## Docker build definitions — which file builds what

Four Docker build definitions exist. This table is the authoritative map; keep it in
sync when a target changes.

| Dockerfile | Used by | Build context | Runtime shape |
|---|---|---|---|
| `backend/Dockerfile` | `render.yaml` → service `mentorly-api`; `backend-ci.yml` (pushes the image to GHCR on `main`/release); `docker-compose.yml` service `backend`; `docker-build.yml` (build-only check) | `backend/` | Spring Boot JAR on `eclipse-temurin:21-jre`, port 8080 |
| `frontend/Dockerfile.render` | `render.yaml` → service `mentorly-web`; `docker-build.yml` (build-only check) | `frontend/` | nginx serving the Vite bundle on `$PORT`, plain HTTP (Render terminates TLS), proxies `/api`, `/oauth2`, `/login/oauth2`, `/ws` to `${BACKEND_URL}` |
| `frontend/Dockerfile` | `docker-compose.yml` service `frontend`, and therefore the SSH deploy path in `deploy.yml` → `scripts/deploy.sh` → `docker compose up`, which builds it on the server | `frontend/` | nginx with **TLS on 443** plus an HTTP→HTTPS redirect, proxies to `http://backend:8080` on the compose network |
| `./Dockerfile` + `start.sh` (repo root) | **Nothing automated.** `render.yaml` sets `dockerfilePath` and `dockerContext` on both services, compose builds from `backend/` and `frontend/`, and `deploy.yml` pulls the prebuilt backend image. Only referenced by `docs/DEPLOY_RENDER_AIVEN.md` as a manual fallback for Render's default `./Dockerfile` | repo root | one container running nginx on `$PORT` **and** Spring Boot on `127.0.0.1:8081` |

Ownership: the repository has no `CODEOWNERS` file (see [OWNERSHIP.md](OWNERSHIP.md)), so
ownership follows the target: `backend/Dockerfile` belongs to whoever owns the Spring Boot
API, the two frontend Dockerfiles to whoever owns the React app and the nginx config, and the
root image to the release process.

Validation today:

- `backend/Dockerfile` and `frontend/Dockerfile.render` are built by
  [`.github/workflows/docker-build.yml`](../.github/workflows/docker-build.yml) on every change
  to a Dockerfile, `package*.json`, `pom.xml`, `.dockerignore` or nginx file.
- `frontend/Dockerfile` and the root `Dockerfile` are **not** built by CI, so they can drift
  silently. Neither can be verified locally in this workspace (Docker is unavailable).

### Proposal (nothing deleted yet)

1. **Delete `./Dockerfile` and `start.sh`.** No workflow, blueprint, compose file or script
   references them; the documented Render path is the two-service blueprint, and the root file
   is a fourth copy of the Vite build that just cost us the `NODE_ENV=production` bug. If the
   single-container fallback is still wanted, keep it but add it to `docker-build.yml`.
2. **Keep `backend/Dockerfile` and `frontend/Dockerfile.render`** — both are referenced by
   `render.yaml` and covered by CI.
3. **Keep `frontend/Dockerfile` only if the compose/VPS + certbot path stays.** It is not a
   duplicate of `.render`: it terminates TLS on 443, redirects HTTP→HTTPS and proxies to
   `backend:8080` instead of a public backend URL. If that path is retired, delete it and point
   compose at `Dockerfile.render`, which removes the last unbuild-checked Dockerfile.

**Decision needed:** confirm items 1 and 3 before any file is removed.

## Deployment Steps

### Option 1: Docker Compose

Use the repo-level compose file to run the full stack locally or on a Docker host:

```bash
docker compose up --build
```

This starts:

- MySQL on `127.0.0.1:3306` (not exposed on the public interface)
- Backend on `127.0.0.1:8080` (not exposed on the public interface)
- Frontend on `127.0.0.1:5174` (and `127.0.0.1:443` for HTTPS)

All host port mappings bind to `127.0.0.1` only, so a VPS does not expose MySQL
or the backend by default. To expose them on a specific interface, override with a
`docker-compose.override.yml` or set the `FRONTEND_HTTPS_PORT` / compose project
.networks config.

Required environment variables (no defaults that would hide a misconfiguration):

- `MYSQL_ROOT_PASSWORD` — required for MySQL
- `MYSQL_PASSWORD` — required for both MySQL and the backend
- `JWT_SECRET` — required for the backend

Optional variables with defaults: `MYSQL_DATABASE` (mentorly), `MYSQL_USER`
(mentorly), `CORS_ALLOWED_ORIGINS`, `APP_ADMIN_*`, payment gateway keys, etc.

Stop it with:

```bash
docker compose down
```

The release workflow in [`.github/workflows/deploy.yml`](../.github/workflows/deploy.yml) publishes versioned backend and frontend images to GHCR on release, so your deployment target can pull immutable tags instead of rebuilding locally.

### Option 2: Docker/Kubernetes

```bash
# Build and tag images
docker build -f backend/Dockerfile -t gcr.io/PROJECT/skill-swap-backend:1.0.0 .
docker build -f frontend/Dockerfile -t gcr.io/PROJECT/skill-swap-frontend:1.0.0 .

# Push to registry
docker push gcr.io/PROJECT/skill-swap-backend:1.0.0
docker push gcr.io/PROJECT/skill-swap-frontend:1.0.0

# Deploy to Kubernetes (example)
kubectl set image deployment/skill-swap-backend \
  skill-swap-backend=gcr.io/PROJECT/skill-swap-backend:1.0.0 \
  --record

# Monitor rollout
kubectl rollout status deployment/skill-swap-backend
```

### Option 2: Direct Server Deployment

```bash
# SSH to production server
ssh deploy@prod.example.com

# Stop current services
systemctl stop skill-swap-backend
systemctl stop skill-swap-frontend

# Deploy new versions (via artifact upload or git pull)
cd /opt/skill-swap/backend
git pull origin main
mvn clean package -DskipTests

# Start services
systemctl start skill-swap-backend
systemctl start skill-swap-frontend

# Verify health
curl http://localhost:8080/actuator/health
```

## Post-Deployment

### 1. Smoke Tests (first 30 minutes)

Run functional smoke tests from [RELEASE_CHECKLIST.md](RELEASE_CHECKLIST.md):

```bash
# Auth flow
curl -X POST http://prod.example.com/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"test@example.com","password":"xxx"}'

# Booking idempotency
curl -X POST http://prod.example.com/api/v1/bookings \
  -H "Idempotency-Key: test-key-123" \
  -H "Authorization: Bearer TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"sessionId":1}'
```

### 2. Monitor Critical Metrics (24h)

- Error rate < 0.5%
- API latency p95 < 1s
- CPU usage < 70%
- Memory usage < 80%
- Database connection pool healthy
- No spike in failed bookings/payments

### 3. Incident Response

If issues arise, follow the playbook: [INCIDENT_RESPONSE_PLAYBOOK.md](INCIDENT_RESPONSE_PLAYBOOK.md)

## Troubleshooting

| Issue              | Check                                         |
| ------------------ | --------------------------------------------- |
| 500 errors         | Backend logs, database connection, migrations |
| CORS errors        | CORS_ALLOWED_ORIGINS env var, SecurityConfig  |
| 401 Unauthorized   | JWT_SECRET, token expiration, SecurityConfig  |
| Slow API responses | Database query performance, rate limiting     |
| Missing metrics    | Prometheus scrape config, actuator endpoints  |

## Support & Escalation

- Incidents: Page on-call via incident channel
- Questions: Check docs in `/docs` directory
- Rollback: Follow [MIGRATION_ROLLBACK_PLAYBOOK.md](MIGRATION_ROLLBACK_PLAYBOOK.md)
