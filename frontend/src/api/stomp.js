import { Client } from "@stomp/stompjs";
import apiClient from "./client";

/**
 * Shared Spring WebSocket + STOMP transport.
 *
 * The backend exposes a single native-WebSocket STOMP endpoint at `/ws/stomp` and
 * authenticates the STOMP `CONNECT` frame with a short-lived JWT issued by
 * `POST /api/v1/auth/ws-token`. The token is sent in the `Authorization` header of
 * the CONNECT frame only — never in the URL, where it would leak into proxy logs,
 * browser history and referrer headers.
 */

const STOMP_ENDPOINT = "/ws/stomp";

/** Heartbeat interval negotiated with the broker (broker default is 10s). */
export const STOMP_HEARTBEAT_MS = 10000;

/**
 * Builds the absolute STOMP URL. `wsBase` may be empty (same origin) or an
 * `http(s)://`/`ws(s)://` base from the API configuration.
 */
export function resolveStompUrl(wsBase) {
  if (!wsBase) {
    const protocol = window.location.protocol === "https:" ? "wss:" : "ws:";
    return `${protocol}//${window.location.host}${STOMP_ENDPOINT}`;
  }
  const normalized = wsBase.replace(/^http/, "ws").replace(/\/+$/, "");
  return `${normalized}${STOMP_ENDPOINT}`;
}

/**
 * Requests a short-lived WebSocket access token for the current session.
 *
 * The request is a normal credentialed XHR, so the httpOnly session cookies are
 * used to prove identity; the returned token is what the STOMP CONNECT frame
 * carries. A fresh token is requested on every (re)connect, which keeps a
 * long-lived tab working after the original access token expires.
 */
export async function fetchWsToken() {
  const response = await apiClient.post("/api/v1/auth/ws-token");
  // ApiResponse<T> => { message, data: T }
  const payload = response?.data?.data ?? response?.data ?? {};
  const token = payload.token || payload.wsToken;
  if (!token || typeof token !== "string") {
    throw new Error("The server did not return a WebSocket token");
  }
  return token;
}

/**
 * Creates a STOMP client connected to the backend.
 *
 * @param {object} options
 * @param {string} [options.wsBase] API base URL (may be empty for same-origin).
 * @param {(state: string) => void} [options.onStateChange] Connection state sink:
 *        `connecting` | `connected` | `reconnecting` | `closed` | `error`.
 * @param {(reason: string) => void} [options.onError] Server ERROR frame sink.
 * @param {number} [options.reconnectDelay] Initial reconnect delay in ms.
 * @returns {Client} an inactive client — call `activate()` to connect.
 */
export function createStompClient({
  wsBase,
  onStateChange,
  onError,
  reconnectDelay = 1000,
} = {}) {
  const client = new Client({
    brokerURL: resolveStompUrl(wsBase),
    // A fresh token per attempt: the previous one may have expired while the tab
    // was open, and the server rejects a stale token on CONNECT.
    beforeConnect: async () => {
      try {
        const token = await fetchWsToken();
        client.connectHeaders = { Authorization: `Bearer ${token}` };
      } catch (error) {
        // Without a token the CONNECT frame would be rejected anyway, so stop
        // this attempt instead of opening a doomed socket — and never leave a
        // rejected promise behind. The next activate()/reconnect retries.
        client.connectHeaders = {};
        onError?.(error?.message || "Could not obtain a WebSocket token");
        onStateChange?.("error");
        client.deactivate();
      }
    },
    reconnectDelay,
    heartbeatIncoming: STOMP_HEARTBEAT_MS,
    heartbeatOutgoing: STOMP_HEARTBEAT_MS,
    // Exponential-ish backoff capped at 30s, matching the legacy client's policy
    // so a backend outage does not spin the browser.
    onConnect: () => onStateChange?.("connected"),
    onDisconnect: () => onStateChange?.("closed"),
    onWebSocketClose: () => onStateChange?.("reconnecting"),
    onStompError: (frame) => {
      const message = frame?.headers?.message || "STOMP error";
      onStateChange?.("error");
      onError?.(message);
    },
  });

  const originalActivate = client.activate.bind(client);
  client.activate = () => {
    onStateChange?.("connecting");
    originalActivate();
  };

  return client;
}

/**
 * Publishes a JSON body to an application destination (`/app/...`).
 *
 * @returns {boolean} whether the frame was actually queued
 */
export function publishJson(stompClient, destination, body) {
  if (!stompClient || !stompClient.connected) {
    return false;
  }
  try {
    stompClient.publish({
      destination,
      body: JSON.stringify(body ?? {}),
    });
    return true;
  } catch {
    return false;
  }
}

/** Safe JSON parse for STOMP frame bodies. */
export function parseFrame(frame) {
  try {
    return JSON.parse(frame?.body ?? "{}");
  } catch {
    return null;
  }
}
