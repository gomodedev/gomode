// Code generated from web/src by scripts/build_frontend.mjs. DO NOT EDIT.

// web/src/ErrorMessages.ts
/**
* Each error* cause is a fragment or short sentence, ending in a period, that follows the one naming the failed action. errorDetails labels the
* collapsed technical details and errorRequestId their request ID line. {wait} is the server's Retry-After wait,
* which formatWait words in errorLocale, the catalog's BCP 47 language tag.
*/
var defaultErrorMessages = {
	errorConflict: "Changed meanwhile. Reload and retry.",
	errorDetails: "Details",
	errorDevice: "Device busy or disconnected.",
	errorForbidden: "Account not allowed.",
	errorInvalidResponse: "Unexpected server answer.",
	errorLocale: "en",
	errorNetwork: "Check connection.",
	errorNotFound: "Not found on the server.",
	errorOffline: "Browser offline.",
	errorPermission: "Blocked by the browser. Check site permissions.",
	errorRateLimited: "Too many requests. Retry later.",
	errorRateLimitedFor: "Too many requests. Retry in {wait}.",
	errorRejected: "Refused by the server.",
	errorRequestId: "Request ID: {id}",
	errorServer: "Server failed. Retry later.",
	errorStorage: "Browser storage unavailable.",
	errorTimeout: "Server timed out.",
	errorTooLarge: "Too large for the server.",
	errorUnauthorized: "Sign in again.",
	errorUnavailable: "Service unavailable. Retry later.",
	errorUnexpected: "Unexpected error.",
	errorUnsupported: "Not supported by this browser."
};
export { defaultErrorMessages };
