import { beforeEach, describe, expect, it, vi } from "vitest";
import { http, HttpResponse } from "msw";
import * as Sentry from "@sentry/react";
import client, { clearGetCache } from "./client";
import { server } from "../test/mocks/server";

/**
 * The response interceptor reported every failed attempt to Sentry, so a GET
 * that retried twice produced three events and ordinary 4xx responses (404,
 * 422, a 401 that is transparently refreshed) were reported as if they were
 * crashes. These tests pin the intended reporting rules.
 */

vi.mock("@sentry/react", () => ({
  captureException: vi.fn(),
  init: vi.fn(),
  browserTracingIntegration: vi.fn(() => ({})),
  replayIntegration: vi.fn(() => ({})),
}));

const PROBE = "/api/v1/sentry-probe";

beforeEach(() => {
  clearGetCache();
  Sentry.captureException.mockClear();
});

describe("Sentry reporting from the API client", () => {
  it("does not report a 404", async () => {
    server.use(http.get(PROBE, () => new HttpResponse(null, { status: 404 })));

    await client.get(PROBE).catch(() => {});

    expect(Sentry.captureException).not.toHaveBeenCalled();
  });

  it("does not report a 422", async () => {
    server.use(
      http.post("/api/v1/sentry-probe-post", () =>
        new HttpResponse(null, { status: 422 }),
      ),
    );

    await client.post("/api/v1/sentry-probe-post", {}).catch(() => {});

    expect(Sentry.captureException).not.toHaveBeenCalled();
  });

  it("does not report a 401 that is successfully refreshed", async () => {
    let attempts = 0;
    server.use(
      http.get(PROBE, () => {
        attempts += 1;
        return attempts === 1
          ? new HttpResponse(null, { status: 401 })
          : HttpResponse.json({ message: "ok", data: { ok: true } });
      }),
      http.post("/api/v1/auth/refresh", () =>
        HttpResponse.json({ message: "ok", data: { token: "refreshed-token" } }),
      ),
    );

    const response = await client.get(PROBE);

    expect(response.status).toBe(200);
    expect(attempts).toBe(2);
    expect(Sentry.captureException).not.toHaveBeenCalled();
  });

  it("reports a 500 exactly once even though the GET is retried", async () => {
    let attempts = 0;
    server.use(
      http.get(PROBE, () => {
        attempts += 1;
        return new HttpResponse(null, { status: 500 });
      }),
    );

    await client.get(PROBE).catch(() => {});

    expect(attempts).toBe(3);
    expect(Sentry.captureException).toHaveBeenCalledTimes(1);
  });

  it("reports a network error only once, after the retries are exhausted", async () => {
    let attempts = 0;
    server.use(
      http.get(PROBE, () => {
        attempts += 1;
        return HttpResponse.error();
      }),
    );

    await client.get(PROBE).catch(() => {});

    expect(attempts).toBe(3);
    expect(Sentry.captureException).toHaveBeenCalledTimes(1);
  });
});
