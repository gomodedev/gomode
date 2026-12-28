// Tests bearer authentication for same-origin browser voice gateway signaling.

import { afterEach, describe, it } from "node:test";
import { expect } from "../tests/expect";

import { describeError } from "./Errors";
import { configureVoiceGateway, voiceGatewayApi } from "./VoiceSession";

const originalFetch = globalThis.fetch;

afterEach(() => {
  globalThis.fetch = originalFetch;
  configureVoiceGateway("/", null);
});

describe("voice gateway bearer authentication", () => {
  // The failure's classified cause, which every view words in its own language.
  const failure = (request: Promise<unknown>) =>
    request.then(
      () => null,
      (error: unknown) => describeError(error, null),
    );

  it("classifies an empty reverse-proxy failure by its status", async () => {
    globalThis.fetch = async () => new Response(null, { status: 502 });
    expect(await failure(voiceGatewayApi.voiceChoices())).toMatchObject({
      cause: "unavailable",
      server: { status: 502, code: null, message: null },
    });
  });

  it("distinguishes authentication, timeout, and network failures", async () => {
    globalThis.fetch = async () => new Response("<html>Sign in</html>", { status: 401 });
    expect(await failure(voiceGatewayApi.voiceChoices())).toMatchObject({
      cause: "unauthorized",
      server: { status: 401, code: null, message: null, retryAfterSeconds: null },
    });
    globalThis.fetch = async () => {
      throw new DOMException("expired", "TimeoutError");
    };
    expect(await failure(voiceGatewayApi.voiceChoices())).toMatchObject({ cause: "timeout" });
    globalThis.fetch = async () => {
      throw new TypeError("Failed to fetch");
    };
    expect(await failure(voiceGatewayApi.voiceChoices())).toMatchObject({ cause: "network" });
  });

  it("preserves structured gateway validation errors", async () => {
    globalThis.fetch = async () =>
      new Response(JSON.stringify({ error: { code: "BAD_REQUEST", message: "unknown voice choice" } }), {
        status: 400,
      });
    expect(await failure(voiceGatewayApi.voiceSessionTicket({ transport: "webrtc" }))).toMatchObject({
      cause: "rejected",
      server: { status: 400, code: "BAD_REQUEST", message: "unknown voice choice" },
    });
  });

  it("keeps a gateway error's code, message, and request ID at any status", async () => {
    globalThis.fetch = async () =>
      Response.json(
        { error: { code: "UNAUTHORIZED", message: "token expired" } },
        { status: 401, headers: { "X-Request-ID": "r1" } },
      );
    expect(await failure(voiceGatewayApi.voiceChoices())).toMatchObject({
      cause: "unauthorized",
      server: { status: 401, code: "UNAUTHORIZED", message: "token expired", requestId: "r1" },
    });
  });

  it("classifies gateway configuration, rate limits, and upstream timeouts without the proxy's body", async () => {
    for (const [status, cause] of [
      [403, "forbidden"],
      [404, "notFound"],
      [429, "rateLimited"],
      [503, "unavailable"],
      [504, "timeout"],
    ] as const) {
      globalThis.fetch = async () => new Response("proxy error", { status, headers: { "Retry-After": "3" } });
      expect(await failure(voiceGatewayApi.voiceChoices())).toMatchObject({
        cause,
        server: { status, code: null, message: null, retryAfterSeconds: 3 },
      });
    }
  });

  it("adds the latest bearer token to same-origin signaling requests", async () => {
    let token = "first";
    configureVoiceGateway("/", null, () => token);
    const authorizations: string[] = [];
    globalThis.fetch = async (_input, init) => {
      authorizations.push(new Headers(init?.headers).get("Authorization") ?? "");
      return new Response(JSON.stringify({ ticket: "t" }));
    };

    await voiceGatewayApi.voiceSessionTicket({ transport: "webrtc" });
    token = "second";
    await voiceGatewayApi.voiceSessionTicket({ transport: "webrtc" });
    expect(authorizations).toEqual(["Bearer first", "Bearer second"]);
  });

  it("does not forward a host token to an external gateway", async () => {
    configureVoiceGateway(
      "https://voice.example.com",
      null,
      () => "host-token",
      () => ({ "X-Host-Session": "private-host-pin" }),
    );
    let authorization: string | null = null;
    let hostPin: string | null = null;
    globalThis.fetch = async (_input, init) => {
      authorization = new Headers(init?.headers).get("Authorization");
      hostPin = new Headers(init?.headers).get("X-Host-Session");
      return new Response(JSON.stringify({ ticket: "t" }));
    };

    await voiceGatewayApi.voiceSessionTicket({ transport: "webrtc" });
    expect(authorization).toBeNull();
    expect(hostPin).toBeNull();
  });
});
