// Code generated from web/src by scripts/build_frontend.mjs. DO NOT EDIT.

// web/src/Errors.ts
var CAUSE_ERROR = Symbol.for("gomode.CauseError");
var NETWORK_REQUEST_ERROR = Symbol.for("gomode.NetworkRequestError");
var INVALID_RESPONSE_ERROR = Symbol.for("gomode.InvalidResponseError");
var REMOTE_ERROR = Symbol.for("gomode.RemoteError");
function isBranded(cls, branded, brand, value) {
	if (cls !== branded) return Function.prototype[Symbol.hasInstance].call(cls, value);
	return typeof value === "object" && value !== null && brand in value;
}
/** A failure whose message is its cause already worded for users, such as "The camera is not ready.". */
var CauseError = class CauseError extends Error {
	name = "CauseError";
	get [CAUSE_ERROR]() {
		return true;
	}
	static [Symbol.hasInstance](value) {
		return isBranded(this, CauseError, CAUSE_ERROR, value);
	}
};
/**
* A request that did not reach the server, or a response body that the connection lost; cause holds fetch's
* TypeError, or the DOMException of a TimeoutError deadline.
*/
var NetworkRequestError = class NetworkRequestError extends Error {
	name = "NetworkRequestError";
	get [NETWORK_REQUEST_ERROR]() {
		return true;
	}
	static [Symbol.hasInstance](value) {
		return isBranded(this, NetworkRequestError, NETWORK_REQUEST_ERROR, value);
	}
};
function networkError(error) {
	return error instanceof TypeError || error instanceof DOMException && error.name === "TimeoutError" ? new NetworkRequestError(error.message, { cause: error }) : error;
}
/**
* fetch that rejects with a NetworkRequestError when the connection fails, so that describeError tells it apart
* from a TypeError that code throws. The response's body rejects the same way when the connection drops or the
* deadline passes while it streams, whichever of getReader, json, text, arrayBuffer, or blob reads it. An abort
* rejects with its reason unchanged.
*/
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
	const body = new ReadableStream({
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
	}, { highWaterMark: 0 });
	return new Response(body, {
		status: response.status,
		statusText: response.statusText,
		headers: response.headers
	});
}
var NON_MODEL_CODE = "UNKNOWN";
/**
* An HTTP error answer of a route outside a generated client, with the fields of an apisdkgen APIError so that
* describeError and isAPIError read it alike.
*/
var ResponseError = class extends Error {
	status;
	code;
	details;
	retryAfter;
	requestId;
	name = "ResponseError";
	constructor(status, code, details, retryAfter, requestId) {
		super(code);
		this.status = status;
		this.code = code;
		this.details = details;
		this.retryAfter = retryAfter;
		this.requestId = requestId;
	}
};
/**
* The error that response, an HTTP error answer, reports: its error model's code, message, and details, its
* Retry-After, and its X-Request-ID. A body that is not the error model, such as a proxy's page, gets the code
* "UNKNOWN" as a generated client does, and its text is dropped: it may hold credentials or markup. A failure to
* read the body, such as a NetworkRequestError from fetchServer or an abort, rejects as itself.
*/
async function responseError(response) {
	const text = await response.text();
	const retryAfter = response.headers.get("Retry-After");
	const requestId = response.headers.get("X-Request-ID");
	let body = null;
	try {
		body = JSON.parse(text);
	} catch {}
	const model = typeof body === "object" && body !== null ? body : null;
	const error = typeof model?.["error"] === "object" && model["error"] !== null ? model["error"] : null;
	if (typeof error?.["code"] !== "string") return new ResponseError(response.status, NON_MODEL_CODE, void 0, retryAfter, requestId);
	const details = model?.["details"];
	const e = new ResponseError(response.status, error["code"], typeof details === "object" && details !== null ? details : void 0, retryAfter, requestId);
	if (typeof error["message"] === "string") e.message = error["message"];
	return e;
}
/** A server answer that does not match its contract. */
var InvalidResponseError = class InvalidResponseError extends Error {
	name = "InvalidResponseError";
	get [INVALID_RESPONSE_ERROR]() {
		return true;
	}
	static [Symbol.hasInstance](value) {
		return isBranded(this, InvalidResponseError, INVALID_RESPONSE_ERROR, value);
	}
};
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
function validatedClient(create, fetchFn) {
	return validatedScope(create(fetchFn), create, fetchFn);
}
function validatedScope(scope, open, fetchFn) {
	return new Proxy(scope, { get(target, key, receiver) {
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
			const result = method.apply(client, args.map((arg) => isStreamHandlers(arg) ? validatedHandlers(arg, name) : arg));
			if (result instanceof Promise) return result.catch((error) => {
				if (answered && isDecodingError(error)) throw new InvalidResponseError(`Invalid answer to ${name}`, { cause: error });
				throw error;
			});
			if (isPlainObject(result)) return validatedScope(result, (f) => Reflect.get(open(f), key)(...args), fetchFn);
			return result;
		};
	} });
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
		handlers.onError(!own && isDecodingError(error) ? new InvalidResponseError(`Invalid event from ${stream}`, { cause: error }) : error);
	};
	return wrapped;
}
/** A failure a remote reported as text, such as a voice gateway's error message; the text is its detail. */
var RemoteError = class RemoteError extends Error {
	name = "RemoteError";
	get [REMOTE_ERROR]() {
		return true;
	}
	static [Symbol.hasInstance](value) {
		return isBranded(this, RemoteError, REMOTE_ERROR, value);
	}
};
/** A Retry-After value of delay seconds or an HTTP date, as milliseconds from now; null when absent or invalid. */
function retryAfterMs(value) {
	if (value === null) return null;
	const trimmed = value.trim();
	if (/^\d+$/.test(trimmed)) return Number(trimmed) * 1e3;
	const date = Date.parse(trimmed);
	return Number.isNaN(date) ? null : Math.max(0, date - Date.now());
}
/** The wait that a Retry-After value asks for in whole seconds, rounded up and at least 1; null when absent or invalid. */
function retryAfterSeconds(value) {
	const ms = retryAfterMs(value);
	return ms === null ? null : Math.max(1, Math.ceil(ms / 1e3));
}
/** A wait in the largest whole unit that does not shorten it, in locale: "30 seconds", "2 minutes", "1 hour". */
function formatWait(seconds, locale) {
	const [value, unit] = seconds < 60 ? [seconds, "second"] : seconds < 3600 ? [Math.ceil(seconds / 60), "minute"] : [Math.ceil(seconds / 3600), "hour"];
	return new Intl.NumberFormat(locale, {
		style: "unit",
		unit,
		unitDisplay: "long"
	}).format(value);
}
/** A generic cause, with optional technical detail. */
function describeCause(cause, detail) {
	return {
		cause,
		statement: null,
		server: null,
		detail
	};
}
/** A host's own cause sentence, already translated, with optional technical detail. */
function describeStatement(statement, detail) {
	return {
		cause: "stated",
		statement,
		server: null,
		detail
	};
}
/**
* Classifies error from its type, status, code, details, and Retry-After; never from its message. classify runs
* first, for the host's own Error classes.
*/
function describeError(error, classify) {
	const hosted = classify?.(error) ?? null;
	if (hosted !== null) return hosted;
	if (error instanceof CauseError) return describeStatement(error.message, null);
	const server = apiFailure(error);
	if (server !== null) return serverDescription(server);
	if (error instanceof NetworkRequestError) {
		if (error.cause instanceof DOMException && error.cause.name === "TimeoutError") return describeCause("timeout", null);
		return describeCause(navigator.onLine === false ? "offline" : "network", null);
	}
	if (error instanceof InvalidResponseError) return describeCause("invalidResponse", null);
	if (error instanceof RemoteError) return describeCause("remote", error.message);
	if (error instanceof DOMException) {
		const cause = domCause(error.name);
		if (cause !== null) return describeCause(cause, null);
	}
	return describeCause("unexpected", error instanceof Error && error.message ? `${error.name}: ${error.message}` : null);
}
/**
* The sentence and details for description in messages' language: action, then the cause's sentence. codeCause
* words a server error code first. A null description, or a "remote" one, adds no cause.
*/
function errorMessage(action, description, messages, codeCause) {
	if (description === null) return {
		text: action,
		details: null
	};
	const cause = causeText(description, messages, codeCause);
	const server = description.server;
	return {
		text: cause ? `${action} ${cause}` : action,
		details: server === null ? description.detail : serverDetails(server, messages)
	};
}
/** Whether error is an apisdkgen APIError of any SDK, or a ResponseError, recognized by its fields. */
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
	return {
		cause: httpCause(server.status, server.code),
		statement: null,
		server,
		detail: null
	};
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
		case "SecurityError": return "permission";
		case "InvalidStateError":
		case "NotFoundError":
		case "NotReadableError":
		case "OverconstrainedError": return "device";
		case "NotSupportedError": return "unsupported";
		case "QuotaExceededError": return "storage";
		case "TimeoutError": return "timeout";
		case "NetworkError": return "network";
		default: return null;
	}
}
function causeText(d, messages, codeCause) {
	const server = d.server;
	if (server !== null && server.code !== null && codeCause !== null) {
		const worded = codeCause({
			...server,
			code: server.code
		});
		if (worded !== null) return worded;
	}
	switch (d.cause) {
		case "conflict": return messages.errorConflict;
		case "device": return messages.errorDevice;
		case "forbidden": return messages.errorForbidden;
		case "invalidResponse": return messages.errorInvalidResponse;
		case "network": return messages.errorNetwork;
		case "notFound": return messages.errorNotFound;
		case "offline": return messages.errorOffline;
		case "permission": return messages.errorPermission;
		case "rateLimited": {
			const seconds = server?.retryAfterSeconds ?? null;
			return seconds === null ? messages.errorRateLimited : messages.errorRateLimitedFor.replace("{wait}", formatWait(seconds, messages.errorLocale));
		}
		case "rejected": return messages.errorRejected;
		case "remote": return "";
		case "server": return messages.errorServer;
		case "stated": return d.statement;
		case "storage": return messages.errorStorage;
		case "timeout": return messages.errorTimeout;
		case "tooLarge": return messages.errorTooLarge;
		case "unauthorized": return messages.errorUnauthorized;
		case "unavailable": return messages.errorUnavailable;
		case "unexpected": return messages.errorUnexpected;
		case "unsupported": return messages.errorUnsupported;
	}
}
function serverDetails(server, messages) {
	const head = server.code === null ? `HTTP ${server.status}` : server.message === null ? server.code : `${server.code}: ${server.message}`;
	return server.requestId === null ? head : `${head}\n${messages.errorRequestId.replace("{id}", server.requestId)}`;
}
export { CauseError, InvalidResponseError, NetworkRequestError, RemoteError, ResponseError, describeCause, describeError, describeStatement, errorMessage, fetchServer, formatWait, isAPIError, responseError, retryAfterMs, retryAfterSeconds, validatedClient };
