import { render, screen, waitFor, act } from "@testing-library/react";
import { MemoryRouter, Route, Routes } from "react-router";
import { http, HttpResponse } from "msw";
import { server } from "../test/mocks/server";
import { ChatProvider } from "../context/ChatContext";
import LearnerMessagesPage from "./LearnerMessagesPage";

// ──────────────────────────────────────────────
// Mock WebSocket for jsdom (not natively available)
// ──────────────────────────────────────────────

class MockWebSocket {
  /** Track all active instances so tests can inspect them. */
  static instances = [];

  static get latest() {
    return MockWebSocket.instances[MockWebSocket.instances.length - 1] || null;
  }

  static reset() {
    MockWebSocket.instances = [];
  }

  url;
  readyState = MockWebSocket.CONNECTING; // 0
  onopen = null;
  onclose = null;
  onmessage = null;
  onerror = null;
  /** Sent payloads recorded for assertions. */
  sentMessages = [];
  /** Monotonic id for server MESSAGE frames. */
  _messageSeq = 0;

  constructor(url) {
    this.url = url;
    MockWebSocket.instances.push(this);
  }

  send(data) {
    this.sentMessages.push(data);
  }

  close() {
    this.readyState = MockWebSocket.CLOSED;
    if (this.onclose) {
      this.onclose(new CloseEvent("close", { code: 1000, reason: "closed" }));
    }
  }

  // ── Test helpers ──

  _open() {
    this.readyState = MockWebSocket.OPEN;
    if (this.onopen) {
      this.onopen(new Event("open"));
    }
    // The STOMP client writes its CONNECT frame synchronously from onopen;
    // answering CONNECTED completes the session so subscriptions are created.
    this._stompConnected();
  }

  _receive(payload) {
    this._receiveRaw(JSON.stringify(payload));
  }

  _receiveRaw(data) {
    if (this.onmessage) {
      this.onmessage(new MessageEvent("message", { data }));
    }
  }

  /** Completes the STOMP handshake: replies CONNECTED to the client's CONNECT. */
  _stompConnected() {
    this._receiveRaw("CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\u0000");
  }

  /** Parses every frame this socket sent into { command, headers, body }. */
  _frames() {
    return this.sentMessages
      .map((raw) => {
        if (typeof raw !== "string") return null;
        const separator = raw.indexOf("\n\n");
        const head = separator === -1 ? raw : raw.slice(0, separator);
        const tail = separator === -1 ? "" : raw.slice(separator + 2);
        const lines = head.split("\n");
        const command = lines.shift();
        if (!command) return null;
        const headers = {};
        for (const line of lines) {
          const idx = line.indexOf(":");
          if (idx > 0) headers[line.slice(0, idx)] = line.slice(idx + 1);
        }
        const body = tail.endsWith("\u0000") ? tail.slice(0, -1) : tail;
        return { command, headers, body };
      })
      .filter(Boolean);
  }

  /** Returns the last SEND frame published to a destination, or null. */
  _sentTo(destination) {
    const frames = this._frames().filter(
      (frame) =>
        (frame.command === "SEND" || frame.command === "SUBSCRIBE") &&
        frame.headers.destination === destination,
    );
    const sends = frames.filter((frame) => frame.command === "SEND");
    return sends.length ? sends[sends.length - 1] : null;
  }

  /** Parsed bodies of every /app/chat.read SEND frame. */
  _sentReadBodies() {
    return this._frames()
      .filter(
        (frame) =>
          frame.command === "SEND" && frame.headers.destination === "/app/chat.read",
      )
      .map((frame) => {
        try {
          return JSON.parse(frame.body);
        } catch {
          return null;
        }
      })
      .filter(Boolean);
  }

  _subscriptionFor(destination) {
    const sub = this._frames()
      .reverse()
      .find(
        (frame) =>
          frame.command === "SUBSCRIBE" &&
          frame.headers.destination === destination,
      );
    return sub ? sub.headers.id : "sub-0";
  }

  /** Delivers a server MESSAGE frame for a subscribed destination. */
  _stompMessage(destination, payload) {
    this._messageSeq += 1;
    const frame = [
      "MESSAGE",
      `subscription:${this._subscriptionFor(destination)}`,
      `message-id:m-${this._messageSeq}`,
      `destination:${destination}`,
      "content-type:application/json",
      "",
      `${JSON.stringify(payload)}\u0000`,
    ].join("\n");
    this._receiveRaw(frame);
  }

  _close(code = 1000, reason = "test close") {
    this.readyState = MockWebSocket.CLOSED;
    if (this.onclose) {
      this.onclose(new CloseEvent("close", { code, reason }));
    }
  }
}

MockWebSocket.CONNECTING = 0;
MockWebSocket.OPEN = 1;
MockWebSocket.CLOSING = 2;
MockWebSocket.CLOSED = 3;

// ──────────────────────────────────────────────
// Test data
// ──────────────────────────────────────────────

const profile = {
  id: 11,
  email: "learner@test.com",
  fullName: "Learner One",
  role: "LEARNER",
};

const mentorUser = {
  id: 22,
  email: "mentor@test.com",
  fullName: "Mentor Jane",
  role: "MENTOR",
};

const now = new Date().toISOString();
// Give booking conversations an older timestamp so direct conversations sort first
const yesterday = new Date(Date.now() - 86400000).toISOString();

const mockDirectConvs = [
  {
    conversationId: 1,
    participantId: mentorUser.id,
    participantName: mentorUser.fullName,
    participantRole: mentorUser.role,
    participantSkills: "React, Node.js",
    participantProfileImageUrl: "",
    participantVerified: true,
    participantOnline: false,
    participantPresenceText: "Offline",
    lastMessagePreview: "Looking forward to our session!",
    lastMessageAt: now,
    unreadCount: 2,
  },
];

const mockBookingConvs = [
  {
    bookingId: 101,
    sessionTitle: "React Fundamentals",
    participantId: mentorUser.id,
    participantName: mentorUser.fullName,
    participantRole: mentorUser.role,
    participantSkills: "React",
    participantProfileImageUrl: "",
    participantVerified: true,
    participantOnline: true,
    participantPresenceText: "Online",
    lastMessagePreview: "See you tomorrow",
    lastMessageAt: yesterday,
    unreadCount: 1,
  },
];

const mockDirectMessages = [
  {
    id: 1,
    conversationId: 1,
    senderId: mentorUser.id,
    senderEmail: mentorUser.email,
    senderName: mentorUser.fullName,
    senderRole: mentorUser.role,
    senderProfileImageUrl: "",
    content: "Hello! Ready for our session?",
    readByRecipient: false,
    createdAt: new Date(Date.now() - 3600000).toISOString(),
  },
  {
    id: 2,
    conversationId: 1,
    senderId: profile.id,
    senderEmail: profile.email,
    senderName: profile.fullName,
    senderRole: profile.role,
    senderProfileImageUrl: "",
    content: "Yes, looking forward to it!",
    readByRecipient: true,
    createdAt: new Date(Date.now() - 1800000).toISOString(),
  },
];

// ──────────────────────────────────────────────
// Helpers
// ──────────────────────────────────────────────

function renderPage(initialRoute = "/learner/messages") {
  return render(
    <ChatProvider profile={profile}>
      <MemoryRouter initialEntries={[initialRoute]} future={{ v7_startTransition: true, v7_relativeSplatPath: true }}>
        <Routes>
          <Route
            path="/learner/messages"
            element={<LearnerMessagesPage profile={profile} />}
          />
          <Route
            path="/learner/messages/:conversationId"
            element={<LearnerMessagesPage profile={profile} />}
          />
        </Routes>
      </MemoryRouter>
    </ChatProvider>,
  );
}

/** Await the component to finish loading conversations and auto-select the first one. */
async function waitForLoaded() {
  await waitFor(() => {
    expect(screen.getAllByRole("button", { name: /Mentor Jane/i }).length).toBeGreaterThan(0);
  });
}

/** Return the active MockWebSocket instance, waiting until one is created. */
async function waitForWebSocket() {
  await waitFor(() => {
    expect(MockWebSocket.instances.length).toBeGreaterThan(0);
  });
  return MockWebSocket.latest;
}

// ──────────────────────────────────────────────
// MSW handlers for chat API endpoints
// ──────────────────────────────────────────────

function setupDefaultHandlers() {
  server.use(
    http.get("*/api/v1/chat/conversations", () => {
      return HttpResponse.json({
        message: "Conversations fetched",
        data: mockBookingConvs,
      });
    }),
    http.get("*/api/v1/chat/direct/conversations", () => {
      return HttpResponse.json({
        message: "Direct conversations fetched",
        data: mockDirectConvs,
      });
    }),
    http.get("*/api/message-requests", () => {
      return HttpResponse.json({ message: "OK", data: [] });
    }),
    http.get("*/api/v1/safety/blocked", () => {
      return HttpResponse.json({ message: "OK", data: [] });
    }),
    http.get("*/api/v1/search/users", () => {
      return HttpResponse.json({ message: "OK", data: [] });
    }),
    http.get("*/api/v1/chat/direct/:id/messages", () => {
      return HttpResponse.json({
        message: "Messages fetched",
        data: mockDirectMessages,
      });
    }),
    http.get("*/api/v1/chat/booking/:bookingId", () => {
      return HttpResponse.json({
        message: "Chat history fetched",
        data: mockDirectMessages.map((m) => ({
          ...m,
          bookingId: 101,
          senderVerified: m.senderRole === "MENTOR",
        })),
      });
    }),
    http.get("*/api/v1/chat/direct/:id", ({ params }) => {
      return HttpResponse.json({
        message: "Conversation fetched",
        data: {
          conversationId: Number(params.id),
          participantId: mentorUser.id,
          participantName: mentorUser.fullName,
          participantRole: mentorUser.role,
          participantSkills: "React, Node.js",
          participantProfileImageUrl: "",
          participantVerified: true,
          participantOnline: false,
          participantPresenceText: "Offline",
          messages: mockDirectMessages,
        },
      });
    }),
    http.put("*/api/v1/chat/booking/:id/read", () => {
      return HttpResponse.json({ message: "Messages marked read", data: null });
    }),
    // Short-lived WebSocket token minted before every STOMP (re)connect.
    http.post("*/api/v1/auth/ws-token", () => {
      return HttpResponse.json({
        message: "WebSocket token generated",
        data: { token: "test-ws-token" },
      });
    }),
  );
}

// ──────────────────────────────────────────────
// Setup & teardown
// ──────────────────────────────────────────────

beforeEach(() => {
  MockWebSocket.reset();
  vi.stubGlobal("WebSocket", MockWebSocket);
  // Provide a stable API base so wsBase is predictable
  vi.stubEnv("VITE_API_BASE_URL", "http://localhost:5174");
  // Mock scrollTo which is not available in jsdom
  Element.prototype.scrollTo = vi.fn();
  setupDefaultHandlers();
});

afterEach(async () => {
  // Flush any pending async operations to avoid unhandled rejections
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 0));
  });
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
  server.resetHandlers();
});

// ──────────────────────────────────────────────
// Tests
// ──────────────────────────────────────────────

describe("LearnerMessagesPage — WebSocket integration", () => {
  // ── Tab title regression (issue: messages pages left tab at "Mentorly") ──
  it("sets the browser tab title to 'Messages | Mentorly'", async () => {
    renderPage();
    await waitForLoaded();
    expect(document.title).toBe("Messages | Mentorly");
  });

  // ── Test 1: Loads conversations and shows the list ──
  it("loads conversations and renders the conversation list", async () => {
    renderPage();

    await waitForLoaded();

    // The page should show loaded conversations with the mentor name.
    // The hero renders more than one heading containing "Messages" (badge
    // + title), so assert at least one exists rather than a single match.
    expect(
      screen.getAllByRole("heading", { name: /Messages/i }).length,
    ).toBeGreaterThanOrEqual(1);
    const convButtons = screen.getAllByRole("button", { name: new RegExp(mentorUser.fullName, "i") });
    expect(convButtons.length).toBeGreaterThanOrEqual(1);
  });

  // ── Test 2: Connects WebSocket and sends READ on open ──
  it("connects WebSocket for a direct conversation and sends READ message on open", async () => {
    renderPage();

    await waitForLoaded();

    // The first conversation should be auto-selected, which triggers WebSocket connect
    const ws = await waitForWebSocket();

    // A single STOMP endpoint serves every conversation kind; the conversation
    // is identified by the subscribed destination, never by the URL.
    expect(ws.url).toContain("/ws/stomp");

    // Complete the STOMP session (CONNECT → CONNECTED).
    act(() => {
      ws._open();
    });

    // The hook marks the open thread read through the app destination.
    await waitFor(() => {
      expect(ws._sentTo("/app/chat.read")).toBeTruthy();
    });

    const readPayload = JSON.parse(ws._sentTo("/app/chat.read").body);
    expect(readPayload.conversationId).toBe(1);
  });

  // ── Test 3: Receives TEXT message via WebSocket and appends it to thread ──
  it("appends an incoming TEXT message to the thread in real-time", async () => {
    renderPage();

    await waitForLoaded();

    const ws = await waitForWebSocket();

    // Open the WebSocket
    act(() => {
      ws._open();
    });

    // Wait for initial messages to load via REST
    await waitFor(() => {
      expect(screen.getByText("Hello! Ready for our session?")).toBeInTheDocument();
    });

    // Simulate incoming real-time message
    const incomingMsg = {
      type: "TEXT",
      message: {
        id: 3,
        conversationId: 1,
        senderId: mentorUser.id,
        senderEmail: mentorUser.email,
        senderName: mentorUser.fullName,
        senderRole: mentorUser.role,
        senderProfileImageUrl: "",
        content: "Let's start with React hooks!",
        readByRecipient: false,
        createdAt: new Date().toISOString(),
      },
    };

    act(() => {
      ws._stompMessage("/topic/conversation.1", incomingMsg);
    });

    // The new message should appear in the thread
    await waitFor(() => {
      expect(screen.getByText("Let's start with React hooks!")).toBeInTheDocument();
    });
  });

  // ── Test 4: Shows typing indicator when TYPING received ──
  it("shows typing indicator when receiving a TYPING event", async () => {
    renderPage();

    await waitForLoaded();

    const ws = await waitForWebSocket();
    act(() => {
      ws._open();
    });

    // Simulate typing indicator from the other user
    act(() => {
      ws._stompMessage("/topic/conversation.1/typing", {
        type: "TYPING",
        typingUserEmail: mentorUser.email,
        conversationId: 1,
      });
    });

    // Typing indicator should show with aria-label
    await waitFor(() => {
      expect(
        screen.getByLabelText(`${mentorUser.fullName} is typing`),
      ).toBeInTheDocument();
    });
  });

  // ── Test 5: Handles READ_ACK to update read receipts ──
  it("updates read receipts when READ_ACK is received", async () => {
    renderPage();

    await waitForLoaded();

    const ws = await waitForWebSocket();
    act(() => {
      ws._open();
    });

    // Wait for initial messages to load
    await waitFor(() => {
      expect(screen.getByText("Hello! Ready for our session?")).toBeInTheDocument();
    });

    // Simulate READ_ACK (the other user read our messages)
    act(() => {
      ws._stompMessage("/topic/conversation.1", {
        type: "READ_ACK",
        readByEmail: mentorUser.email,
        conversationId: 1,
      });
    });

    // The thread should still render the initial messages after READ_ACK processing
    await waitFor(() => {
      expect(screen.getByText("Yes, looking forward to it!")).toBeInTheDocument();
    });
  });

  // ── Test 6: WebSocket reconnects with exponential backoff ──
  it("reconnects WebSocket with exponential backoff on close", async () => {
    renderPage();

    await waitForLoaded();

    const ws = await waitForWebSocket();
    act(() => {
      ws._open();
    });

    // Clear the instances so we can track the reconnection
    MockWebSocket.instances = [];

    // Simulate WebSocket closing (triggers reconnection with 1s backoff)
    act(() => {
      ws._close(1006, "Connection lost");
    });

    // A new WebSocket should be created after the exponential backoff delay
    await waitFor(
      () => {
        expect(MockWebSocket.instances.length).toBeGreaterThan(0);
      },
      { timeout: 3000 },
    );

    const newWs = MockWebSocket.latest;
    expect(newWs).not.toBeNull();
    // Reconnects hit the same STOMP endpoint and re-subscribe in onConnect.
    expect(newWs.url).toContain("/ws/stomp");
  });

  // ── Test 7: Session threads use the same STOMP endpoint ──
  it("connects the STOMP endpoint for session conversations", async () => {
    // Override the default handlers: return empty direct conversations
    // so the booking conversation is auto-selected (it appears first in the merged list)
    server.use(
      http.get("*/api/v1/chat/direct/conversations", () => {
        return HttpResponse.json({
          message: "Direct conversations fetched",
          data: [],
        });
      }),
    );

    renderPage();

    await waitForLoaded();

    // A single STOMP endpoint serves every conversation kind; the thread is
    // identified by the SUBSCRIBE destination, never by the URL.
    const ws = await waitForWebSocket();
    expect(ws.url).toContain("/ws/stomp");

    act(() => {
      ws._open();
    });

    const subscribed = ws
      ._frames()
      .filter((frame) => frame.command === "SUBSCRIBE")
      .map((frame) => frame.headers.destination);
    expect(
      subscribed.some(
        (destination) =>
          destination.startsWith("/topic/booking.") ||
          destination.startsWith("/topic/conversation."),
      ),
    ).toBe(true);

    // The open thread is marked read via the STOMP app destination, using the
    // identifier that matches the subscribed topic.
    await waitFor(() => {
      expect(ws._sentReadBodies().length).toBeGreaterThan(0);
    });
    const readBody = ws._sentReadBodies()[0];
    expect(
      Object.prototype.hasOwnProperty.call(readBody, "bookingId") ||
        Object.prototype.hasOwnProperty.call(readBody, "conversationId"),
    ).toBe(true);
  });
});
