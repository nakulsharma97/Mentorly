import * as Sentry from "@sentry/react";

export function initSentry() {
  const dsn = import.meta.env.VITE_SENTRY_DSN;
  if (!dsn) return;
  Sentry.init({
    dsn,
    environment: import.meta.env.VITE_APP_ENV || "development",
    tracesSampleRate: 0.1,
    replaysOnErrorSampleRate: 1.0,
    // sendDefaultPii is intentionally NOT enabled: no cookies, request bodies or
    // user identifiers are attached to events.
    ignoreErrors: [
      "ResizeObserver loop limit exceeded",
      "ResizeObserver loop completed with undelivered notifications",
    ],
    beforeSend(event, hint) {
      const error = hint?.originalException;
      // The API client only reports unexpected failures, but anything that
      // reaches Sentry another way gets the same filter: cancelled requests and
      // 4xx responses are expected, not defects.
      if (error?.code === "ERR_CANCELED") {
        return null;
      }
      if (error?.isAxiosError && error?.response && Number(error.response.status) < 500) {
        return null;
      }
      return event;
    },
    integrations: [
      Sentry.browserTracingIntegration(),
      Sentry.replayIntegration({ maskAllText: true, blockAllMedia: true }),
    ],
  });
}
