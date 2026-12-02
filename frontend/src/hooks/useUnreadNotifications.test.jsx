import { act, renderHook } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import useUnreadNotifications from "./useUnreadNotifications";

const { getSpy } = vi.hoisted(() => ({ getSpy: vi.fn() }));

vi.mock("../api/client", () => ({
  default: { get: getSpy },
}));

/**
 * The unread-count hook is mounted by useAuth in the app shell, so it also
 * exists for signed-out visitors. Polling then means a 401 + failed refresh
 * every 15 seconds on the public landing page, so `enabled: false` must stop
 * both the initial fetch and the interval.
 */
async function advance(ms) {
  await act(async () => {
    await vi.advanceTimersByTimeAsync(ms);
  });
}

describe("useUnreadNotifications – enabled gate", () => {
  beforeEach(() => {
    vi.useFakeTimers();
    getSpy.mockReset();
    getSpy.mockResolvedValue({ data: { data: 4 } });
  });

  afterEach(() => {
    vi.useRealTimers();
  });

  it("makes no request while disabled (signed-out visitor)", async () => {
    const { unmount } = renderHook(() => useUnreadNotifications({ enabled: false }));
    await advance(60_000);

    expect(getSpy).not.toHaveBeenCalled();
    unmount();
  });

  it("polls once enabled and stops again when unmounted", async () => {
    const { unmount } = renderHook(() => useUnreadNotifications({ enabled: true }));
    await advance(15_000);

    expect(getSpy).toHaveBeenCalledWith("/api/v1/notifications/unread-count", {
      dedupe: false,
    });
    const callsWhileEnabled = getSpy.mock.calls.length;
    expect(callsWhileEnabled).toBeGreaterThan(0);

    unmount();
    await advance(60_000);
    expect(getSpy.mock.calls.length).toBe(callsWhileEnabled);
  });
});
