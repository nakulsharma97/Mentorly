import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createStompClient, parseFrame, publishJson } from "../../../api/stomp";

const TYPING_TTL_MS = 3000;

/**
 * Realtime chat transport for a booking or direct conversation, built on
 * Spring WebSocket + STOMP.
 *
 * Behaviour contract (unchanged from the legacy raw-socket hook so the
 * surrounding UI keeps working):
 *   - exposes `wsState`: "idle" | "connecting" | "connected" | "reconnecting" | "closed" | "error"
 *   - exposes a stable `socket` object with `readyState` and `send(payload)`
 *   - exposes `sendTyping()` and `typingConversationId`
 *   - re-emits server events as window CustomEvents: `msg:incoming`,
 *     `msg:readack`, `msg:reaction`, `msg:deleted`, `msg:edited`, `msg:reconnected`
 *
 * Wire protocol:
 *   - subscribes to `/topic/booking.{id}` | `/topic/conversation.{id}` (messages,
 *     read receipts, reactions) and the matching `/typing` topic
 *   - publishes to `/app/chat.send`, `/app/chat.typing`, `/app/chat.read`
 *   - the CONNECT frame carries a short-lived JWT in its Authorization header;
 *     a fresh token is fetched on every (re)connect
 *
 * Reconnection is handled by the STOMP client, and subscriptions are created
 * inside `onConnect`, so every reconnect re-subscribes and re-sends the read
 * receipt — a client that was offline while messages arrived catches up from the
 * REST snapshot it reloads on `msg:reconnected`.
 */
export default function useChatSocket({ conversationId, kind, currentUserEmail, wsBase }) {
  const clientRef = useRef(null);
  const typingTimersRef = useRef({});
  const mountedRef = useRef(false);
  const connectedOnceRef = useRef(false);

  const [wsState, setWsState] = useState("idle");
  const [typingConversationId, setTypingConversationId] = useState(null);

  const key = kind === "direct" ? `direct-${conversationId}` : `booking-${conversationId}`;

  const selfEmail = String(currentUserEmail || "").toLowerCase();

  /** Emits a window event consumed by the message list. */
  const emit = useCallback((eventName, detail) => {
    if (typeof window === "undefined") return;
    window.dispatchEvent(new CustomEvent(eventName, { detail }));
  }, []);

  const clearTypingTimer = useCallback((targetId) => {
    const timer = typingTimersRef.current[targetId];
    if (timer) {
      clearTimeout(timer);
      delete typingTimersRef.current[targetId];
    }
  }, []);

  const markTyping = useCallback(
    (targetId) => {
      if (!targetId) return;
      setTypingConversationId(targetId);
      clearTypingTimer(targetId);
      typingTimersRef.current[targetId] = setTimeout(() => {
        delete typingTimersRef.current[targetId];
        setTypingConversationId((prev) => (prev === targetId ? null : prev));
      }, TYPING_TTL_MS);
    },
    [clearTypingTimer],
  );

  /** Handles one server frame for the open thread. */
  const handleFrame = useCallback(
    (frame) => {
      const incoming = parseFrame(frame);
      if (!incoming) return;

      const type = String(incoming.type || "").toUpperCase();
      const targetId = Number(conversationId);

      if (type === "TEXT") {
        emit("msg:incoming", {
          message: incoming.message || incoming,
          conversationId: targetId,
        });
        return;
      }

      if (type === "READ_ACK") {
        const readByEmail = String(incoming.readByEmail || "").toLowerCase();
        if (readByEmail && readByEmail !== selfEmail) {
          emit("msg:readack", { readByEmail, conversationId: targetId });
        }
        return;
      }

      if (type === "TYPING") {
        const typingEmail = String(
          incoming.typingUserEmail || "",
        ).toLowerCase();
        if (!typingEmail || typingEmail === selfEmail) return;
        markTyping(String(incoming.conversationId || incoming.bookingId || conversationId));
        return;
      }

      if (type === "REACTION" || type === "MESSAGE_EDITED") {
        emit("msg:reaction", {
          message: incoming.message || incoming,
          conversationId: targetId,
        });
        if (type === "MESSAGE_EDITED") {
          emit("msg:edited", {
            message: incoming.message || incoming,
            conversationId: targetId,
          });
        }
        return;
      }

      if (type === "MESSAGE_DELETED") {
        emit("msg:deleted", {
          messageId: incoming.messageId,
          conversationId: targetId,
        });
        return;
      }

      if (type === "ERROR") {
        emit("msg:error", { message: incoming.message, conversationId: targetId });
      }
    },
    [conversationId, emit, markTyping, selfEmail],
  );

  const teardown = useCallback(() => {
    if (clientRef.current) {
      try {
        clientRef.current.deactivate();
      } catch {
        // already closed
      }
      clientRef.current = null;
    }
    Object.values(typingTimersRef.current).forEach((timer) => clearTimeout(timer));
    typingTimersRef.current = {};
  }, []);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      teardown();
    };
  }, [teardown]);

  useEffect(() => {
    teardown();
    connectedOnceRef.current = false;
    setTypingConversationId(null);

    if (!conversationId || !kind) {
      setWsState("idle");
      return undefined;
    }

    const id = Number(conversationId);
    const isDirect = kind === "direct";
    const topic = isDirect
      ? `/topic/conversation.${id}`
      : `/topic/booking.${id}`;
    const typingTopic = `${topic}/typing`;
    const readFrame = isDirect ? { conversationId: id } : { bookingId: id };

    setWsState("connecting");

    let stomp;
    try {
      stomp = createStompClient({
        wsBase,
        onStateChange: (state) => {
          if (!mountedRef.current) return;
          if (state === "error" || state === "reconnecting" || state === "closed") {
            setWsState(state);
          }
        },
        onError: (message) => {
          emit("msg:error", { message, conversationId: id });
        },
      });
    } catch {
      setWsState("error");
      return undefined;
    }

    stomp.onConnect = () => {
      if (!mountedRef.current) return;
      setWsState("connected");

      // Subscriptions live in onConnect so every reconnect restores them.
      stomp.subscribe(topic, handleFrame);
      stomp.subscribe(typingTopic, handleFrame);

      // Re-read the thread on every (re)connect: anything that arrived while the
      // socket was down is picked up from the REST snapshot.
      publishJson(stomp, "/app/chat.read", readFrame);
      if (connectedOnceRef.current) {
        emit("msg:reconnected", { conversationId: id, kind });
      }
      connectedOnceRef.current = true;
    };

    clientRef.current = stomp;
    stomp.activate();

    return () => {
      teardown();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);

  const sendTyping = useCallback(() => {
    if (!conversationId) return;
    const id = Number(conversationId);
    publishJson(
      clientRef.current,
      "/app/chat.typing",
      kind === "direct" ? { conversationId: id } : { bookingId: id },
    );
  }, [conversationId, kind]);

  /**
   * Legacy-compatible sender. Accepts the same `{ type, ... }` frames the old
   * raw socket took and maps them onto STOMP destinations, so callers did not
   * have to change.
   */
  const socket = useMemo(
    () => ({
      get readyState() {
        const client = clientRef.current;
        if (!client) return 3; // CLOSED
        return client.connected ? 1 : 0; // OPEN : CONNECTING
      },
      send: (payload) => {
        const client = clientRef.current;
        if (!client || !client.connected) return;

        let frame = payload;
        if (typeof payload === "string") {
          try {
            frame = JSON.parse(payload);
          } catch {
            return;
          }
        }
        if (!frame || typeof frame !== "object") return;

        const id = Number(conversationId) || 0;
        const bookingId = frame.bookingId != null ? Number(frame.bookingId) : null;
        const convId = frame.conversationId != null ? Number(frame.conversationId) : null;
        const target = convId || bookingId || id;
        const isDirect = convId != null || (bookingId == null && kind === "direct");
        const type = String(frame.type || "").toUpperCase();

        if (type === "READ") {
          publishJson(client, "/app/chat.read", isDirect ? { conversationId: target } : { bookingId: target });
          return;
        }
        if (type === "TYPING") {
          publishJson(client, "/app/chat.typing", isDirect ? { conversationId: target } : { bookingId: target });
          return;
        }
        if (type === "TEXT" || type === "SEND") {
          publishJson(client, "/app/chat.send", {
            ...(isDirect ? { conversationId: target } : { bookingId: target }),
            content: frame.content ?? frame.message?.content ?? "",
          });
          return;
        }
        // Everything else is forwarded verbatim to the matching app destination
        // (chat.react / chat.delete / chat.edit).
        if (type) {
          publishJson(client, `/app/chat.${type.toLowerCase()}`, frame);
        }
      },
    }),
    [conversationId, kind],
  );

  return { wsState, socket, sendTyping, typingConversationId };
}
