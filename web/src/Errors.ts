// Classifies a failure from its structure and words its cause from an ErrorMessages catalog, never from its raw message.

import { APIError as GoModeAPIError } from "../../sdk/gomode/ts/v1/api.gen";
import { APIError as VoiceGatewayAPIError } from "../../sdk/voicegateway/ts/v3/api.gen";
import type { ErrorMessages } from "./ErrorMessages";
import { NetworkRequestError } from "./NetworkChanges";

/**
 * What caused a failure. "remote" carries text a remote sent, such as a voice gateway's error, in
 * ErrorDescription.detail and adds no sentence of its own.
 */
export type ErrorCause =
  | "conflict"
  | "device"
  | "forbidden"
  | "invalidResponse"
  | "network"
  | "notFound"
  | "permission"
  | "rateLimited"
  | "rejected"
  | "remote"
  | "server"
  | "storage"
  | "timeout"
  | "unauthorized"
  | "unavailable"
  | "unexpected"
  | "unsupported";

export interface ErrorDescription {
  readonly cause: ErrorCause;
  /** The server's Retry-After wait in whole seconds, or null without one. */
  readonly retryAfterSeconds: number | null;
  /** Text a remote sent that the user may need to act, shown collapsed; never a local exception message. */
  readonly detail: string | null;
}

/** A request the server answered with an HTTP error status. */
export class HttpStatusError extends Error {
  /** How long the server's Retry-After header asks to wait, or null without a valid one. */
  readonly retryAfterMs: number | null;

  /** operation names the request in the message, for logs; retryAfter is the raw Retry-After header. */
  constructor(
    operation: string,
    readonly status: number,
    retryAfter: string | null,
  ) {
    super(`${operation} returned HTTP ${status}`);
    this.name = "HttpStatusError";
    this.retryAfterMs = retryAfterMs(retryAfter);
  }
}

/** A server answer that does not match its contract. */
export class InvalidResponseError extends Error {
  override readonly name = "InvalidResponseError";
}

/** A failure a remote reported as text, such as a voice gateway's error message; the text is its detail. */
export class RemoteError extends Error {
  override readonly name = "RemoteError";
}

/** A Retry-After value of delay seconds or an HTTP date, as milliseconds from now; null when absent or invalid. */
export function retryAfterMs(value: string | null): number | null {
  if (value === null) return null;
  const trimmed = value.trim();
  if (/^\d+$/.test(trimmed)) return Number(trimmed) * 1000;
  const date = Date.parse(trimmed);
  return Number.isNaN(date) ? null : Math.max(0, date - Date.now());
}

function description(cause: ErrorCause, retryAfter: number | null, detail: string | null): ErrorDescription {
  return { cause, retryAfterSeconds: retryAfter === null ? null : Math.ceil(retryAfter / 1000), detail };
}

// Server error codes with a cause of their own, as the voice gateway's ErrorCode names them.
const CODE_CAUSES: Partial<Record<string, ErrorCause>> = {
  FORBIDDEN: "forbidden",
  RATE_LIMITED: "rateLimited",
  UNAUTHORIZED: "unauthorized",
  VOICE_BRIDGE_UNAVAILABLE: "unavailable",
};

// The server's error code decides first; an unknown code falls back to the status.
function httpCause(status: number, code: string | null): ErrorCause {
  const byCode = code === null ? undefined : CODE_CAUSES[code];
  if (byCode !== undefined) return byCode;
  if (status === 401) return "unauthorized";
  if (status === 403) return "forbidden";
  if (status === 404 || status === 410) return "notFound";
  if (status === 408 || status === 504) return "timeout";
  if (status === 409 || status === 412) return "conflict";
  if (status === 429) return "rateLimited";
  if (status === 502 || status === 503) return "unavailable";
  return status >= 500 ? "server" : "rejected";
}

// Media, speech, and storage APIs report their failures as DOMException names.
function domCause(name: string): ErrorCause {
  switch (name) {
    case "NotAllowedError":
    case "SecurityError":
      return "permission";
    case "InvalidStateError":
    case "NotFoundError":
    case "NotReadableError":
    case "OverconstrainedError":
      return "device";
    case "NotSupportedError":
      return "unsupported";
    case "QuotaExceededError":
      return "storage";
    case "TimeoutError":
      return "timeout";
    case "NetworkError":
      return "network";
    default:
      return "unexpected";
  }
}

/** Classifies error from its type, status, code, and Retry-After; never from its message. */
export function describeError(error: unknown): ErrorDescription {
  if (error instanceof HttpStatusError) return description(httpCause(error.status, null), error.retryAfterMs, null);
  if (error instanceof VoiceGatewayAPIError || error instanceof GoModeAPIError) {
    const wait = retryAfterMs(error.retryAfter);
    // The generated client puts the server's client-facing message, or a non-JSON body, in message.
    const detail = error.message.trim() && error.message !== error.code ? error.message : null;
    return description(httpCause(error.status, error.code), wait, error.status >= 500 ? null : detail);
  }
  if (error instanceof NetworkRequestError)
    return description(
      error.cause instanceof DOMException && error.cause.name === "TimeoutError" ? "timeout" : "network",
      null,
      null,
    );
  if (error instanceof InvalidResponseError) return description("invalidResponse", null, null);
  if (error instanceof RemoteError) return description("remote", null, error.message);
  if (error instanceof DOMException) return description(domCause(error.name), null, null);
  return description("unexpected", null, null);
}

/** The sentence for description's cause; empty for "remote", whose detail speaks for it. */
function errorCauseText(messages: ErrorMessages, d: ErrorDescription): string {
  switch (d.cause) {
    case "conflict":
      return messages.errorConflict;
    case "device":
      return messages.errorDevice;
    case "forbidden":
      return messages.errorForbidden;
    case "invalidResponse":
      return messages.errorInvalidResponse;
    case "network":
      return messages.errorNetwork;
    case "notFound":
      return messages.errorNotFound;
    case "permission":
      return messages.errorPermission;
    case "rateLimited":
      return d.retryAfterSeconds === null
        ? messages.errorRateLimited
        : messages.errorRateLimitedFor.replace("{seconds}", String(d.retryAfterSeconds));
    case "rejected":
      return messages.errorRejected;
    case "remote":
      return "";
    case "server":
      return messages.errorServer;
    case "storage":
      return messages.errorStorage;
    case "timeout":
      return messages.errorTimeout;
    case "unauthorized":
      return messages.errorUnauthorized;
    case "unavailable":
      return messages.errorUnavailable;
    case "unexpected":
      return messages.errorUnexpected;
    case "unsupported":
      return messages.errorUnsupported;
  }
}

/** The action sentence followed by the cause's sentence, when there is one. */
export function errorSentence(messages: ErrorMessages, action: string, d: ErrorDescription | null): string {
  const cause = d === null ? "" : errorCauseText(messages, d);
  return cause ? `${action} ${cause}` : action;
}
