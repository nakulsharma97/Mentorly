/**
 * Cancelling a booking.
 *
 * The cancel endpoint has existed as both PUT and POST over time, so the SPA
 * tries PUT first and falls back to POST. That fallback exists only for a
 * missing/unsupported route (404/405) — falling back on ANY failure turned a
 * 403 or 400 into a second state-changing request, and would double-cancel the
 * moment the backend implements PUT.
 *
 * `put`/`post` are injected so the decision is testable without a DOM.
 */
export const CANCEL_FALLBACK_STATUSES = [404, 405];

export async function cancelBookingWithFallback({ put, post, bookingId }) {
  try {
    return await put(`/api/v1/bookings/${bookingId}/cancel`);
  } catch (error) {
    const status = Number(error?.response?.status);
    if (CANCEL_FALLBACK_STATUSES.includes(status)) {
      return post(`/api/v1/bookings/${bookingId}/cancel`);
    }
    throw error;
  }
}
