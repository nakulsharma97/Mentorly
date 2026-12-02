/**
 * The wallet ledger endpoint is paged: it returns Spring's page envelope
 * ({ content, totalElements, ... }). Ask for the largest page the API allows and
 * read the rows from `content`, while still tolerating a plain array response.
 */
export const LEDGER_PAGE_PARAMS = { page: 0, size: 100 };

export const ledgerPageEntries = (response) => {
  const payload = response?.data?.data;
  if (Array.isArray(payload)) return payload;
  if (Array.isArray(payload?.content)) return payload.content;
  return [];
};

/**
 * Page metadata for the ledger response: how many entries exist in total and
 * whether the page that was just read is the last one. Tolerates a plain array
 * (older/other responses) by treating it as complete.
 */
export const ledgerPageInfo = (response) => {
  const payload = response?.data?.data;
  if (Array.isArray(payload)) {
    return { total: payload.length, last: true, totalPages: 1 };
  }
  const total = Number(payload?.totalElements ?? payload?.total ?? 0);
  const size = Number(payload?.size ?? 0);
  const totalPages = Number(payload?.totalPages ?? 0);
  return {
    total: Number.isFinite(total) ? total : 0,
    last: payload?.last ?? totalPages <= 1,
    totalPages: Number.isFinite(totalPages) ? totalPages : 1,
    size,
  };
};
