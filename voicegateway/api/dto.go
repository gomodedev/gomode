// Voice gateway API errors: ErrorCode values, JSON error responses, WriteJSON, WriteError

// Package api provides shared voice gateway API infrastructure.
package api

import (
	"encoding/json/v2"
	"log/slog"
	"net/http"

	"github.com/maruel/apisdkgen/apidto"
)

// ErrorCode is a machine-readable error identifier.
type ErrorCode string

// Error is a voice gateway API error; [WriteError] writes it.
type Error = apidto.Error[ErrorCode]

// ErrorResponse is the JSON body of a voice gateway error response.
type ErrorResponse = apidto.ErrorResponse[ErrorCode]

// Standard error codes.
const (
	CodeBadRequest    ErrorCode = "BAD_REQUEST"
	CodeUnauthorized  ErrorCode = "UNAUTHORIZED"
	CodeForbidden     ErrorCode = "FORBIDDEN"
	CodeNotFound      ErrorCode = "NOT_FOUND"
	CodeConflict      ErrorCode = "CONFLICT"
	CodeInternalError ErrorCode = "INTERNAL_ERROR"

	CodeVoiceBridgeUnavailable ErrorCode = "VOICE_BRIDGE_UNAVAILABLE"
	CodeVoiceOfferFailed       ErrorCode = "VOICE_OFFER_FAILED"
	// CodeRateLimited answers 429; its Retry-After header, when present, says when to retry.
	CodeRateLimited ErrorCode = "RATE_LIMITED"
)

// WriteJSON writes v as a JSON response with the given HTTP status. log receives
// encoding failures.
func WriteJSON(log *slog.Logger, w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	if err := json.MarshalWrite(w, v); err != nil {
		log.Error("json encode", "err", err)
	}
}

// WriteError writes e as the JSON error response to r with its HTTP status and
// the request ID that [apidto.RequestIDHandler] set on r. The body omits the
// cause. Under the same rid, it logs a 5xx e as an error and another e with a
// cause as a warning, both with the cause.
func WriteError(log *slog.Logger, w http.ResponseWriter, r *http.Request, e *Error) {
	rid := r.Header.Get("X-Request-ID")
	switch {
	case e.Status >= http.StatusInternalServerError:
		log.ErrorContext(r.Context(), "api error", "rid", rid, "err", e)
	case e.Cause != nil:
		log.WarnContext(r.Context(), "api error", "rid", rid, "err", e)
	}
	WriteJSON(log, w, e.Status, e.Response(rid))
}
