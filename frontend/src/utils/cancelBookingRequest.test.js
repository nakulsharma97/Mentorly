import { describe, expect, it, vi } from "vitest";

import { cancelBookingWithFallback } from "./cancelBookingRequest";

const httpError = (status) => Object.assign(new Error(`HTTP ${status}`), {
  response: { status },
});

describe("cancelBookingWithFallback", () => {
  it("uses PUT when it works and never calls POST", async () => {
    const put = vi.fn().mockResolvedValue({ ok: true });
    const post = vi.fn();

    const result = await cancelBookingWithFallback({ put, post, bookingId: 7 });

    expect(result).toEqual({ ok: true });
    expect(put).toHaveBeenCalledWith("/api/v1/bookings/7/cancel");
    expect(post).not.toHaveBeenCalled();
  });

  it("falls back to POST only when the PUT route does not exist", async () => {
    for (const status of [404, 405]) {
      const put = vi.fn().mockRejectedValue(httpError(status));
      const post = vi.fn().mockResolvedValue({ ok: true });

      await expect(cancelBookingWithFallback({ put, post, bookingId: 7 }))
        .resolves.toEqual({ ok: true });
      expect(post).toHaveBeenCalledTimes(1);
    }
  });

  it("rethrows an authorization or validation failure without a second request", async () => {
    for (const status of [400, 403, 409, 500]) {
      const put = vi.fn().mockRejectedValue(httpError(status));
      const post = vi.fn();

      await expect(cancelBookingWithFallback({ put, post, bookingId: 7 }))
        .rejects.toThrow(`HTTP ${status}`);
      expect(post).not.toHaveBeenCalled();
    }
  });

  it("does not fire POST on a network error with no response", async () => {
    const put = vi.fn().mockRejectedValue(new Error("network down"));
    const post = vi.fn();

    await expect(cancelBookingWithFallback({ put, post, bookingId: 7 }))
      .rejects.toThrow("network down");
    expect(post).not.toHaveBeenCalled();
  });
});
