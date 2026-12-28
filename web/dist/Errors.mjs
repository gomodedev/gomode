// Code generated from web/src by scripts/build_frontend.mjs. DO NOT EDIT.

// web/src/Errors.ts
var CAUSE_ERROR = /* @__PURE__ */ Symbol.for("gomode.CauseError");
var NETWORK_REQUEST_ERROR = /* @__PURE__ */ Symbol.for("gomode.NetworkRequestError");
var INVALID_RESPONSE_ERROR = /* @__PURE__ */ Symbol.for("gomode.InvalidResponseError");
var REMOTE_ERROR = /* @__PURE__ */ Symbol.for("gomode.RemoteError");
function isBranded(cls, branded, brand, value) {
  if (cls !== branded) return Function.prototype[Symbol.hasInstance].call(cls, value);
  return typeof value === "object" && value !== null && brand in value;
}
var CauseError = class _CauseError extends Error {
  name = "CauseError";
  get [CAUSE_ERROR]() {
    return true;
  }
  static [Symbol.hasInstance](value) {
    return isBranded(this, _CauseError, CAUSE_ERROR, value);
  }
};
var NetworkRequestError = class _NetworkRequestError extends Error {
  name = "NetworkRequestError";
  get [NETWORK_REQUEST_ERROR]() {
    return true;
  }
  static [Symbol.hasInstance](value) {
    return isBranded(this, _NetworkRequestError, NETWORK_REQUEST_ERROR, value);
  }
};
function networkError(error) {
  const lost = error instanceof TypeError || error instanceof DOMException && error.name === "TimeoutError";
  return lost ? new NetworkRequestError(error.message, { cause: error }) : error;
}
async function fetchServer(input, init) {
  let response;
  try {
    response = await fetch(input, init);
  } catch (error) {
    throw networkError(error);
  }
  const source = response.body;
  if (source == null) return response;
  const reader = source.getReader();
  const body = new ReadableStream(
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
      cancel: (reason) => reader.cancel(reason)
    },
    { highWaterMark: 0 }
  );
  return new Response(body, { status: response.status, statusText: response.statusText, headers: response.headers });
}
var NON_MODEL_CODE = "UNKNOWN";
var ResponseError = class extends Error {
  constructor(status, code, details, retryAfter, requestId) {
    super(code);
    this.status = status;
    this.code = code;
    this.details = details;
    this.retryAfter = retryAfter;
    this.requestId = requestId;
  }
  status;
  code;
  details;
  retryAfter;
  requestId;
  name = "ResponseError";
};
async function responseError(response) {
  const text = await response.text();
  const retryAfter = response.headers.get("Retry-After");
  const requestId = response.headers.get("X-Request-ID");
  let body = null;
  try {
    body = JSON.parse(text);
  } catch {
  }
  const model = typeof body === "object" && body !== null ? body : null;
  const error = typeof model?.["error"] === "object" && model["error"] !== null ? model["error"] : null;
  if (typeof error?.["code"] !== "string")
    return new ResponseError(response.status, NON_MODEL_CODE, void 0, retryAfter, requestId);
  const details = model?.["details"];
  const e = new ResponseError(
    response.status,
    error["code"],
    typeof details === "object" && details !== null ? details : void 0,
    retryAfter,
    requestId
  );
  if (typeof error["message"] === "string") e.message = error["message"];
  return e;
}
var InvalidResponseError = class _InvalidResponseError extends Error {
  name = "InvalidResponseError";
  get [INVALID_RESPONSE_ERROR]() {
    return true;
  }
  static [Symbol.hasInstance](value) {
    return isBranded(this, _InvalidResponseError, INVALID_RESPONSE_ERROR, value);
  }
};
function validatedClient(create, fetchFn) {
  return validatedScope(create(fetchFn), create, fetchFn);
}
function validatedScope(scope, open, fetchFn) {
  return new Proxy(scope, {
    get(target, key, receiver) {
      const value = Reflect.get(target, key, receiver);
      if (typeof value !== "function") return value;
      return (...args) => {
        let answered = false;
        const client = open(async (url, init) => {
          const response = await fetchFn(url, init);
          answered ||= response.ok;
          return response;
        });
        const method = Reflect.get(client, key);
        const name = String(key);
        const result = method.apply(
          client,
          args.map((arg) => isStreamHandlers(arg) ? validatedHandlers(arg, name) : arg)
        );
        if (result instanceof Promise)
          return result.catch((error) => {
            if (answered && isDecodingError(error))
              throw new InvalidResponseError(`Invalid answer to ${name}`, { cause: error });
            throw error;
          });
        if (isPlainObject(result))
          return validatedScope(
            result,
            (f) => Reflect.get(open(f), key)(...args),
            fetchFn
          );
        return result;
      };
    }
  });
}
function isDecodingError(error) {
  return error instanceof TypeError || error instanceof SyntaxError;
}
function isPlainObject(value) {
  return typeof value === "object" && value !== null && Object.getPrototypeOf(value) === Object.prototype;
}
function isStreamHandlers(value) {
  return isPlainObject(value) && typeof value.onError === "function";
}
function validatedHandlers(handlers, stream) {
  let thrown = null;
  const wrapped = {};
  for (const [key, value] of Object.entries(handlers)) {
    if (typeof value !== "function") {
      wrapped[key] = value;
      continue;
    }
    const handler = value;
    wrapped[key] = (...a) => {
      try {
        return handler.apply(handlers, a);
      } catch (error) {
        thrown = { error };
        throw error;
      }
    };
  }
  wrapped["onError"] = (error) => {
    const own = thrown !== null && thrown.error === error;
    thrown = null;
    handlers.onError(
      !own && isDecodingError(error) ? new InvalidResponseError(`Invalid event from ${stream}`, { cause: error }) : error
    );
  };
  return wrapped;
}
var RemoteError = class _RemoteError extends Error {
  name = "RemoteError";
  get [REMOTE_ERROR]() {
    return true;
  }
  static [Symbol.hasInstance](value) {
    return isBranded(this, _RemoteError, REMOTE_ERROR, value);
  }
};
function retryAfterMs(value) {
  if (value === null) return null;
  const trimmed = value.trim();
  if (/^\d+$/.test(trimmed)) return Number(trimmed) * 1e3;
  const date = Date.parse(trimmed);
  return Number.isNaN(date) ? null : Math.max(0, date - Date.now());
}
function retryAfterSeconds(value) {
  const ms = retryAfterMs(value);
  return ms === null ? null : Math.max(1, Math.ceil(ms / 1e3));
}
function formatWait(seconds, locale) {
  const [value, unit] = seconds < 60 ? [seconds, "second"] : seconds < 3600 ? [Math.ceil(seconds / 60), "minute"] : [Math.ceil(seconds / 3600), "hour"];
  return new Intl.NumberFormat(locale, { style: "unit", unit, unitDisplay: "long" }).format(value);
}
function describeCause(cause, detail) {
  return { cause, statement: null, server: null, detail };
}
function describeStatement(statement, detail) {
  return { cause: "stated", statement, server: null, detail };
}
function describeError(error, classify) {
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
    error instanceof Error && error.message ? `${error.name}: ${error.message}` : null
  );
}
function errorMessage(action, description, messages, codeCause) {
  if (description === null) return { text: action, details: null };
  const cause = causeText(description, messages, codeCause);
  const server = description.server;
  return {
    text: cause ? `${action} ${cause}` : action,
    details: server === null ? description.detail : serverDetails(server, messages)
  };
}
function isAPIError(error) {
  if (!(error instanceof Error)) return false;
  const e = error;
  const nullableString = (v) => v === null || typeof v === "string";
  return typeof e.status === "number" && typeof e.code === "string" && "retryAfter" in error && nullableString(e.retryAfter) && "requestId" in error && nullableString(e.requestId) && (e.details === void 0 || typeof e.details === "object" && e.details !== null);
}
function apiFailure(error) {
  if (!isAPIError(error)) return null;
  const code = error.code === NON_MODEL_CODE ? null : error.code;
  const text = error.message;
  const message = code !== null && typeof text === "string" && text.trim() && text !== code ? text : null;
  return {
    status: error.status,
    code,
    message,
    details: error.details ?? null,
    requestId: error.requestId,
    retryAfterSeconds: retryAfterSeconds(error.retryAfter)
  };
}
function serverDescription(server) {
  return { cause: httpCause(server.status, server.code), statement: null, server, detail: null };
}
var CODE_CAUSES = {
  FORBIDDEN: "forbidden",
  RATE_LIMITED: "rateLimited",
  UNAUTHORIZED: "unauthorized",
  VOICE_BRIDGE_UNAVAILABLE: "unavailable"
};
function httpCause(status, code) {
  const byCode = code === null ? void 0 : CODE_CAUSES[code];
  if (byCode !== void 0) return byCode;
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
function domCause(name) {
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
function causeText(d, messages, codeCause) {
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
      return seconds === null ? messages.errorRateLimited : messages.errorRateLimitedFor.replace("{wait}", formatWait(seconds, messages.errorLocale));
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
function serverDetails(server, messages) {
  const head = server.code === null ? `HTTP ${server.status}` : server.message === null ? server.code : `${server.code}: ${server.message}`;
  return server.requestId === null ? head : `${head}
${messages.errorRequestId.replace("{id}", server.requestId)}`;
}
export {
  CauseError,
  InvalidResponseError,
  NetworkRequestError,
  RemoteError,
  ResponseError,
  describeCause,
  describeError,
  describeStatement,
  errorMessage,
  fetchServer,
  formatWait,
  isAPIError,
  responseError,
  retryAfterMs,
  retryAfterSeconds,
  validatedClient
};
