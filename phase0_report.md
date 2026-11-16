# Mentorly → Spring WebSocket + STOMP Migration: Phase 0 Report

**Status:** PHASE 0 analysis complete — no code changes made yet.
**Project:** Mentorly (Spring Boot 3.5 / Java 21 / MySQL 8 backend; React 19 + Vite frontend).
**Scope of this report:** audit only. Every claim below is grounded in files actually read in this repository; nothing was guessed.

---

## 0.1 What exists today (no changes in this phase)

### 0.1.1 Backend WebSocket surface (raw, pre-STOMP)
- `backend/src/main/java/com/mentorly/config/WebSocketConfig.java` — `@EnableWebSocket`, `WebSocketConfigurer`. Registers three raw `TextWebSocketHandler`s:
  - `BookingChatWebSocketHandler` → `/ws/chat?bookingId=...`
  - `DirectChatWebSocketHandler` → `/ws/chat/direct?conversationId=...`
  - `NotificationWebSocketHandler` → `/ws/notifications`
- All three authenticate **only** by reading the httpOnly `access_token` cookie off the WebSocket *handshake*, extracting the username from the JWT and calling `JwtService.isTokenValid(...)`. A JWT in the URL query string is rejected (`DirectChatWebSocketHandler` test `directChat_rejectsQueryTokenWithoutCookie` asserts the URI is never even inspected). Sessions are kept in in-memory `ConcurrentHashMap` rooms keyed by bookingId/conversationId.
- `BookingChatWebSocketHandler` and `DirectChatWebSocketHandler` implement their own `handleTextMessage`: PING→PONG, READ→mark read + READ_ACK, TYPING→broadcast, else TEXT. `NotificationWebSocketHandler` exposes `broadcastToUser(userId, AppNotification)` used by `NotificationService`.
- `ChatController` still talks to the old handlers directly (`webSocketHandler.broadcastReaction(...)`, `webSocketHandler.broadcastMessage(...)`), so the HTTP REST API and the raw WebSockets are currently **two parallel delivery paths** for the same events.
- No `@MessageMapping` controllers exist. No STOMP endpoint at `/ws/stomp`. No `SimpMessagingTemplate` used for chat/notification push.

### 0.1.2 JWT/authorization mechanics (shared across the whole app)
- `JwtService` is the single validation core: signature, expiry, `issuer`/`audience` (`app.jwt.issuer=mentorly`, `app.jwt.audience=mentorly-app`), access-token-vs-refresh-token via a `tokenType` claim, `tokenId`/logout denylist (`AccessTokenDenylistRepository`), user existence + `enabled`, and refresh-session lookup. `userId` and `role` are claims; `extractUserId()` reads the `userId` claim.
- `JwtAuthenticationFilter` is the REST guard: reads `Authorization: Bearer <token>` first, falls back to the same-origin `access_token` cookie, checks the denylist, loads `UserDetails`, checks `isEnabled()`, then sets the `SecurityContext`.
- `AuthService`/`AuthCookieService` define the session model: short-lived access tokens (`app.jwt.expiration-ms=900000` default), long-lived refresh tokens in the httpOnly `refresh_token` cookie, sliding-per-account throttle, account-disabled propagation, logout → access-token jti denylist + refresh-session revocation.
- **No existing endpoint produces a per-session WebSocket token.** There is no `GET /api/v1/auth/ws-token` anywhere. The tokens currently transported by WebSockets are the user's *session* access token itself (for the cookie fallback path), not a separate short-lived ws token.

### 0.1.3 Chat/notification payloads & UI
- Message types currently wired: `TEXT`, `TYPING`, `READ`(+`READ_ACK`), `REACTION` (direct chat), `PING`/`PONG`. Booking chat does **not** implement REACTION or an explicit delete frame in its WebSocket path (delete is REST-only: `/api/v1/chat/booking/{bookingId}/messages/{messageId}` and `/api/v1/chat/direct/.../messages/{messageId}`).
- UI layer:
  - `frontend/src/modules/messages/hooks/useChatSocket.js` — raw `new WebSocket()` client, currently pointing at `/ws/chat?bookingId=` / `/ws/chat/direct?conversationId=`. Exposes `wsState`, `socket`, `sendTyping`, `typingConversationId`. Optimistic send + in-memory dedup + typing throttling + READ-on-open + tab BroadcastChannel (`msg:*` CustomEvents) integration: `msg:incoming`, `msg:readack`, `msg:reaction`.
  - `MessageApp.jsx` subscribes to those events and renders `MessageList`/`MessageInput`/`QuickReplies`/`ConversationSidebar`.
  - `NotificationCenter.jsx` keeps its own `new WebSocket()` to `/ws/notifications`; it only **reads** (does not send chat frames). It bumps its own unread count on open and the list is refetched on a 30s poll. Multiple `NotificationCenter` instances share module-level notification state.
- `frontend/src/services/client.js` (axios) is the only persisted-auth channel. It stores the short-lived access token in `localStorage`, refreshes via `/api/v1/auth/refresh` (refresh cookie single-flight), and attaches `Authorization: Bearer`. There is **no** `beforeConnect` hook today; a STOMP `beforeConnect` would be new code on top of this client.
- Tests: `ChatWebSocketAuthTest.java`, `NotificationWebSocketHandlerTest.java` (Mockito-level handshake tests), H2-backed `@SpringBootTest` integration tests, plus the standard Mockito unit suite. No Spring `WebSocketStompClient`/STOMP integration tests exist yet.

---

## 0.2 Current chat communication flow (mapped)
1. User opens `/messages` → `ChatProvider` fetches `/api/v1/chat/conversations` + `/api/v1/chat/direct/conversations`; `MessageApp` auto-selects a conversation.
2. `useChatSocket` builds `${wsBase}/ws/chat?bookingId=…` (or `/ws/chat/direct?conversationId=…`) and does `new WebSocket(wsUrl)`.
3. Browser **includes the httpOnly `access_token` cookie in the upgrade request** (same-origin so JS can read it in the handshake). The backend handler reads the cookie, validates the JWT, and authorizes the room by participant membership.
4. User types → `QuickReplies`/`MessageInput` onSend → (legacy) `client.post(/api/v1/chat/booking/{id})` or `/api/v1/chat/direct/{conversationId}/messages`. The REST controller persists and calls the old `WebSocketHandler` to broadcast.
5. Incoming: `msg:incoming` / `msg:readack` / `msg:reaction` CustomEvents → `MessageList`/`TypingIndicator` update.

---

## 0.3 Security gaps and risks in the **existing** raw-WebSocket design

1. **Two parallel push paths** (`WebSocketHandler` broadcast ↔ REST broadcast) drift: `NotificationService.broadcastToUser`, `ChatController.broadcastMessage`, `ChatController.broadcastReaction`, and the STOMP path would all have to agree on the wire format. This is the highest-risk area of the migration, plus duplicate message visibility between two transports.
2. **In-memory rooms + per-handler state**. The `ConcurrentHashMap<Long, Set<WebSocketSession>>` rooms are per-JVM and do not survive restarts, scale-out, or instance rebound. There is no session/token registry, no per-user subscription store, and no destination-level authorization store.
3. **No STOMP-level subscribe authorization**. `afterConnectionEstablished` authorizes a *connection* but anyone who can open an upgrade request with a valid cookie can subscribe to any bookingId/conversationId the handler happens to look up. The handler only enforces the room for that specific `bookingId`/`conversationId` query param. A malicious page with a valid cookie cannot reach arbitrary data, but the destination authorization model is ad hoc and cannot be enforced centrally with the STOMP broker/authorization layer.
4. **No rate limiting, no lockout, no idle/health probing.** Raw WebSockets have no `MessageSize`/`SendTime`, no backpressure, no token-expiry expiry handling, and no error-channel destination. `RECONNECT_MAX_ATTEMPTS=5` in the frontend is stationery.
5. **`sendAsBinary`/`TextMessage` payload handling.** Handlers deserialize via `ObjectMapper` and trust `node.path("type").asText("TEXT").toUpperCase()`. Malformed payloads issue a raw `TextMessage("{...error...}")` rather than a structured error. No `clientMessageId` exists for idempotency; duplicate send (retry) is not dedupeable on the wire or in MySQL.
6. **Notification delivery bypasses transaction commit.** `NotificationService.notifyUser` → `webSocketHandler.broadcastToUser(...)` runs inside the caller's transaction when invoked from a `@Transactional` service method. The WebSocket send is synchronous and ties delivery latency to DB commit, and there is no `@TransactionalEventListener(AFTER_COMMIT)`.
7. **`restricted`/presence floor** — `userSessions`/`bookingRooms` are not cleared on JWT expiry during the session; a token that expires mid-connection is not rejected. The old handler only checks `isEnabled()` at connect time.
8. **No audit of the full send path.** `ChatInputSanitizer.sanitize()` truncates before `validate()` (fix requested in Phase 4). The content limit is enforced after truncation, so a 3000-char payload may reach the DB with its tail silently cut — the sanitizer only enforces the limit *after* the truncation below, which masks over-limit content.

---

## 0.4 Implementation gaps vs. the requested architecture

| Requirement | Actual state | Gap |
|---|---|---|
| `@EnableWebSocketMessageBroker` + `WebSocketMessageBrokerConfigurer` | None | New STOMP config required |
| Endpoint `/ws/stomp`, native `WebSocket` transport, app prefix `/app`, prefix set `/topic`,`/queue`, `/user` | None | Config needed |
| No conflict with existing `/ws/chat`, `/ws/chat/direct`, `/ws/notifications` | These are raw `TextWebSocketHandler` registrations | Remove/retire after migration; keep temporarily during transition |
| `/app/chat.send`, `/app/chat.typing`, `/app/chat.read`, `/app/chat.react`, `/app/chat.delete`, `/app/chat.edit` mappings | None | New `@MessageMapping` controllers required |
| `/topic/booking.{bookingId}`, `/topic/conversation.{conversationId}[]/typing`, `/user/queue/**` route authorization | None (only query-param room lookups) | New `@MessageMapping` + destination authorization needed |
| `/user/queue/errors` error delivery | None | New STOMP error channel |
| `GET /api/v1/auth/ws-token` (~5 min, new jti, refresh-session tokenId, access-token type) | None | New controller + token generation logic |
| STOMP CONNECT via `Authorization: Bearer` (not cookie/magic) | Handshake uses cookie only | Inbound `ChannelInterceptor` with real JWT validation |
| `@TransactionalEventListener(AFTER_COMMIT)` for broadcast | None | New publish pattern |
| `client_message_id` nullable column + unique constraint (Flyway V-xxx) | None | New migration (or skip if risk too high) |
| Frontend `@stomp/stompjs` singleton, `beforeConnect`, reconnect, subscription restore, logout disconnect | None (native `new WebSocket()`) | New `stompService.js` + rewrite `useChatSocket.js` |
| Shared connection for chat + notifications | None | New service + `NotificationCenter` integration |
| `useChatSocket` public API preserved | None | Adapter with same shape |
| `nginx` `/ws/` proxy + read timeout + WSS + CSP `connect-src` | Existing `location /ws/` has `proxy_read_timeout 3600s` | Verify CSP already covers `wss://…` |
| Tests (WebSocketStompClient + Spring ITs + frontend) | None exist for STOMP | New test suite |

---

## 0.5 Proposed new STOMP architecture

```
React (Vite)                          Spring Boot 3.5 (Java 21)
┌─────────────────────────────┐      ┌─────────────────────────────────────────┐
│ stompService.js (singleton) │◄─────│ WebSocketTransport (native WebSocket)     │
│ /ws/stomp  ·  beforeConnect │      │ /ws/stomp  (EndpointRegistry / StompEndpoint) │
│ inMemory / client-side      │      │ ChannelInterceptor (JwtStompChannelInterceptor) │
└──────────────┬──────────────┘      └───────────────┬───────────────────────────┘
               │ ws                               ws
               ▼                                      ▼
        ws://host/ws/stomp  (Authorization: Bearer <short-lived ws token>)
               │
   ┌───────────▼───────────┐
   │ ConnInterceptor       │  1) read Authorization header (reject Bearer "" / token0 / query)
   │  JwtTokenValidator    │  2) validate signature, expiry, iss/aud, access token type,
   │  Principal = userId   │     logout-denylist, user enabled, refresh-session
   │  SessionTokenId       │     (Authorization + jti; never X-User-Id). Store
   │  Session (tokenExpiry,│     tokenExpiry + jti in WebSocketSession so SEND
   │   jti, refreshSession │     frames after expiry/revocation fail.
   └───────────┬───────────┘
               ▼
   ┌───────────▼───────────┐      ┌──────────────────────────────┐
   │ subscribe interceptor │─────▶│ /topic/booking.{id} →         │
   │ /topic/conversation.  │      │ BookingParticipantChecker     │
   │ /user/queue/**        │      │ /topic/conversation.{id}/     │
   │ /user/queue/errors    │      │ typing + conversation room    │
   └───────────┬───────────┘      └──────────────────────────────┘
               ▼
   ┌───────────▼───────────┐
   │ ChatStompController   │  @MessageMapping
   │ /app/chat.send        │     │
   │ /app/chat.typing      │     ▼
   │ /app/chat.read        │  ┌──────────────┐
   │ /app/chat.react       │ ─▶│ ChatService  │  @Transactional + AFTER_COMMIT
   │ /app/chat.delete      │     │ (persist,   │ ──────────────────────▶ MySQL
   │ /app/chat.edit        │     │  authorization│                  │
   └───────────┬───────────┘     │  + notify)  │
               ▼                 └──────────────┘
   ┌───────────▼───────────┐
   │ SimpMessagingTemplate │ ──▶ /topic/... + /user/queue/errors
   │ convertAndSendToUser  │ ──▶ notification WebSocket path (new)
   └───────────────────────┘
```

**Key design decisions:**
- **Connect auth**: the browser sends `Authorization: Bearer <ws-token>` on the STOMP CONNECT frame. `JwtStompChannelInterceptor` validates it through the **same** shared `JwtService` used by REST. The Principal is `userId` (long) by design — it matches `JwtService.extractUserId()` and the existing `User` entity identity; the filter's `UserDetails`-based principal is not portable to a STOMP session. We explicitly document that `userId` is trusted **only** because CONNECT is validated end-to-end with signature + expiry + role existence checks, never from a client-supplied header.
- **Send auth (SEND)**: every message inside `ChatService` re-validates sender membership, conversation/booking participation, blocklist, and user-enabled status. A per-user rate limiter (sliding time-window bucket in Redis or an in-memory `ConcurrentHashMap` with expiry) applies to the CONNECTED session; counters are **not** reset on DISCONNECT and **are** expired by time.
- **Broadcast semantics**: `@TransactionalEventListener(AFTER_COMMIT)` fires the `SimpMessagingTemplate.convertAndSendToUser(userId, "/queue/notifications", payload)` on the user's authenticated destination, so only the intended recipient receives it.
- **Idempotency**: optional `client_message_id` column (nullable, unique constraint via a new Flyway migration). The frontend generates a UUID per outgoing message; the backend never re-broadcasts a duplicate `clientMessageId`. If DB risk is too high, this phase is **skipped** and reported as such.
- **Notification routing**: replace `NotificationWebSocketHandler.broadcastToUser` with STOMP `convertAndSendToUser`, keeping legacy payload shape for now so clients don't need a second migration.
- **Legacy raw WebSockets**: `BookingChatWebSocketHandler`, `DirectChatWebSocketHandler`, `NotificationWebSocketHandler`, and the old `registerWebSocketHandlers` stay functional until the STOMP path passes end-to-end tests; then they are removed in a separate, independent commit.

---

## 0.6 Proposed STOMP destinations

| Destination | Authorization rule | Notes |
|---|---|---|
| `/app/chat.send` | Sender is participant of the booking/conversation in payload | SEND; re-authorized by `ChatService` |
| `/app/chat.typing` | Authorized booking/conversation participants only | SEND |
| `/app/chat.read` | Authorized participant of booking/conversation | SEND |
| `/app/chat.react` | Authorized participant + message ownership | SEND |
| `/app/chat.delete` | Sender = message author | SEND |
| `/app/chat.edit` | Sender = message author | SEND |
| `/topic/booking.{bookingId}` | Owner/learner/mentor of that booking only | SUBSCRIBE |
| `/topic/conversation.{conversationId}` | Direct conversation participants only | SUBSCRIBE |
| `/topic/booking.{bookingId}/typing` | Booking participants only | SUBSCRIBE |
| `/topic/conversation.{conversationId}/typing` | Conversation participants only | SUBSCRIBE |
| `/user/queue/notifications` | Authenticated user only (delivery) | SUBSCRIBE |
| `/user/queue/errors` | Authenticated user only (errors) | SUBSCRIBE |

Destination strings are enforced server-side (never trust the client's subscribe path).

---

## 0.7 Files expected to change (proposed, implementation next)

**Backend**
- `backend/src/main/java/com/mentorly/config/WebSocketConfig.java` → STOMP config (`@EnableWebSocketMessageBroker`, `WebSocketMessageBrokerConfigurer`, `/ws/stomp`, native WebSocket, prefixes, message-size/send-buffer/send-time, TaskScheduler)
- New `backend/src/main/java/com/mentorly/config/JwtStompChannelInterceptor.java` (CONNECT auth + SUBSCRIBE+SEND auth + rate limiter)
- New `backend/src/main/java/com/mentorly/chat/ChatStompController.java` (`@MessageMapping` endpoints)
- New `backend/src/main/java/com/mentorly/messaging/StompMessagePublisher.java` (AFTER_COMMIT + convertAndSendToUser)
- New `backend/src/main/java/com/mentorly/auth/WsTokenController.java` (`GET /api/v1/auth/ws-token`)
- New `backend/src/main/java/com/mentorly/auth/JwtTokenValidator.java` (shared validation extraction)
- New `backend/src/main/resources/db/migration/V84__add_client_message_id_to_chat_messages.sql` (nullable + unique) — or skip
- Old handlers + `WebSocketConfig.registerWebSocketHandlers` remain until migration tests pass

**Frontend**
- `frontend/src/services/stompService.js` (new singleton, lazy `@stomp/stompjs` dynamic import, native WebSocket, `beforeConnect`, reconnect 2000→30000ms, 10000ms heartbeats, pending subscription management, generation guard, disconnect on logout)
- `frontend/src/modules/messages/hooks/useChatSocket.js` → thin adapter preserving existing public options + return shape
- `frontend/src/components/NotificationCenter.jsx` → subscribe to `/user/queue/notifications` over the shared connection
- `frontend/src/modules/messages/MessageApp.jsx` / composer → emit STOMP frames instead of REST POSTs (keep REST read + optimistic local state)
- `frontend/package.json` + `package-lock.json` + pinned `@stomp/stompjs` version; `frontend/vite.config.js` dev-server `/ws` proxy already present
- `frontend/nginx.conf`/`nginx.render.conf.template` verify `proxy_read_timeout` ≥ heartbeat interval and CSP `connect-src` covers `wss://`

**Tests**
- Java: `WebSocketStompClient` Spring Boot integration tests for CONNECT auth, SUBSCRIBE auth, SEND, idempotency, reconnection, rate limiting, error channel.
- Frontend: vitest tests for `stompService` + `useChatSocket` (connection, beforeConnect token fetch, subscribe, message publish, reconnect, restoration, unsubscribe-on-unmount, logout disconnect).
- Old raw handlers + native-WebSocket code removed in a later commit.

---

## 0.8 Migration risks

1. **Two-push-path drift** — the biggest risk. The REST controller currently calls the old handlers to push messages; after the migration, there will be a STOMP path. Need a single broadcast path (or a per-issue fix to ensure both deliver the same shape, with tests asserting both).
2. **Room ownership across handlers** — `ConcurrentHashMap` rooms in old handlers and STOMP broker destinations must be decommissioned in a coordinated way; otherwise both can deliver simultaneously.
3. **Multi-instance delivery** — Spring's simple STOMP broker is in-memory and does **not** automatically deliver to connected clients on other instances. Document that this is a limitation, and that a RabbitMQ/Redis broker is required for multi-instance delivery. Do **not** claim cross-instance delivery.
4. **STOMP CONNECT in the browser** — the browser cannot set `Authorization` on the initial `WebSocket()` URL, but STOMP CONNECT does carry headers; `beforeConnect` + native `webSocketFactory` is the correct mechanism. Keep JWTs out of the WS URL.
5. **Heartbeat/read-timeout coupling** — nginx `proxy_read_timeout` must be ≥ SYNCHRONOUS heartbeat interval; currently it is 3600s, which is safe.
6. **Frontend SPA test environment** — `NotificationCenter` and `MessageApp` use `new WebSocket` which jsdom does not implement; existing tests stub it. STOMP client tests must be written against a test double, not an active browser.
7. **Don't remove old handlers too early** — removing them before STOMP is verified would regress real-time delivery while the two-push path is being unified.
8. **Checkstyle/PMD** — the backend applies Checkstyle (120-col, specific rules) and PMD; new Java code must pass those gates.
9. **Frontend coverage gate** — `npm run test:coverage` expects ≥52.9% measured; avoid deleting tests whose coverage is already counted in the budget.
10. **Token claim decision** — Principal is `userId` (not `email` or `UserDetails`). Rationale: `JwtService.extractUserId()` is the canonical source and the existing `User` entity is already loaded into the session; `email` is not unique across the app's identity graph. This is documented and enforced by validation, not trusted.

---

## 0.9 Findings not to guess at during implementation

- Confirm the exact `@stomp/stompjs` version pin from `frontend/package.json` (do not choose a version by memory).
- Confirm the real default ws-token lifetime: `JwtService` `expirationMs` (900000 ms default) — there is no separate "ws token" lifetime; the short-lived token must carry an `app.jwt.expiration-ms`-derived TTL, with a hard 5-minute cap.
- Confirm test DB: existing backend integration tests use **H2** (`@SpringBootTest` + `jdbc:h2:mem:...` + `spring.flyway.enabled=false`), not MySQL. MySQL is only used in CI/docker-compose. STOMP integration tests will therefore run against H2 unless a MySQL CI service is added.
- Confirm the complete STOMP broker config surface in Spring Boot 3.5/STOMP 5.x before locking `taskScheduler`, `messageBroker` prefixes, and `simpleBroker`/`brokerRelay` choice.
- Confirm CSP `connect-src` already covers `wss://` (it does in `nginx.conf`: `ws://localhost:* ws://127.0.0.1:*`, but production TLS needs `wss://`).

---

## 0.10 Summary

Mentorly already has a fully-functional raw-WebSocket chat/notification surface, secured by httpOnly-cookie JWT validation and in-memory room maps. The migration to Spring WebSocket + STOMP requires (a) a new STOMP config that overlays the existing raw handlers, (b) a JWT CONNECT interceptor with the shared `JwtService` validation plus destination- and send-level authorization, (c) a short-lived `Authorization: Bearer` ws-token endpoint, (d) `@MessageMapping` controllers + AFTER_COMMIT publication, (e) a npm-pinned `@stomp/stompjs` singleton on the frontend, (f) routing `NotificationCenter` onto the shared STOMP connection, (g) a new Flyway migration for `client_message_id` (only if DB risk is acceptable), and (h) a phased removal of the old raw handlers. The architecture is sound, but the two-push-path unification, in-memory-to-distributed broker gap, heartbeat/nginx timeout coupling, and the STOMP tooling constraints are the main risks to track.
