// Classifies any thrown value from its structure and words it "<Action>. <Cause>." with collapsed technical details.

/**
 * Turns a failure into what a host shows: the sentence "<Action>. <Cause>." and the technical details that a view
 * shows collapsed under it.
 *
 * Classification and wording are separate steps. describeError reads a failure's type, HTTP status, server error
 * code, details, and Retry-After, never its message text, and returns a language-independent ErrorDescription.
 * errorMessage words a description in an ErrorMessages catalog's language, so a view that stores the description
 * can word it again after a language change.
 *
 * A host supplies three things:
 *
 * - Its action sentence, already translated, such as "Could not save.".
 * - A CodeCause: its sentence for a server error code, which can read the error's details, such as a limit. It
 *   returns null for a code it does not word, and the generic cause of the HTTP status applies.
 * - Optionally an ErrorClassifier for its own Error classes, which runs before the core's, and builds its result
 *   with describeCause or describeStatement.
 *
 * A host throws CauseError for a cause it already worded, and sends requests through fetchServer so that a lost
 * connection reads as one rather than as a programming error's TypeError. A route outside a generated client
 * throws responseError(response) for an HTTP error answer, so it reads like an SDK call's.
 *
 * Every apisdkgen SDK declares its own APIError class, so instanceof would require Go Mode to import each host's
 * SDK. describeError recognizes one by structure instead: an Error whose status is a number, code a string,
 * retryAfter and requestId a string or null, and details an object or absent. No browser or library error
 * carries these five fields together. A brand, such as a Symbol.for key that apisdkgen sets, would need a
 * generator change and an SDK roll in every host first, and would miss an APIError that a host builds itself
 * from a response outside its SDK. The generated client puts the server's message, which is English for logs,
 * in message; it only ever shows in the details. A body that is not the error model, such as a proxy's HTML page,
 * gets the code "UNKNOWN" and its body as message: describeError keeps its status and drops the body.
 */

import type { ErrorMessages } from "./ErrorMessages";

/**
 * Why a failure happened, worded by the catalog. "remote" carries text a remote sent, such as a voice gateway's
 * error, in ErrorDescription.detail and adds no sentence of its own.
 */
export type ErrorCause =
  | "conflict"
  | "device"
  | "forbidden"
  | "invalidResponse"
  | "network"
  | "notFound"
  | "offline"
  | "permission"
  | "rateLimited"
  | "rejected"
  | "remote"
  | "server"
  | "storage"
  | "timeout"
  | "tooLarge"
  | "unauthorized"
  | "unavailable"
  | "unexpected"
  | "unsupported";

/** The HTTP answer of a failed request. */
export interface ServerFailure {
  readonly status: number;
  /** The error model's code; null when the body is not the error model, such as a proxy's page. */
  readonly code: string | null;
  /** The server's message, English for logs; null when it is absent or repeats the code. */
  readonly message: string | null;
  /** The error model's details, such as a limit; null without any. */
  readonly details: Readonly<Record<string, unknown>> | null;
  /** The ID under which the server logs the request; null without one. */
  readonly requestId: string | null;
  /** The wait that Retry-After asks for in whole seconds, at least 1; null without a valid header. */
  readonly retryAfterSeconds: number | null;
}

/** A failure classified independently of language. Build one only through describeError, describeCause, or describeStatement. */
export type ErrorDescription =
  | (DescriptionFields & {
      /** A host's own cause. */
      readonly cause: "stated";
      /** The host's own sentence, already translated. */
      readonly statement: string;
    })
  | (DescriptionFields & {
      /** The generic cause; a host's CodeCause may word a server failure instead. */
      readonly cause: ErrorCause;
      readonly statement: null;
    });

interface DescriptionFields {
  /** The HTTP answer, when the failure is one. */
  readonly server: ServerFailure | null;
  /** Technical text shown collapsed, such as a remote's text or an unexpected error's message; null without any. */
  readonly detail: string | null;
}

/** The host's sentence for failure's error code, or null to use the generic cause of its status. */
export type CodeCause = (failure: ServerFailure & { readonly code: string }) => string | null;

/** Classifies a host's own failures, or returns null to let describeError classify it. */
export type ErrorClassifier = (error: unknown) => ErrorDescription | null;

/** What a view shows for a failure. */
export interface ErrorMessage {
  /** "<Action>. <Cause>." */
  readonly text: string;
  /** Technical details shown collapsed: the code and the server's message, the request ID, or a remote's text. */
  readonly details: string | null;
}

// Brands of the error classes that describeError tells apart. A Node realm can load two copies of this module, the
// source and web/dist, so instanceof of each class checks the brand that every copy's instances carry.
const CAUSE_ERROR: unique symbol = Symbol.for("gomode.CauseError");
const NETWORK_REQUEST_ERROR: unique symbol = Symbol.for("gomode.NetworkRequestError");
const INVALID_RESPONSE_ERROR: unique symbol = Symbol.for("gomode.InvalidResponseError");
const REMOTE_ERROR: unique symbol = Symbol.for("gomode.RemoteError");

// instanceof of a branded class: the brand for the class itself, and the prototype chain for a subclass of it.
function isBranded(
  cls: abstract new (...a: never[]) => unknown,
  branded: abstract new (...a: never[]) => unknown,
  brand: symbol,
  value: unknown,
): boolean {
  if (cls !== branded) return Function.prototype[Symbol.hasInstance].call(cls, value);
  return typeof value === "object" && value !== null && brand in value;
}

/** A failure whose message is its cause already worded for users, such as "The camera is not ready.". */
export class CauseError extends Error {
  override readonly name = "CauseError";
  get [CAUSE_ERROR](): true {
    return true;
  }
  static [Symbol.hasInstance](value: unknown): boolean {
    return isBranded(this, CauseError, CAUSE_ERROR, value);
  }
}

/**
 * A request that did not reach the server, or a response body that the connection lost; cause holds fetch's
 * TypeError, or the DOMException of a TimeoutError deadline.
 */
export class NetworkRequestError extends Error {
  override readonly name = "NetworkRequestError";
  get [NETWORK_REQUEST_ERROR](): true {
    return true;
  }
  static [Symbol.hasInstance](value: unknown): boolean {
    return isBranded(this, NetworkRequestError, NETWORK_REQUEST_ERROR, value);
  }
}

// fetch reports a lost connection as a TypeError, and an AbortSignal.timeout deadline as a TimeoutError.
function networkError(error: unknown): unknown {
  const lost = error instanceof TypeError || (error instanceof DOMException && error.name === "TimeoutError");
  return lost ? new NetworkRequestError(error.message, { cause: error }) : error;
}

/**
 * fetch that rejects with a NetworkRequestError when the connection fails, so that describeError tells it apart
 * from a TypeError that code throws. The response's body rejects the same way when the connection drops or the
 * deadline passes while it streams, whichever of getReader, json, text, arrayBuffer, or blob reads it. An abort
 * rejects with its reason unchanged.
 */
export async function fetchServer(input: RequestInfo | URL, init: RequestInit | undefined): Promise<Response> {
  let response: Response;
  try {
    response = await fetch(input, init);
  } catch (error) {
    throw networkError(error);
  }
  const source = response.body;
  if (source == null) return response;
  const reader = source.getReader();
  const body = new ReadableStream<Uint8Array>(
    {
      async pull(controller) {
        try {
          const chunk = await reader.read();
          if (chunk.done) controller.close();
          else controller.enqueue(chunk.value);
        } catch (error) {
          controller.error(networkError(error));
        }
      },
      cancel: (reason) => reader.cancel(reason),
    },
    { highWaterMark: 0 },
  );
  return new Response(body, { status: response.status, statusText: response.statusText, headers: response.headers });
}

// The generated client's code for a body that is not the error model.
const NON_MODEL_CODE = "UNKNOWN";

/**
 * An HTTP error answer of a route outside a generated client, with the fields of an apisdkgen APIError so that
 * describeError and isAPIError read it alike.
 */
export class ResponseError extends Error implements APIErrorFields {
  override readonly name = "ResponseError";

  constructor(
    readonly status: number,
    readonly code: string,
    readonly details: Record<string, unknown> | undefined,
    readonly retryAfter: string | null,
    readonly requestId: string | null,
  ) {
    super(code);
  }
}

/**
 * The error that response, an HTTP error answer, reports: its error model's code, message, and details, its
 * Retry-After, and its X-Request-ID. A body that is not the error model, such as a proxy's page, gets the code
 * "UNKNOWN" as a generated client does, and its text is dropped: it may hold credentials or markup. A failure to
 * read the body, such as a NetworkRequestError from fetchServer or an abort, rejects as itself.
 */
export async function responseError(response: Response): Promise<ResponseError> {
  const text = await response.text();
  const retryAfter = response.headers.get("Retry-After");
  const requestId = response.headers.get("X-Request-ID");
  let body: unknown = null;
  try {
    body = JSON.parse(text);
  } catch {
    // Not the error model; the status speaks for it.
  }
  const model = typeof body === "object" && body !== null ? (body as Record<string, unknown>) : null;
  const error =
    typeof model?.["error"] === "object" && model["error"] !== null
      ? (model["error"] as Record<string, unknown>)
      : null;
  if (typeof error?.["code"] !== "string")
    return new ResponseError(response.status, NON_MODEL_CODE, undefined, retryAfter, requestId);
  const details = model?.["details"];
  const e = new ResponseError(
    response.status,
    error["code"],
    typeof details === "object" && details !== null ? (details as Record<string, unknown>) : undefined,
    retryAfter,
    requestId,
  );
  if (typeof error["message"] === "string") e.message = error["message"];
  return e;
}

/** A server answer that does not match its contract. */
export class InvalidResponseError extends Error {
  override readonly name = "InvalidResponseError";
  get [INVALID_RESPONSE_ERROR](): true {
    return true;
  }
  static [Symbol.hasInstance](value: unknown): boolean {
    return isBranded(this, InvalidResponseError, INVALID_RESPONSE_ERROR, value);
  }
}

/** The fetch that a generated client's createApiClient takes. */
export type FetchFn = (url: string, init?: RequestInit) => Promise<Response>;

/**
 * A generated client from create whose calls send through fetchFn and report an answer or event that fails the
 * client's decoding as an InvalidResponseError: a call rejects with it, and a stream passes it to its handlers'
 * onError. The clients that its methods return, such as a scope's from org(id), are validated the same way.
 *
 * apisdkgen validates with plain TypeErrors and JSON.parse reports SyntaxError, which describeError cannot tell
 * from a programming error without reading its message. Each call gets its own client, so the call knows whether
 * its request got a successful answer: a TypeError or SyntaxError after one comes from decoding it. A body lost
 * mid-read is already a NetworkRequestError when fetchFn is fetchServer.
 *
 * A stream method takes a handlers object with onError, and reports there both a decoding failure and an
 * exception that a handler throws. validatedClient wraps the other handlers to recognize what they throw, and
 * passes it to onError unchanged; a TypeError or SyntaxError from anywhere else is the event's decoding.
 *
 * A method that returns a plain object returns a scope, whose calls each build their scope again from a fresh
 * client. Any other result, such as a stream's EventSource, returns unchanged.
 */
export function validatedClient<C extends object>(create: (fetchFn: FetchFn) => C, fetchFn: FetchFn): C {
  return validatedScope(create(fetchFn), create, fetchFn);
}

// scope is the client that open builds; open builds it again for each call so that the call owns its fetch.
function validatedScope<C extends object>(scope: C, open: (fetchFn: FetchFn) => C, fetchFn: FetchFn): C {
  return new Proxy(scope, {
    get(target, key, receiver) {
      const value: unknown = Reflect.get(target, key, receiver);
      if (typeof value !== "function") return value;
      return (...args: unknown[]): unknown => {
        let answered = false;
        const client = open(async (url, init) => {
          const response = await fetchFn(url, init);
          answered ||= response.ok;
          return response;
        });
        const method = Reflect.get(client, key) as (...a: unknown[]) => unknown;
        const name = String(key);
        const result = method.apply(
          client,
          args.map((arg) => (isStreamHandlers(arg) ? validatedHandlers(arg, name) : arg)),
        );
        if (result instanceof Promise)
          return result.catch((error: unknown) => {
            if (answered && isDecodingError(error))
              throw new InvalidResponseError(`Invalid answer to ${name}`, { cause: error });
            throw error;
          });
        if (isPlainObject(result))
          return validatedScope(
            result,
            (f) => (Reflect.get(open(f), key) as (...a: unknown[]) => object)(...args),
            fetchFn,
          );
        return result;
      };
    },
  });
}

function isDecodingError(error: unknown): boolean {
  return error instanceof TypeError || error instanceof SyntaxError;
}

function isPlainObject(value: unknown): value is object {
  return typeof value === "object" && value !== null && Object.getPrototypeOf(value) === Object.prototype;
}

// The handlers argument of an apisdkgen stream method.
interface StreamHandlers {
  readonly onError: (error: unknown) => void;
}

function isStreamHandlers(value: unknown): value is StreamHandlers {
  return isPlainObject(value) && typeof (value as Partial<StreamHandlers>).onError === "function";
}

function validatedHandlers(handlers: StreamHandlers, stream: string): StreamHandlers {
  // The generated code passes what a handler throws to onError at once, so one slot holds it.
  let thrown: { readonly error: unknown } | null = null;
  const wrapped: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(handlers)) {
    if (typeof value !== "function") {
      wrapped[key] = value;
      continue;
    }
    const handler = value as (...a: unknown[]) => unknown;
    wrapped[key] = (...a: unknown[]): unknown => {
      try {
        return handler.apply(handlers, a);
      } catch (error) {
        thrown = { error };
        throw error;
      }
    };
  }
  wrapped["onError"] = (error: unknown) => {
    const own = thrown !== null && thrown.error === error;
    thrown = null;
    handlers.onError(
      !own && isDecodingError(error)
        ? new InvalidResponseError(`Invalid event from ${stream}`, { cause: error })
        : error,
    );
  };
  return wrapped as unknown as StreamHandlers;
}

/** A failure a remote reported as text, such as a voice gateway's error message; the text is its detail. */
export class RemoteError extends Error {
  override readonly name = "RemoteError";
  get [REMOTE_ERROR](): true {
    return true;
  }
  static [Symbol.hasInstance](value: unknown): boolean {
    return isBranded(this, RemoteError, REMOTE_ERROR, value);
  }
}

/** A Retry-After value of delay seconds or an HTTP date, as milliseconds from now; null when absent or invalid. */
export function retryAfterMs(value: string | null): number | null {
  if (value === null) return null;
  const trimmed = value.trim();
  if (/^\d+$/.test(trimmed)) return Number(trimmed) * 1000;
  const date = Date.parse(trimmed);
  return Number.isNaN(date) ? null : Math.max(0, date - Date.now());
}

/** The wait that a Retry-After value asks for in whole seconds, rounded up and at least 1; null when absent or invalid. */
export function retryAfterSeconds(value: string | null): number | null {
  const ms = retryAfterMs(value);
  return ms === null ? null : Math.max(1, Math.ceil(ms / 1000));
}

/** A wait in the largest whole unit that does not shorten it, in locale: "30 seconds", "2 minutes", "1 hour". */
export function formatWait(seconds: number, locale: string): string {
  const [value, unit] =
    seconds < 60
      ? [seconds, "second"]
      : seconds < 3600
        ? [Math.ceil(seconds / 60), "minute"]
        : [Math.ceil(seconds / 3600), "hour"];
  return new Intl.NumberFormat(locale, { style: "unit", unit, unitDisplay: "long" }).format(value);
}

/** A generic cause, with optional technical detail. */
export function describeCause(cause: ErrorCause, detail: string | null): ErrorDescription {
  return { cause, statement: null, server: null, detail };
}

/** A host's own cause sentence, already translated, with optional technical detail. */
export function describeStatement(statement: string, detail: string | null): ErrorDescription {
  return { cause: "stated", statement, server: null, detail };
}

/**
 * Classifies error from its type, status, code, details, and Retry-After; never from its message. classify runs
 * first, for the host's own Error classes.
 */
export function describeError(error: unknown, classify: ErrorClassifier | null): ErrorDescription {
  const hosted = classify?.(error) ?? null;
  if (hosted !== null) return hosted;
  if (error instanceof CauseError) return describeStatement(error.message, null);
  const server = apiFailure(error);
  if (server !== null) return serverDescription(server);
  if (error instanceof NetworkRequestError) {
    if (error.cause instanceof DOMException && error.cause.name === "TimeoutError")
      return describeCause("timeout", null);
    return describeCause(navigator.onLine === false ? "offline" : "network", null);
  }
  if (error instanceof InvalidResponseError) return describeCause("invalidResponse", null);
  if (error instanceof RemoteError) return describeCause("remote", error.message);
  if (error instanceof DOMException) {
    const cause = domCause(error.name);
    if (cause !== null) return describeCause(cause, null);
  }
  return describeCause(
    "unexpected",
    error instanceof Error && error.message ? `${error.name}: ${error.message}` : null,
  );
}

/**
 * The sentence and details for description in messages' language: action, then the cause's sentence. codeCause
 * words a server error code first. A null description, or a "remote" one, adds no cause.
 */
export function errorMessage(
  action: string,
  description: ErrorDescription | null,
  messages: ErrorMessages,
  codeCause: CodeCause | null,
): ErrorMessage {
  if (description === null) return { text: action, details: null };
  const cause = causeText(description, messages, codeCause);
  const server = description.server;
  return {
    text: cause ? `${action} ${cause}` : action,
    details: server === null ? description.detail : serverDetails(server, messages),
  };
}

/** The fields every apisdkgen APIError and ResponseError share; see the file comment. */
export interface APIErrorFields extends Error {
  readonly status: number;
  /** The error model's code, or "UNKNOWN" for a body that is not the error model. */
  readonly code: string;
  readonly details?: Record<string, unknown> | undefined;
  /** The raw Retry-After header. */
  readonly retryAfter: string | null;
  readonly requestId: string | null;
}

/** Whether error is an apisdkgen APIError of any SDK, or a ResponseError, recognized by its fields. */
export function isAPIError(error: unknown): error is APIErrorFields {
  if (!(error instanceof Error)) return false;
  const e = error as Partial<Record<keyof APIErrorFields, unknown>>;
  const nullableString = (v: unknown) => v === null || typeof v === "string";
  return (
    typeof e.status === "number" &&
    typeof e.code === "string" &&
    "retryAfter" in error &&
    nullableString(e.retryAfter) &&
    "requestId" in error &&
    nullableString(e.requestId) &&
    (e.details === undefined || (typeof e.details === "object" && e.details !== null))
  );
}

function apiFailure(error: unknown): ServerFailure | null {
  if (!isAPIError(error)) return null;
  const code = error.code === NON_MODEL_CODE ? null : error.code;
  // A generated client copies the error model's message as is, so it is undefined when the server omits it.
  const text: unknown = error.message;
  const message = code !== null && typeof text === "string" && text.trim() && text !== code ? text : null;
  return {
    status: error.status,
    code,
    message,
    details: error.details ?? null,
    requestId: error.requestId,
    retryAfterSeconds: retryAfterSeconds(error.retryAfter),
  };
}

function serverDescription(server: ServerFailure): ErrorDescription {
  return { cause: httpCause(server.status, server.code), statement: null, server, detail: null };
}

// Go Mode's own server error codes whose cause differs from their status's, as the voice gateway's ErrorCode names them.
const CODE_CAUSES: Partial<Record<string, ErrorCause>> = {
  FORBIDDEN: "forbidden",
  RATE_LIMITED: "rateLimited",
  UNAUTHORIZED: "unauthorized",
  VOICE_BRIDGE_UNAVAILABLE: "unavailable",
};

// The error code decides first; an unknown code falls back to the status.
function httpCause(status: number, code: string | null): ErrorCause {
  const byCode = code === null ? undefined : CODE_CAUSES[code];
  if (byCode !== undefined) return byCode;
  if (status === 401) return "unauthorized";
  if (status === 403) return "forbidden";
  if (status === 404 || status === 410) return "notFound";
  if (status === 408 || status === 504) return "timeout";
  if (status === 409 || status === 412) return "conflict";
  if (status === 413) return "tooLarge";
  if (status === 429) return "rateLimited";
  if (status === 502 || status === 503) return "unavailable";
  return status >= 500 ? "server" : "rejected";
}

// Media, speech, storage, and fetch APIs report their failures as DOMException names.
function domCause(name: string): ErrorCause | null {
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
    // A generated client aborts a call with a TimeoutError after its deadline.
    case "TimeoutError":
      return "timeout";
    case "NetworkError":
      return "network";
    default:
      return null;
  }
}

function causeText(d: ErrorDescription, messages: ErrorMessages, codeCause: CodeCause | null): string {
  const server = d.server;
  if (server !== null && server.code !== null && codeCause !== null) {
    const worded = codeCause({ ...server, code: server.code });
    if (worded !== null) return worded;
  }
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
    case "offline":
      return messages.errorOffline;
    case "permission":
      return messages.errorPermission;
    case "rateLimited": {
      const seconds = server?.retryAfterSeconds ?? null;
      return seconds === null
        ? messages.errorRateLimited
        : messages.errorRateLimitedFor.replace("{wait}", formatWait(seconds, messages.errorLocale));
    }
    case "rejected":
      return messages.errorRejected;
    case "remote":
      return "";
    case "server":
      return messages.errorServer;
    case "stated":
      return d.statement;
    case "storage":
      return messages.errorStorage;
    case "timeout":
      return messages.errorTimeout;
    case "tooLarge":
      return messages.errorTooLarge;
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

// The code and the server's message, or the status without the error model, then the request ID.
function serverDetails(server: ServerFailure, messages: ErrorMessages): string {
  const head =
    server.code === null
      ? `HTTP ${server.status}`
      : server.message === null
        ? server.code
        : `${server.code}: ${server.message}`;
  return server.requestId === null ? head : `${head}\n${messages.errorRequestId.replace("{id}", server.requestId)}`;
}
