// Shared English causes of failures and the technical details' labels, independent of the classifier and the voice runtime.

/**
 * Each error* cause is one sentence that follows the sentence naming the failed action. errorDetails labels the
 * collapsed technical details and errorRequestId their request ID line. {wait} is the server's Retry-After wait,
 * which formatWait words in errorLocale, the catalog's BCP 47 language tag.
 */
export const defaultErrorMessages = {
  errorConflict: "It changed in the meantime. Reload and try again.",
  errorDetails: "Details",
  errorDevice: "The device is busy or disconnected.",
  errorForbidden: "Your account is not allowed to do this.",
  errorInvalidResponse: "The server sent an unexpected answer.",
  errorLocale: "en",
  errorNetwork: "Check your connection.",
  errorNotFound: "The server could not find it.",
  errorOffline: "The browser is offline.",
  errorPermission: "Your browser blocked it. Check the site permissions.",
  errorRateLimited: "Too many requests. Try again later.",
  errorRateLimitedFor: "Too many requests. Try again in {wait}.",
  errorRejected: "The server refused the request.",
  errorRequestId: "Request ID: {id}",
  errorServer: "The server failed. Try again later.",
  errorStorage: "Browser storage is unavailable.",
  errorTimeout: "The server did not answer in time.",
  errorTooLarge: "The request is too large for the server.",
  errorUnauthorized: "Sign in again.",
  errorUnavailable: "The service is unavailable. Try again later.",
  errorUnexpected: "An unexpected error occurred.",
  errorUnsupported: "This browser does not support it.",
};

export type ErrorMessages = typeof defaultErrorMessages;
