// Tests browser manifest availability, secure origins, selected MCP groups, and abortable discovery.

import { afterEach, it } from "node:test";
import { expect, vi } from "../tests/expect";
import { deferred } from "../tests/deferred";
import {
  discoverBrowserVoice,
  fetchVoiceAuthorization,
  resolveBrowserVoiceEndpoints,
  secureVoiceOrigin,
} from "./BrowserVoiceManifest";
import { describeError } from "./Errors";

const originalFetch = globalThis.fetch;
const expected = { service: "example", toolGroup: "items" };
const origin = "https://service.example";
function manifest(url: unknown, tokenEndpoint?: unknown) {
  return {
    apiVersion: 1,
    service: "example",
    webShell: { voiceGateway: { url, tokenEndpoint }, toolGroups: [{ name: "items", endpoint: "/mcp" }] },
  };
}
afterEach(() => {
  globalThis.fetch = originalFetch;
});

it("allows canonical loopback addresses but rejects similarly named remote HTTP domains", () => {
  for (const host of ["127.0.0.1", "127.255.255.255", "localhost", "[::1]"]) {
    expect(resolveBrowserVoiceEndpoints(manifest(`http://${host}:9000`, "/token"), expected, origin)?.gatewayURL).toBe(
      `http://${host}:9000/`,
    );
  }
  for (const host of [
    "127.attacker.example",
    "127.0.0.1.attacker.example",
    "127.0.0.1.example",
    "localhost.attacker.example",
  ]) {
    expect(() => resolveBrowserVoiceEndpoints(manifest(`http://${host}`, "/token"), expected, origin)).toThrow();
  }
});

it("rejects missing or unsupported discovery schema versions before interpreting endpoints", () => {
  for (const apiVersion of [undefined, null, 0, 2, 999, "1"]) {
    expect(() => resolveBrowserVoiceEndpoints({ ...manifest("/"), apiVersion }, expected, origin)).toThrow(/version/i);
    expect(() => resolveBrowserVoiceEndpoints({ ...manifest(undefined), apiVersion }, expected, origin)).toThrow(
      /version/i,
    );
  }
});

it("resolves embedded and externally authorized gateways from the selected tool group", () => {
  expect(resolveBrowserVoiceEndpoints(manifest("/"), expected, origin)).toEqual({
    gatewayURL: `${origin}/`,
    mcpEndpoint: `${origin}/mcp`,
    tokenEndpoint: null,
  });
  expect(resolveBrowserVoiceEndpoints(manifest("https://voice.example", "/voice/token"), expected, origin)).toEqual({
    gatewayURL: "https://voice.example/",
    mcpEndpoint: `${origin}/mcp`,
    tokenEndpoint: `${origin}/voice/token`,
  });
  expect(resolveBrowserVoiceEndpoints(manifest("http://127.0.0.1:9000", "/token"), expected, origin)?.gatewayURL).toBe(
    "http://127.0.0.1:9000/",
  );
  expect(resolveBrowserVoiceEndpoints(manifest(undefined), expected, origin)).toBeNull();
});

it("allows same-origin HTTP gateways on remote hosts while rejecting other HTTP authorities", () => {
  for (const origin of ["http://192.0.2.1:3480", "http://voice.example:3480", "http://[2001:db8::1]:3480"]) {
    for (const gateway of ["/", origin, `${origin}/`]) {
      expect(resolveBrowserVoiceEndpoints(manifest(gateway), expected, origin)).toEqual({
        gatewayURL: `${origin}/`,
        mcpEndpoint: `${origin}/mcp`,
        tokenEndpoint: null,
      });
    }
    for (const gateway of ["http://other.example:3480", "http://192.0.2.1:3481"]) {
      expect(() => resolveBrowserVoiceEndpoints(manifest(gateway, "/token"), expected, origin)).toThrow();
    }
  }
});

it("rejects malformed manifests, ambiguous groups, credential-bearing URLs and remote credential endpoints", () => {
  for (const value of [
    null,
    [],
    {},
    { ...manifest("/"), service: "other" },
    manifest(42),
    { service: "example", webShell: {} },
    { service: "example", webShell: { voiceGateway: { url: "/" }, toolGroups: [] } },
    {
      service: "example",
      webShell: {
        voiceGateway: { url: "/" },
        toolGroups: [
          { name: "items", endpoint: "/a" },
          { name: "items", endpoint: "/b" },
        ],
      },
    },
  ])
    expect(() => resolveBrowserVoiceEndpoints(value, expected, origin)).toThrow();
  for (const url of [
    "http://voice.example",
    "https://u:private@voice.example",
    "https://@voice.example",
    "https://voice.example/path",
    "https://voice.example/path/..",
    "https://voice.example/%2e",
    "https://voice.example/?x=1",
    "https://voice.example/#x",
    "javascript:alert(1)",
    "//voice.example",
  ]) {
    expect(() => resolveBrowserVoiceEndpoints(manifest(url, "/token"), expected, origin)).toThrow();
  }
  expect(() => resolveBrowserVoiceEndpoints(manifest("https://voice.example"), expected, origin)).toThrow();
  for (const endpoint of [
    "https://other.example/token",
    "https://u:p@service.example/token",
    "/token#fragment",
    "/\\other.example/token",
    "//other.example/token",
    "token",
  ]) {
    expect(() => resolveBrowserVoiceEndpoints(manifest("/", endpoint), expected, origin)).toThrow();
    const value = manifest("/");
    value.webShell.toolGroups[0]!.endpoint = endpoint;
    expect(() => resolveBrowserVoiceEndpoints(value, expected, origin)).toThrow();
  }
});

it("distinguishes missing routes/HTML fallbacks from malformed advertised JSON or server failures", async () => {
  const fetch = vi.fn<typeof globalThis.fetch>();
  globalThis.fetch = fetch;
  const controller = new AbortController();
  for (const response of [
    new Response("missing", { status: 404 }),
    new Response("<html/>", { headers: { "Content-Type": "text/html" } }),
  ]) {
    fetch.mockResolvedValueOnce(response);
    expect(await discoverBrowserVoice(expected, controller.signal)).toBeNull();
  }
  fetch.mockResolvedValueOnce(new Response("{", { headers: { "Content-Type": "application/json" } }));
  await expect(discoverBrowserVoice(expected, controller.signal)).rejects.toThrow();
  fetch.mockResolvedValueOnce(new Response("unavailable", { status: 503 }));
  await expect(discoverBrowserVoice(expected, controller.signal)).rejects.toMatchObject({ status: 503 });
  expect(fetch.mock.calls[0]?.[1]).toMatchObject({
    signal: controller.signal,
    credentials: "same-origin",
    cache: "no-store",
    redirect: "error",
  });
});

it("rejects an aborted discovery even when response parsing completes after replacement", async () => {
  const parsed = deferred<unknown>();
  const response = Response.json(manifest("/"));
  vi.spyOn(response, "json").mockReturnValue(parsed.promise);
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockResolvedValue(response);
  const controller = new AbortController();
  const result = discoverBrowserVoice(expected, controller.signal);
  await Promise.resolve();
  controller.abort();
  parsed.resolve(manifest("/"));
  await expect(result).rejects.toThrow();
});

it("preserves safe same-origin gateway base paths and rejects ambiguous paths", () => {
  for (const base of ["/test/", origin + "/test/"]) {
    expect(resolveBrowserVoiceEndpoints(manifest(base), expected, origin)?.gatewayURL).toBe(origin + "/test/");
  }
  for (const base of [
    "//evil.example/",
    "/test/../",
    "/test/%2e/",
    "/test/?x=1",
    "/test/#x",
    "/test\\evil/",
    "https://voice.example/test/",
  ]) {
    expect(() => resolveBrowserVoiceEndpoints(manifest(base, "/token"), expected, origin)).toThrow();
  }
});

it("validates secure voice origins and exchanges scoped authorizations without leaking response bodies", async () => {
  expect(secureVoiceOrigin("https://host.example/")).toBe("https://host.example");
  expect(secureVoiceOrigin("http://127.0.0.1:8080")).toBe("http://127.0.0.1:8080");
  for (const bad of [
    "http://host.example",
    "https://host.example/sub",
    "https://user@host.example",
    "https://host.example?a=1",
    "/relative",
  ]) {
    expect(() => secureVoiceOrigin(bad)).toThrow();
  }

  const fetch = vi.fn<typeof globalThis.fetch>();
  globalThis.fetch = fetch;
  fetch.mockResolvedValueOnce(
    Response.json({
      kind: "example",
      instanceID: "inst-1",
      baseURL: "https://service.example",
      token: "tok-1",
    }),
  );
  const auth = await fetchVoiceAuthorization("/api/voice/token", {
    service: "example",
    method: "POST",
    headers: { "X-Session": "s1" },
  });
  expect(auth).toEqual({
    kind: "example",
    instanceID: "inst-1",
    baseURL: "https://service.example",
    token: "tok-1",
  });
  expect(fetch.mock.calls[0]?.[1]).toMatchObject({
    method: "POST",
    cache: "no-store",
    credentials: "same-origin",
    redirect: "error",
    headers: { "X-Session": "s1" },
  });

  // Never leak server error bodies or accept mismatched service kinds / insecure baseURLs.
  fetch.mockResolvedValueOnce(new Response("secret-token-body", { status: 429, headers: { "Retry-After": "7" } }));
  const refused = await fetchVoiceAuthorization("/api/voice/token", { service: "example", method: "GET" }).catch(
    (error: unknown) => error,
  );
  expect(describeError(refused, null)).toEqual({
    cause: "rateLimited",
    statement: null,
    server: { status: 429, code: null, message: null, details: null, requestId: null, retryAfterSeconds: 7 },
    detail: null,
  });
  expect(String(refused)).not.toContain("secret-token-body");
  // The host's error model and request ID reach the details.
  fetch.mockResolvedValueOnce(
    Response.json(
      { error: { code: "FORBIDDEN", message: "voice is off for this account" } },
      { status: 403, headers: { "X-Request-ID": "r1" } },
    ),
  );
  const forbidden = await fetchVoiceAuthorization("/api/voice/token", { service: "example", method: "GET" }).catch(
    (error: unknown) => error,
  );
  expect(describeError(forbidden, null)).toMatchObject({
    cause: "forbidden",
    server: { status: 403, code: "FORBIDDEN", message: "voice is off for this account", requestId: "r1" },
  });
  fetch.mockRejectedValueOnce(new TypeError("Failed to fetch"));
  await expect(
    fetchVoiceAuthorization("/api/voice/token", { service: "example", method: "GET" }).catch((error: unknown) =>
      describeError(error, null),
    ),
  ).resolves.toMatchObject({ cause: "network" });

  for (const invalid of [
    { kind: "other", instanceID: "inst-1", baseURL: "https://service.example", token: "tok" },
    { kind: "example", instanceID: "inst-1", baseURL: "http://service.example", token: "tok" },
    { kind: "example", instanceID: " ", baseURL: "https://service.example", token: "tok" },
  ]) {
    fetch.mockResolvedValueOnce(Response.json(invalid));
    await expect(
      fetchVoiceAuthorization("/api/voice/token", { service: "example", method: "GET" }).catch((error: unknown) =>
        describeError(error, null),
      ),
    ).resolves.toMatchObject({ cause: "invalidResponse" });
  }
});
