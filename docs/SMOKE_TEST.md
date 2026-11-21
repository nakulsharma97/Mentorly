# Smoke test — manual end-to-end checklist

Run after every deploy (staging first, then production) and before a release is
called good. It covers the flows that unit tests cannot: two users, two browsers,
real gateway test mode, both cancel endpoints, both confirmations, dispute +
admin resolution, and money movement.

Related: `docs/RELEASE_CHECKLIST.md`, `docs/BOOKING_API_CONTRACT.md`,
`docs/PAYMENT_API_CONTRACT.md`.

## Prerequisites

| Item | How |
|---|---|
| Environment | staging, or local `docker compose up` (unverified: Docker is not installed on the dev machine this doc was written on) |
| Accounts | one learner, one mentor, one admin (seed via `V9__insert_test_users.sql` or the admin bootstrap env vars `APP_ADMIN_*`) |
| Gateway mode | Razorpay **test** keys `rzp_test_*` / Stripe `sk_test_*` — never live keys |
| Browser | two profiles or one normal + one incognito, so the two users do not share cookies |
| API tool | `curl` or the Swagger UI at `/swagger-ui/index.html` |

Record the outcome of each row (`pass` / `fail` / `blocked` + what you saw). A row
you skipped is **not** a pass.

## Flows

### 1. Registration and approval
1. Register a learner and a mentor (`POST /api/v1/auth/signup`). **Expected:** 200/201, both accounts created, mentor is not yet publicly searchable.
2. Sign in as admin, approve the mentor (`/api/v1/admin/**`). **Expected:** mentor `enabled`/approved, appears in search.

### 2. Session and booking
3. Mentor creates a session with a price and a start time in the near future. **Expected:** session `SCHEDULED`, price visible.
4. Learner books it (`POST /api/v1/bookings` with `{"sessionId": <id>}`). **Expected:** one booking, `PENDING`/`AWAITING_MENTOR`, seat reserved.
5. Learner sends the **same** request twice with the same idempotency key. **Expected:** the second call replays the first response — no second booking, no error.
6. Mentor accepts (`PATCH /api/v1/bookings/{id}/status` → `CONFIRMED` or the accept endpoint). **Expected:** booking confirmed, chat opened.

### 3. Payment (gateway test mode)
7. Learner pays via the gateway intent (`POST /api/v1/payments/intent`). **Expected:** order created for the **session's** price; a mismatching amount is rejected.
8. Complete the payment in gateway test mode. **Expected:** payment `ESCROWED`, wallet untouched, one ledger entry for the escrow hold.

### 4. Chat
9. Learner → mentor message, then mentor → learner. **Expected:** both delivered live over the WebSocket and persisted; a logged-out or disabled user cannot send.

### 5. Cancellation — BOTH endpoints
10. With a **wallet-paid** booking, cancel through `PATCH /api/v1/bookings/{id}/status` with `CANCELLED`. **Expected:** booking cancelled, payment refunded, **wallet balance back to the pre-booking value**, exactly one REFUND ledger row.
11. Repeat with a **gateway-paid** booking through `POST /api/v1/bookings/{id}/cancel`. **Expected:** booking cancelled, gateway refund initiated, no wallet credit, exactly one REFUND row.
12. Repeat 10 and 11 with a **free** booking. **Expected:** cancelled with no payment/ledger side effects.
13. Cancel the same booking twice. **Expected:** the second call is idempotent — no double refund.

### 6. Completion with both confirmations
14. Session starts and ends (or move the clock / use a session in the past).
15. Learner confirms completion, then mentor confirms. **Expected:** only after **both** confirmations does the escrow release to the mentor's wallet; one payout, one ledger row.
16. Try `/complete` alone from one participant. **Expected:** no money moves (this is the PART 2 fix).

### 7. Dispute and admin resolution
17. Instead of confirming, one side raises a dispute. **Expected:** booking → `REVIEW_REQUIRED`, escrow held.
18. Admin resolves (`AdminController.resolveCompletion` or the admin UI). **Expected:** release/refund matches the decision, exactly once, visible in the ledger.

### 8. Wallet
19. Top up (`/api/v1/wallet/topup` + gateway test payment). **Expected:** balance increases once; a duplicated webhook does **not** credit twice.
20. Withdraw in test mode. **Expected:** one WITHDRAWAL entry, correct terminal status, exactly one compensating REFUND if the gateway fails.

### 9. Search
21. Search with filters (skill, price range, rating, availability). **Expected:** only matching mentors.
22. Search the short keywords `Go`, `C`, `R`, `AI`, `C++`. **Expected:** they return results (FULLTEXT min token is 3, so short tokens use the fallback).
23. Search `jav, +, -, *, (, @@, ~` and a very long string. **Expected:** 200 with a sane result set — not a 500.

### 10. Session handover
24. Log out as the learner, log in as another user in the same browser. **Expected:** no data from the previous user is served from any cache; the previous session is unusable.

## Result recording

| # | Flow | Result | Evidence (screenshot / curl output / log line) |
|---|---|---|---|
| 1–2 | Registration + approval | | |
| 3–6 | Session + booking + idempotent replay | | |
| 7–8 | Payment into escrow | | |
| 9 | Chat both ways | | |
| 10–13 | Cancellation on both endpoints | | |
| 14–16 | Dual confirmation | | |
| 17–18 | Dispute + admin resolution | | |
| 19–20 | Top-up + withdrawal | | |
| 21–23 | Search, short keywords, malformed input | | |
| 24 | Logout / re-login isolation | | |

**This checklist has not been executed against any environment as part of this
remediation.** Docker and a gateway test account are not available on the machine
where it was written; every row is therefore UNVERIFIED until someone runs it.
