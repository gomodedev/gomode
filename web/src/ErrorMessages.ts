// Shared English causes of failures, independent of the classifier and the voice runtime.

/**
 * Each error* cause except errorDetails is one sentence that follows the sentence naming the failed
 * action; errorDetails labels the disclosure of a remote's own text. {seconds} is the server's
 * Retry-After wait, rounded up.
 */
export const defaultErrorMessages = {
  errorConflict: "It changed in the meantime. Reload and try again.",
  errorDetails: "Details",
  errorDevice: "The device is busy or disconnected.",
  errorForbidden: "Your account is not allowed to do this.",
  errorInvalidResponse: "The server sent an unexpected answer.",
  errorNetwork: "Check your connection.",
  errorNotFound: "The server could not find it.",
  errorPermission: "Your browser blocked it. Check the site permissions.",
  errorRateLimited: "Too many requests. Try again later.",
  errorRateLimitedFor: "Too many requests. Try again in {seconds} s.",
  errorRejected: "The server refused the request.",
  errorServer: "The server failed. Try again later.",
  errorStorage: "Browser storage is unavailable.",
  errorTimeout: "The server did not answer in time.",
  errorUnauthorized: "Sign in again.",
  errorUnavailable: "The service is unavailable. Try again later.",
  errorUnexpected: "An unexpected error occurred.",
  errorUnsupported: "This browser does not support it.",
};

export type ErrorMessages = typeof defaultErrorMessages;
