import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { http, HttpResponse } from "msw";
import client, {
  clearAuthSessionState,
  clearGetCache,
  persistAuthSession,
  setAuthToken,
} from "./client";
import { server } from "../test/mocks/server";

/**
 * The GET dedup cache is keyed on `config.url` only, so axios `params` are not
 * part of the key. These tests pin the intended behaviour: two different param
 * sets must never share a cache entry or an in-flight request, identical
 * requests must still de-duplicate, and a new login must not see the previous
 * user's cached responses.
 */

const SEARCH_URL = "/api/v1/search/mentors";
const ME_URL = "/api/v1/users/me";

let searchHits = 0;

beforeEach(() => {
  clearGetCache();
  window.localStorage.clear();
  window.sessionStorage.clear();
  searchHits = 0;

  server.use(
    http.get(SEARCH_URL, ({ request }) => {
      searchHits += 1;
      const q = new URL(request.url).searchParams.get("q") ?? "";
      return HttpResponse.json({ message: "ok", data: { q } });
    }),
    http.get(ME_URL, ({ request }) =>
      HttpResponse.json({
        message: "ok",
        data: { authorization: request.headers.get("Authorization") ?? null },
      }),
    ),
  );
});

afterEach(() => {
  clearGetCache();
  clearAuthSessionState({ preserveCookies: true });
});

describe("GET dedup cache keys", () => {
  it("returns each param set its own data and hits the network for both", async () => {
    const alpha = await client.get(SEARCH_URL, { params: { q: "alpha" } });
    const beta = await client.get(SEARCH_URL, { params: { q: "beta" } });

    expect(alpha.data.data.q).toBe("alpha");
    expect(beta.data.data.q).toBe("beta");
    expect(searchHits).toBe(2);
  });

  it("does not let concurrent requests with different params share a response", async () => {
    const [alpha, beta] = await Promise.all([
      client.get(SEARCH_URL, { params: { q: "alpha" } }),
      client.get(SEARCH_URL, { params: { q: "beta" } }),
    ]);

    expect(alpha.data.data.q).toBe("alpha");
    expect(beta.data.data.q).toBe("beta");
    expect(searchHits).toBe(2);
  });

  it("still de-duplicates the same url and params, including key order", async () => {
    const first = await client.get(SEARCH_URL, { params: { q: "alpha", page: 2 } });
    const second = await client.get(SEARCH_URL, { params: { page: 2, q: "alpha" } });

    expect(second.data.data.q).toBe("alpha");
    expect(second.data).toEqual(first.data);
    expect(searchHits).toBe(1);
  });
});

describe("GET in-flight cleanup on failed auth", () => {
  it("settles every caller when a 401 cannot be refreshed", async () => {
    setAuthToken("expired-token");
    server.use(
      http.get(SEARCH_URL, () =>
        HttpResponse.json({ message: "unauthorized" }, { status: 401 }),
      ),
      http.post("/api/v1/auth/refresh", () =>
        HttpResponse.json({ message: "no session" }, { status: 401 }),
      ),
    );

    // Both callers share one in-flight request; the primary is the one that
    // hits the 401 → refresh → failure path. Before the fix the piggybacker
    // stayed attached to a promise that was never settled, so this hung until
    // the test timed out.
    const results = await Promise.allSettled([
      client.get(SEARCH_URL),
      client.get(SEARCH_URL),
    ]);

    expect(results.map((r) => r.status)).toEqual(["rejected", "rejected"]);
  });

  it("does not leave a stale in-flight entry behind after the failure", async () => {
    setAuthToken("expired-token");
    server.use(
      http.get(SEARCH_URL, () =>
        HttpResponse.json({ message: "unauthorized" }, { status: 401 }),
      ),
      http.post("/api/v1/auth/refresh", () =>
        HttpResponse.json({ message: "no session" }, { status: 401 }),
      ),
    );

    await expect(client.get(SEARCH_URL)).rejects.toBeTruthy();

    // The next request must go to the network again rather than piggyback on
    // the settled-and-cleared promise; it rejects (401) instead of hanging.
    const second = await client.get(SEARCH_URL).then(
      () => "resolved",
      () => "rejected",
    );
    expect(second).toBe("rejected");
  });
});

describe("GET cache and auth switches", () => {
  it("does not serve the previous user's cached /users/me after a new login", async () => {
    setAuthToken("token-user-a");
    const asUserA = await client.get(ME_URL);
    expect(asUserA.data.data.authorization).toBe("Bearer token-user-a");

    clearAuthSessionState({ preserveCookies: true });
    persistAuthSession({ token: "token-user-b", email: "b@example.test", role: "LEARNER" });

    const asUserB = await client.get(ME_URL);

    expect(asUserB.data.data.authorization).toBe("Bearer token-user-b");
  });
});
