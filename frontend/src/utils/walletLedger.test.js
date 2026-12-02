import { describe, expect, it } from "vitest";

import { LEDGER_PAGE_PARAMS, ledgerPageEntries, ledgerPageInfo } from "./walletLedger";

describe("ledgerPageEntries", () => {
  it("reads the rows from a Spring page envelope", () => {
    const rows = [{ id: 2 }, { id: 1 }];

    expect(
      ledgerPageEntries({ data: { data: { content: rows, totalElements: 2 } } }),
    ).toEqual(rows);
  });

  it("still accepts a plain array", () => {
    const rows = [{ id: 1 }];

    expect(ledgerPageEntries({ data: { data: rows } })).toEqual(rows);
  });

  it("returns an empty list for a missing or malformed payload", () => {
    expect(ledgerPageEntries({ data: { data: null } })).toEqual([]);
    expect(ledgerPageEntries({})).toEqual([]);
    expect(ledgerPageEntries(undefined)).toEqual([]);
  });

  it("requests the API's largest page", () => {
    expect(LEDGER_PAGE_PARAMS).toEqual({ page: 0, size: 100 });
  });
});

describe("ledgerPageInfo", () => {
  it("reports how many entries exist beyond the first page", () => {
    const info = ledgerPageInfo({
      data: { data: { content: [], totalElements: 250, totalPages: 3, size: 100, last: false } },
    });

    expect(info.total).toBe(250);
    expect(info.last).toBe(false);
    expect(info.totalPages).toBe(3);
  });

  it("treats a plain array response as complete", () => {
    expect(ledgerPageInfo({ data: { data: [{ id: 1 }, { id: 2 }] } })).toEqual({
      total: 2,
      last: true,
      totalPages: 1,
    });
  });

  it("returns zero rather than NaN for a malformed payload", () => {
    expect(ledgerPageInfo({}).total).toBe(0);
    expect(ledgerPageInfo(undefined).total).toBe(0);
  });
});
