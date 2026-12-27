// Tests failure classification per family, Retry-After waits, and complete localized cause catalogs.

import { afterEach, describe, it } from "node:test";
import { expect, vi } from "../tests/expect";
import { APIError } from "../../sdk/voicegateway/ts/v3/api.gen";
import { defaultErrorMessages } from "./ErrorMessages";
import {
  describeError,
  errorSentence,
  HttpStatusError,
  InvalidResponseError,
  RemoteError,
  retryAfterMs,
} from "./Errors";
import { errorMessages as de } from "./errorMessages/de";
import { errorMessages as es } from "./errorMessages/es";
import { errorMessages as fr } from "./errorMessages/fr";
import { NetworkRequestError } from "./NetworkChanges";

const cause = (error: unknown) => describeError(error).cause;

describe("describeError", () => {
  it("classifies HTTP statuses by family", () => {
    for (const [status, expected] of [
      [400, "rejected"],
      [401, "unauthorized"],
      [403, "forbidden"],
      [404, "notFound"],
      [408, "timeout"],
      [409, "conflict"],
      [429, "rateLimited"],
      [500, "server"],
      [503, "unavailable"],
      [504, "timeout"],
    ] as const)
      expect(cause(new HttpStatusError("Request", status, null))).toBe(expected);
  });

  it("prefers the server's error code to its status and keeps its client-facing message as detail", () => {
    const busy = new APIError(400, "VOICE_BRIDGE_UNAVAILABLE");
    busy.message = "The voice bridge is restarting.";
    expect(describeError(busy)).toEqual({
      cause: "unavailable",
      retryAfterSeconds: null,
      detail: "The voice bridge is restarting.",
    });
    const throttled = new APIError(400, "RATE_LIMITED", undefined, "12");
    expect(describeError(throttled)).toMatchObject({ cause: "rateLimited", retryAfterSeconds: 12, detail: null });
  });

  it("drops a server error's body, which can be a proxy page", () => {
    const proxy = new APIError(502, "UNKNOWN");
    proxy.message = "<html>Bad gateway</html>";
    expect(describeError(proxy)).toEqual({ cause: "unavailable", retryAfterSeconds: null, detail: null });
  });

  it("tells a timeout from another network failure", () => {
    const timeout = new NetworkRequestError("Request", { cause: new DOMException("late", "TimeoutError") });
    expect(cause(timeout)).toBe("timeout");
    expect(cause(new NetworkRequestError("Request", { cause: new TypeError("Failed to fetch") }))).toBe("network");
  });

  it("classifies browser API failures by DOMException name", () => {
    expect(cause(new DOMException("denied", "NotAllowedError"))).toBe("permission");
    expect(cause(new DOMException("busy", "NotReadableError"))).toBe("device");
    expect(cause(new DOMException("full", "QuotaExceededError"))).toBe("storage");
    expect(cause(new DOMException("no", "NotSupportedError"))).toBe("unsupported");
  });

  it("never carries a local exception's message", () => {
    expect(describeError(new Error("TypeError: x is undefined"))).toEqual({
      cause: "unexpected",
      retryAfterSeconds: null,
      detail: null,
    });
    expect(describeError("thrown string")).toMatchObject({ cause: "unexpected", detail: null });
    expect(describeError(new InvalidResponseError("Missing field id"))).toMatchObject({
      cause: "invalidResponse",
      detail: null,
    });
  });

  it("keeps a remote's own text as its detail", () => {
    expect(describeError(new RemoteError("LLM provider rejected the API key"))).toEqual({
      cause: "remote",
      retryAfterSeconds: null,
      detail: "LLM provider rejected the API key",
    });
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

  it("rounds a rate limit's wait up to whole seconds", () => {
    vi.setSystemTime(Date.parse("2026-01-01T00:00:00.500Z"));
    const error = new HttpStatusError("Request", 429, "Thu, 01 Jan 2026 00:00:02 GMT");
    expect(describeError(error).retryAfterSeconds).toBe(2);
  });
});

describe("errorSentence", () => {
  it("follows the action with the cause, filling in the wait", () => {
    const text = errorSentence(fr, "Impossible de charger.", describeError(new HttpStatusError("Request", 429, "7")));
    expect(text.startsWith("Impossible de charger. ")).toBe(true);
    expect(text).toContain("7 s");
    expect(text).not.toContain("{seconds}");
  });

  it("adds nothing for a remote's text or a missing cause", () => {
    expect(errorSentence(defaultErrorMessages, "It failed.", describeError(new RemoteError("raw")))).toBe("It failed.");
    expect(errorSentence(defaultErrorMessages, "It failed.", null)).toBe("It failed.");
  });
});

for (const [locale, messages] of Object.entries({ de, es, fr })) {
  it(`${locale} words every cause and keeps the wait placeholder`, () => {
    expect(Object.keys(messages).sort()).toEqual(Object.keys(defaultErrorMessages).sort());
    for (const value of Object.values(messages)) expect(value.trim()).not.toBe("");
    expect(messages.errorRateLimitedFor).toContain("{seconds}");
  });
}
