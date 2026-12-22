// Validates browser voice discovery and credential-bearing endpoints before runtime configuration.

import type { ServiceAuthorization } from "../../sdk/voicegateway/ts/v3/types.gen.ts";

export interface BrowserVoiceEndpoints {
  gatewayURL: string;
  mcpEndpoint: string;
  tokenEndpoint: string | null;
}

export interface BrowserVoiceService {
  service: string;
  toolGroup: string;
}

export interface VoiceAuthorizationOptions {
  service: string;
  method: "GET" | "POST";
  failureMessage: string;
  headers?: HeadersInit;
}

function record(value: unknown): Record<string, unknown> | null {
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null;
}

/** Gateways use HTTPS, same-origin HTTP, or HTTP loopback. Same-origin bases may include a path. */
export function voiceGatewayBaseURL(value: string, origin: string): string {
  const path = value.startsWith(origin + "/") ? value.slice(origin.length) : value;
  const localPath = /^\/(?:[A-Za-z0-9_-]+\/)*$/.test(path);
  if (!localPath && !/^https?:\/\/[^/?#@\\]+\/?$/.test(value)) {
    throw new Error("Voice gateway must be a secure origin");
  }
  const url = new URL(value, origin);
  // URL canonicalizes IP literals; require the entire hostname to be a loopback address.
  const loopback =
    url.hostname === "localhost" || url.hostname === "[::1]" || /^127(?:\.\d{1,3}){3}$/.test(url.hostname);
  if (
    (url.protocol !== "https:" && !(url.protocol === "http:" && (loopback || url.origin === origin))) ||
    url.username ||
    url.password ||
    (!localPath && url.pathname !== "/") ||
    url.search ||
    url.hash
  )
    throw new Error("Voice gateway must be a secure origin");
  return url.href;
}

/** Host credentials may only be sent to an unambiguous same-origin HTTP endpoint. */
export function sameOriginVoiceEndpoint(value: string, origin: string): string {
  if (
    value.includes("\\") ||
    value.includes("#") ||
    value.startsWith("//") ||
    (!value.startsWith("/") && !/^https?:\/\//.test(value))
  ) {
    throw new Error("Voice token and MCP endpoints must be same-origin");
  }
  const url = new URL(value, origin);
  if (url.origin !== origin || !["http:", "https:"].includes(url.protocol) || url.username || url.password) {
    throw new Error("Voice token and MCP endpoints must be same-origin");
  }
  return url.href;
}

/** A valid manifest with no gateway URL explicitly disables browser voice. */
export function resolveBrowserVoiceEndpoints(
  value: unknown,
  expected: BrowserVoiceService,
  origin: string,
): BrowserVoiceEndpoints | null {
  const manifest = record(value);
  if (manifest?.apiVersion !== 1) throw new Error("Unsupported Go Mode discovery API version");
  if (manifest.service !== expected.service) throw new Error("Unexpected Go Mode service");
  const shell = record(manifest.webShell);
  const gateway = record(shell?.voiceGateway);
  if (gateway === null) throw new Error("Go Mode manifest has no voice gateway settings");
  if (gateway.url === undefined || gateway.url === "") return null;
  if (typeof gateway.url !== "string") throw new Error("Invalid voice gateway URL");
  const gatewayURL = voiceGatewayBaseURL(gateway.url, origin);
  let tokenEndpoint: string | null = null;
  if (gateway.tokenEndpoint !== undefined && gateway.tokenEndpoint !== null) {
    if (typeof gateway.tokenEndpoint !== "string" || !gateway.tokenEndpoint)
      throw new Error("Invalid voice token endpoint");
    tokenEndpoint = sameOriginVoiceEndpoint(gateway.tokenEndpoint, origin);
  }
  if (new URL(gatewayURL).origin !== origin && tokenEndpoint === null) {
    throw new Error("External voice gateway requires a same-origin token endpoint");
  }
  const groups = shell?.toolGroups;
  if (!Array.isArray(groups)) throw new Error("Go Mode manifest has no MCP groups");
  const matches = groups.map(record).filter((group) => group?.name === expected.toolGroup);
  if (matches.length !== 1 || typeof matches[0]?.endpoint !== "string") {
    throw new Error("Go Mode manifest has no unique selected MCP endpoint");
  }
  return { gatewayURL, mcpEndpoint: sameOriginVoiceEndpoint(matches[0].endpoint, origin), tokenEndpoint };
}

/** Validates an absolute secure origin (HTTPS or loopback HTTP, no credentials, path, query, or fragment). */
export function secureVoiceOrigin(value: string): string {
  if (!/^https?:\/\/[^/?#@\\]+\/?$/.test(value)) {
    throw new Error("Voice gateway and issuer must be secure origins");
  }
  const url = new URL(value);
  const loopback =
    url.hostname === "localhost" || url.hostname === "[::1]" || /^127(?:\.\d{1,3}){3}$/.test(url.hostname);
  if (
    (url.protocol !== "https:" && !(url.protocol === "http:" && loopback)) ||
    url.username ||
    url.password ||
    url.pathname !== "/" ||
    url.search ||
    url.hash
  ) {
    throw new Error("Voice gateway and issuer must be secure origins");
  }
  return url.origin;
}

/** Exchanges host credentials at a same-origin token endpoint for a validated ServiceAuthorization.
 *  Errors intentionally omit response bodies, which may contain credentials. */
export async function fetchVoiceAuthorization(
  endpoint: string,
  options: VoiceAuthorizationOptions,
): Promise<ServiceAuthorization> {
  let response: Response;
  try {
    response = await fetch(endpoint, {
      method: options.method,
      ...(options.headers !== undefined ? { headers: options.headers } : {}),
      cache: "no-store",
      credentials: "same-origin",
      redirect: "error",
    });
  } catch {
    throw new Error(options.failureMessage);
  }
  if (!response.ok) throw new Error(options.failureMessage);
  let raw: unknown;
  try {
    raw = await response.json();
  } catch {
    throw new Error(options.failureMessage);
  }
  const value = record(raw);
  if (
    value === null ||
    value.kind !== options.service ||
    typeof value.instanceID !== "string" ||
    !value.instanceID.trim() ||
    typeof value.baseURL !== "string" ||
    !value.baseURL ||
    typeof value.token !== "string" ||
    !value.token.trim()
  ) {
    throw new Error(options.failureMessage);
  }
  try {
    secureVoiceOrigin(value.baseURL);
  } catch {
    throw new Error(options.failureMessage);
  }
  return {
    kind: value.kind,
    instanceID: value.instanceID,
    baseURL: value.baseURL,
    token: value.token,
  };
}

/** Missing routes and HTML SPA fallbacks are unavailable; malformed advertised JSON is an error. */
export async function discoverBrowserVoice(
  expected: BrowserVoiceService,
  signal: AbortSignal,
): Promise<BrowserVoiceEndpoints | null> {
  const response = await fetch("/.well-known/gomode.json", {
    cache: "no-store",
    credentials: "same-origin",
    redirect: "error",
    signal,
  });
  if (response.status === 404) return null;
  if (!response.ok) throw new Error(`Go Mode discovery returned HTTP ${response.status}`);
  if (!response.headers.get("content-type")?.toLowerCase().includes("application/json")) return null;
  const manifest: unknown = await response.json();
  signal.throwIfAborted();
  return resolveBrowserVoiceEndpoints(manifest, expected, window.location.origin);
}
