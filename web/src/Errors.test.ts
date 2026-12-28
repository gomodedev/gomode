// Tests failure classification per family, host wording, technical details, Retry-After waits, and the catalogs.

import { afterEach, beforeEach, describe, it } from "node:test";
import { expect, vi } from "../tests/expect";
import { APIError, createApiClient } from "../../sdk/voicegateway/ts/v3/api.gen";
import { defaultErrorMessages } from "./ErrorMessages";
import {
  CauseError,
  describeCause,
  describeError,
  describeStatement,
  errorMessage,
  fetchServer,
  formatWait,
  InvalidResponseError,
  NetworkRequestError,
  RemoteError,
  ResponseError,
  responseError,
  retryAfterMs,
  retryAfterSeconds,
  validatedClient,
  type CodeCause,
  type ErrorCause,
  type ErrorClassifier,
  type FetchFn,
} from "./Errors";
import type * as ErrorsModule from "./Errors";
import { errorMessages as de } from "./errorMessages/de";
import { errorMessages as es } from "./errorMessages/es";
import { errorMessages as fr } from "./errorMessages/fr";

// A host SDK's generated APIError: the same fields as Go Mode's, but another class.
class HostAPIError extends Error {
  constructor(
    public status: number,
    public code: string,
    public details: Record<string, unknown> | undefined,
    public retryAfter: string | null,
    public requestId: string | null,
  ) {
    super(code);
  }
}

function apiError(status: number, code: string, message: string, requestId: string | null): HostAPIError {
  const e = new HostAPIError(status, code, undefined, null, requestId);
  e.message = message;
  return e;
}

// An HTTP error answer whose body is not the error model.
const answered = (status: number, retryAfter: string | null) =>
  new ResponseError(status, "UNKNOWN", undefined, retryAfter, null);
const cause = (error: unknown) => describeError(error, null).cause;
const english = (error: unknown, codeCause: CodeCause | null) =>
  errorMessage("Could not load.", describeError(error, null), defaultErrorMessages, codeCause);

function withOnline(value: boolean, run: () => void): void {
  const own = Object.getOwnPropertyDescriptor(globalThis.navigator, "onLine");
  Object.defineProperty(globalThis.navigator, "onLine", { configurable: true, value });
  try {
    run();
  } finally {
    if (own) Object.defineProperty(globalThis.navigator, "onLine", own);
    else delete (globalThis.navigator as { onLine?: boolean }).onLine;
  }
}

describe("describeError", () => {
  it("classifies every generic cause", () => {
    const cases: [unknown, ErrorCause][] = [
      [answered(400, null), "rejected"],
      [answered(401, null), "unauthorized"],
      [answered(403, null), "forbidden"],
      [answered(404, null), "notFound"],
      [answered(408, null), "timeout"],
      [answered(409, null), "conflict"],
      [answered(413, null), "tooLarge"],
      [answered(429, null), "rateLimited"],
      [answered(500, null), "server"],
      [answered(503, null), "unavailable"],
      [answered(504, null), "timeout"],
      [new NetworkRequestError("Request", { cause: new TypeError("Failed to fetch") }), "network"],
      [new NetworkRequestError("Request", { cause: new DOMException("late", "TimeoutError") }), "timeout"],
      [new DOMException("signal timed out", "TimeoutError"), "timeout"],
      [new DOMException("denied", "NotAllowedError"), "permission"],
      [new DOMException("busy", "NotReadableError"), "device"],
      [new DOMException("full", "QuotaExceededError"), "storage"],
      [new DOMException("no", "NotSupportedError"), "unsupported"],
      [new InvalidResponseError("Missing field id"), "invalidResponse"],
      [new RemoteError("raw"), "remote"],
      [new Error("boom"), "unexpected"],
    ];
    for (const [error, expected] of cases) expect(cause(error)).toBe(expected);
    withOnline(false, () =>
      expect(cause(new NetworkRequestError("Request", { cause: new TypeError("Failed to fetch") }))).toBe("offline"),
    );
  });

  it("recognizes any apisdkgen APIError by its fields, and reads Go Mode's gateway codes", () => {
    const busy = new APIError(400, "VOICE_BRIDGE_UNAVAILABLE", undefined, null, "r1");
    busy.message = "The voice bridge is restarting.";
    expect(english(busy, null)).toEqual({
      text: "Could not load. The service is unavailable. Try again later.",
      details: "VOICE_BRIDGE_UNAVAILABLE: The voice bridge is restarting.\nRequest ID: r1",
    });
    expect(describeError(new HostAPIError(404, "NOT_FOUND", { id: "a" }, null, null), null)).toEqual({
      cause: "notFound",
      statement: null,
      server: {
        status: 404,
        code: "NOT_FOUND",
        message: null,
        details: { id: "a" },
        requestId: null,
        retryAfterSeconds: null,
      },
      detail: null,
    });
  });

  it("reads a body that is not the error model by its status and drops the body", () => {
    expect(english(apiError(502, "UNKNOWN", "<html>Bad gateway</html>", "r2"), null)).toEqual({
      text: "Could not load. The service is unavailable. Try again later.",
      details: "HTTP 502\nRequest ID: r2",
    });
    expect(english(apiError(422, "UNKNOWN", "nope", null), null)).toEqual({
      text: "Could not load. The server refused the request.",
      details: "HTTP 422",
    });
  });

  it("puts an unexpected error's message in the details, never in the sentence", () => {
    expect(english(new TypeError("x is undefined"), null)).toEqual({
      text: "Could not load. An unexpected error occurred.",
      details: "TypeError: x is undefined",
    });
    expect(english(new DOMException("aborted", "AbortError"), null).details).toBe("AbortError: aborted");
    expect(english("thrown string", null)).toEqual({
      text: "Could not load. An unexpected error occurred.",
      details: null,
    });
  });

  it("keeps a remote's own text as its details and adds no cause", () => {
    expect(english(new RemoteError("LLM provider rejected the API key"), null)).toEqual({
      text: "Could not load.",
      details: "LLM provider rejected the API key",
    });
  });

  it("reads a CauseError's message as its cause", () => {
    expect(english(new CauseError("The camera is not ready."), null)).toEqual({
      text: "Could not load. The camera is not ready.",
      details: null,
    });
  });

  it("lets a host classify its own errors first", () => {
    class ModelError extends Error {}
    const classify: ErrorClassifier = (error) =>
      error instanceof ModelError
        ? describeStatement("The file is damaged.", error.message)
        : error instanceof TypeError
          ? describeCause("network", null)
          : null;
    const word = (error: unknown) =>
      errorMessage("Could not open.", describeError(error, classify), defaultErrorMessages, null);
    expect(word(new ModelError("Invalid ZIP directory"))).toEqual({
      text: "Could not open. The file is damaged.",
      details: "Invalid ZIP directory",
    });
    expect(word(new TypeError("Failed to fetch")).text).toBe("Could not open. Check your connection.");
    expect(word(new HostAPIError(403, "FORBIDDEN", undefined, null, null)).text).toBe(
      "Could not open. Your account is not allowed to do this.",
    );
  });
});

describe("errorMessage", () => {
  const codeCause: CodeCause = (failure) => {
    const maxBytes = failure.details?.["maxBytes"];
    if (failure.code === "PAYLOAD_TOO_LARGE" && typeof maxBytes === "number")
      return `The request is larger than the server's ${maxBytes} byte limit.`;
    return failure.code === "TASK_BUSY" ? "Another action is still running." : null;
  };

  it("words a host's code, then falls back to the status's generic cause", () => {
    expect(english(apiError(409, "TASK_BUSY", "sync running", "r3"), codeCause)).toEqual({
      text: "Could not load. Another action is still running.",
      details: "TASK_BUSY: sync running\nRequest ID: r3",
    });
    expect(english(apiError(409, "NEW_CODE", "NEW_CODE", null), codeCause)).toEqual({
      text: "Could not load. It changed in the meantime. Reload and try again.",
      details: "NEW_CODE",
    });
  });

  it("lets a host word a code from its details", () => {
    expect(english(new HostAPIError(413, "PAYLOAD_TOO_LARGE", { maxBytes: 1024 }, null, null), codeCause).text).toBe(
      "Could not load. The request is larger than the server's 1024 byte limit.",
    );
    expect(english(new HostAPIError(413, "PAYLOAD_TOO_LARGE", undefined, null, null), codeCause).text).toBe(
      "Could not load. The request is too large for the server.",
    );
  });

  it("never asks the host to word a body that is not the error model", () => {
    const asked: string[] = [];
    english(apiError(500, "UNKNOWN", "oops", null), (failure) => {
      asked.push(failure.code);
      return null;
    });
    expect(asked).toEqual([]);
  });

  it("words the cause in the catalog's language", () => {
    expect(
      errorMessage(
        "Impossible de charger.",
        describeError(new HostAPIError(404, "X", undefined, null, null), null),
        fr,
        null,
      ),
    ).toEqual({
      text: "Impossible de charger. Le serveur ne l’a pas trouvé.",
      details: "X",
    });
    expect(errorMessage("Could not load.", null, defaultErrorMessages, null)).toEqual({
      text: "Could not load.",
      details: null,
    });
  });

  describe("rate limit", () => {
    beforeEach(() => vi.setSystemTime(Date.parse("2026-01-01T00:00:00Z")));
    afterEach(() => vi.useRealTimers());

    it("states the wait that Retry-After asks for, in delay seconds or as an HTTP date", () => {
      const limited = (retryAfter: string | null) => new HostAPIError(429, "UNKNOWN", undefined, retryAfter, null);
      expect(english(limited("30"), null).text).toBe("Could not load. Too many requests. Try again in 30 seconds.");
      expect(english(limited("90"), null).text).toBe("Could not load. Too many requests. Try again in 2 minutes.");
      expect(english(limited("Thu, 01 Jan 2026 01:00:00 GMT"), null).text).toBe(
        "Could not load. Too many requests. Try again in 1 hour.",
      );
      expect(english(answered(429, "7"), null).text).toBe("Could not load. Too many requests. Try again in 7 seconds.");
    });

    it("asks to try later without a valid header", () => {
      expect(english(new HostAPIError(429, "UNKNOWN", undefined, null, null), null).text).toBe(
        "Could not load. Too many requests. Try again later.",
      );
      expect(english(new HostAPIError(429, "UNKNOWN", undefined, "soon", null), null).text).toBe(
        "Could not load. Too many requests. Try again later.",
      );
    });

    it("waits at least one second, rounding up", () => {
      vi.setSystemTime(Date.parse("2026-01-01T00:00:00.500Z"));
      const ago = describeError(answered(429, "Wed, 31 Dec 2025 23:59:00 GMT"), null);
      expect(ago.server?.retryAfterSeconds).toBe(1);
      const soon = describeError(answered(429, "Thu, 01 Jan 2026 00:00:02 GMT"), null);
      expect(soon.server?.retryAfterSeconds).toBe(2);
    });

    it("words the wait in the catalog's language", () => {
      // Intl separates the number and the unit with a no-break space in French.
      expect(
        errorMessage(
          "Impossible.",
          describeError(new HostAPIError(429, "RATE_LIMITED", undefined, "30", null), null),
          fr,
          null,
        ).text,
      ).toBe("Impossible. Trop de requêtes. Réessayez dans 30\u00a0secondes.");
    });
  });
});

describe("fetchServer", () => {
  afterEach(() => vi.unstubAllGlobals());

  const failing = () => fetchServer("/api", undefined).catch((e: unknown) => e);

  it("rejects with a network error when the request cannot reach the server", async () => {
    vi.stubGlobal("fetch", () => Promise.reject(new TypeError("Failed to fetch")));
    const lost = await failing();
    expect(lost).toBeInstanceOf(NetworkRequestError);
    expect(english(lost, null).text).toBe("Could not load. Check your connection.");
    withOnline(false, () => expect(english(lost, null).text).toBe("Could not load. The browser is offline."));
  });

  it("reads a deadline as a timeout and passes an abort through", async () => {
    vi.stubGlobal("fetch", () => Promise.reject(new DOMException("signal timed out", "TimeoutError")));
    expect(cause(await failing())).toBe("timeout");
    const abort = new DOMException("aborted", "AbortError");
    vi.stubGlobal("fetch", () => Promise.reject(abort));
    expect(await failing()).toBe(abort);
  });

  it("rejects with a network error when the connection drops while the body streams", async () => {
    const dropping = () =>
      new Response(
        new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(new TextEncoder().encode("partial"));
          },
          pull(controller) {
            controller.error(new TypeError("network error"));
          },
        }),
        { status: 200, headers: { "Content-Type": "text/plain" } },
      );
    vi.stubGlobal("fetch", () => Promise.resolve(dropping()));
    const text = await (await fetchServer("/api", undefined)).text().catch((e: unknown) => e);
    expect(text).toBeInstanceOf(NetworkRequestError);
    const reader = (await fetchServer("/api", undefined)).body!.getReader();
    expect(new TextDecoder().decode((await reader.read()).value)).toBe("partial");
    expect(await reader.read().catch((e: unknown) => e)).toBeInstanceOf(NetworkRequestError);
  });

  it("keeps a complete answer's status, headers, and body", async () => {
    vi.stubGlobal("fetch", () =>
      Promise.resolve(Response.json({ ok: true }, { status: 201, headers: { "X-Request-ID": "r1" } })),
    );
    const response = await fetchServer("/api", undefined);
    expect([response.status, response.headers.get("X-Request-ID")]).toEqual([201, "r1"]);
    expect(await response.json()).toEqual({ ok: true });
  });

  it("passes through responses without a body stream", async () => {
    const stub = { ok: true, status: 200, json: async () => ({ ok: true }) } as unknown as Response;
    vi.stubGlobal("fetch", () => Promise.resolve(stub));
    expect(await fetchServer("/api", undefined)).toBe(stub);
  });
});

describe("error classes", () => {
  it("recognize the instances of another copy of the module, and a subclass only its own", async () => {
    // web/dist's compiled copy, which a Node realm can load beside the source.
    const copy = (await import(new URL("../dist/Errors.mjs", import.meta.url).href)) as typeof ErrorsModule;
    expect(copy.CauseError).not.toBe(CauseError);
    const pairs: [new (message: string) => Error, new (message: string) => Error][] = [
      [CauseError, copy.CauseError],
      [NetworkRequestError, copy.NetworkRequestError],
      [InvalidResponseError, copy.InvalidResponseError],
      [RemoteError, copy.RemoteError],
    ];
    for (const [source, compiled] of pairs) {
      expect(new compiled("x")).toBeInstanceOf(source);
      expect(new source("x")).toBeInstanceOf(compiled);
    }
    expect(cause(new copy.InvalidResponseError("x"))).toBe("invalidResponse");
    expect(new RemoteError("x") instanceof CauseError).toBe(false);
    class HostCause extends CauseError {}
    expect(new HostCause("x")).toBeInstanceOf(CauseError);
    expect(new CauseError("x") instanceof HostCause).toBe(false);
    expect(new copy.CauseError("x") instanceof HostCause).toBe(false);
  });
});

describe("validatedClient", () => {
  const client = (answer: () => Promise<Response>) => validatedClient(createApiClient, () => answer());

  it("reads a successful answer that fails the generated validation or is not JSON as an invalid response", async () => {
    for (const body of ['{"choices":[{"id":"a"}],"defaults":[]}', "<html>"]) {
      const failure = await client(async () => new Response(body))
        .voiceChoices()
        .catch((e: unknown) => e);
      expect(failure).toBeInstanceOf(InvalidResponseError);
      expect(cause(failure)).toBe("invalidResponse");
    }
  });

  it("keeps a failure before any successful answer as it is", async () => {
    const refused = await client(async () => Response.json({ error: { code: "FORBIDDEN" } }, { status: 403 }))
      .voiceChoices()
      .catch((e: unknown) => e);
    expect(cause(refused)).toBe("forbidden");
    const bug = new TypeError("x is not a function");
    expect(
      await client(() => Promise.reject(bug))
        .voiceChoices()
        .catch((e: unknown) => e),
    ).toBe(bug);
  });

  it("returns a valid answer", async () => {
    const choices = { choices: [{ id: "a", label: "A", transports: ["text"] }], defaults: [] };
    expect(await client(async () => Response.json(choices)).voiceChoices()).toEqual(choices);
  });
});

describe("validatedClient of a client with scopes and streams", () => {
  interface Item {
    id: string;
  }
  interface ItemHandlers {
    onMessage: (event: Item) => void;
    onError: (err: unknown) => void;
  }
  const validateItem = (v: unknown): Item => {
    if (typeof (v as Partial<Item> | null)?.id !== "string") throw new TypeError("Item.id: expected string");
    return v as Item;
  };
  // Shaped like an apisdkgen client whose org(id) and ws(id) return scopes, with a stream in a scope.
  const createScopedClient = (fetchFn: FetchFn) => {
    const get = async (path: string) => validateItem(await (await fetchFn(path)).json());
    return {
      getItem: () => get("/item"),
      org: (orgID: string) => ({ getOrg: () => get(`/orgs/${orgID}`) }),
      ws: (wsID: string) => ({
        getWorkspace: () => get(`/ws/${wsID}`),
        events: (handlers: ItemHandlers): EventTarget => {
          const source = new EventTarget();
          source.addEventListener("message", (e) => {
            try {
              handlers.onMessage(validateItem(JSON.parse((e as MessageEvent<string>).data)));
            } catch (err) {
              handlers.onError(err);
            }
          });
          return source;
        },
      }),
    };
  };

  it("validates the calls of the scopes that its methods return", async () => {
    const paths: string[] = [];
    const api = validatedClient(createScopedClient, async (path) => {
      paths.push(path);
      return Response.json(path.endsWith("/w") ? { id: "w" } : {});
    });
    expect(await api.ws("w").getWorkspace()).toEqual({ id: "w" });
    expect(
      await api
        .org("o")
        .getOrg()
        .catch((e: unknown) => e),
    ).toBeInstanceOf(InvalidResponseError);
    expect(paths).toEqual(["/ws/w", "/orgs/o"]);
  });

  it("tracks the answer of each call of one scope apart", async () => {
    const bug = new TypeError("x is not a function");
    const answers = [async () => Response.json({ id: "w" }), () => Promise.reject(bug)];
    const ws = validatedClient(createScopedClient, () => answers.shift()!()).ws("w");
    expect(await ws.getWorkspace()).toEqual({ id: "w" });
    expect(await ws.getWorkspace().catch((e: unknown) => e)).toBe(bug);
  });

  it("reports a malformed event as an invalid response and a handler's exception as it is", () => {
    const failures: unknown[] = [];
    const received: Item[] = [];
    const bug = new TypeError("handler bug");
    const source = validatedClient(createScopedClient, () => Promise.reject(new Error("no request")))
      .ws("w")
      .events({
        onMessage: (event) => {
          if (event.id === "bad") throw bug;
          received.push(event);
        },
        onError: (err) => failures.push(err),
      });
    for (const data of ['{"id":"a"}', "{}", "<html>", '{"id":"bad"}'])
      source.dispatchEvent(new MessageEvent("message", { data }));
    expect(received).toEqual([{ id: "a" }]);
    expect(failures.map(cause)).toEqual(["invalidResponse", "invalidResponse", "unexpected"]);
    expect(failures[2]).toBe(bug);
  });
});

describe("retryAfterMs", () => {
  afterEach(() => vi.useRealTimers());

  it("reads delay seconds and HTTP dates, and rejects anything else", () => {
    vi.setSystemTime(Date.parse("2026-01-01T00:00:00Z"));
    expect(retryAfterMs("60")).toBe(60_000);
    expect(retryAfterMs(" 5 ")).toBe(5000);
    expect(retryAfterMs("Thu, 01 Jan 2026 00:00:30 GMT")).toBe(30_000);
    expect(retryAfterMs("Wed, 31 Dec 2025 23:59:00 GMT")).toBe(0);
    expect(retryAfterMs("soon")).toBeNull();
    expect(retryAfterMs(null)).toBeNull();
  });

  it("rounds a wait up to whole seconds, at least one", () => {
    vi.setSystemTime(Date.parse("2026-01-01T00:00:00.500Z"));
    expect(retryAfterSeconds("Thu, 01 Jan 2026 00:00:02 GMT")).toBe(2);
    expect(retryAfterSeconds("0")).toBe(1);
    expect(retryAfterSeconds("soon")).toBeNull();
  });
});

describe("responseError", () => {
  it("reads a route outside a generated client like an SDK call", async () => {
    const served = Response.json(
      { error: { code: "NOT_FOUND", message: "image not found" }, details: { id: "a" } },
      { status: 404, headers: { "X-Request-ID": "r2", "Retry-After": "5" } },
    );
    expect(english(await responseError(served), null)).toEqual({
      text: "Could not load. The server could not find it.",
      details: "NOT_FOUND: image not found\nRequest ID: r2",
    });
    expect(
      describeError(await responseError(Response.json({ error: { code: "X" }, details: { id: "a" } })), null),
    ).toMatchObject({ server: { code: "X", details: { id: "a" } } });
  });

  it("rejects with the network error when the error body fails mid-read", async () => {
    vi.stubGlobal("fetch", () =>
      Promise.resolve(
        new Response(
          new ReadableStream<Uint8Array>({
            pull(controller) {
              controller.error(new TypeError("network error"));
            },
          }),
          { status: 503 },
        ),
      ),
    );
    try {
      const response = await fetchServer("/api", undefined);
      expect(await responseError(response).catch((e: unknown) => e)).toBeInstanceOf(NetworkRequestError);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("drops a body that is not the error model and keeps the status and Retry-After", async () => {
    const limited = await responseError(new Response("secret page", { status: 429, headers: { "Retry-After": "5" } }));
    expect(String(limited)).not.toContain("secret");
    expect(english(limited, null)).toEqual({
      text: "Could not load. Too many requests. Try again in 5 seconds.",
      details: "HTTP 429",
    });
  });
});

describe("formatWait", () => {
  it("rounds up to the largest whole unit", () => {
    expect(formatWait(1, "en")).toBe("1 second");
    expect(formatWait(61, "en")).toBe("2 minutes");
    expect(formatWait(3601, "de")).toBe("2 Stunden");
  });
});

for (const [locale, messages] of Object.entries({ de, es, fr })) {
  it(`${locale} words every cause and keeps the placeholders`, () => {
    for (const value of Object.values(messages)) expect(value.trim()).not.toBe("");
    expect(messages.errorLocale).toBe(locale);
    expect(messages.errorRateLimitedFor).toContain("{wait}");
    expect(messages.errorRequestId).toContain("{id}");
  });
}
