// Tests owned browser voice setup, retry, cancellation, and context recovery.

import { afterEach, beforeEach, it } from "node:test";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import { A, Router } from "@solidjs/router";
import { createEffect, createSignal, onCleanup } from "solid-js";
import { expect, vi } from "../tests/expect";
import { deferred } from "../tests/deferred";
import { FakeAudioContext } from "../tests/thinking-audio";
import { defaultVoiceMessages, type VoiceMessages } from "./VoiceMessages";
import { voiceMessages as germanVoiceMessages } from "./voiceMessages/de";
import BrowserVoiceShell, { type BrowserVoiceShellProps } from "./BrowserVoiceShell";
import { HostModeProvider } from "./HostMode";
import {
  createFrontendPreparationClient,
  type FrontendPreparation,
  type FrontendPreparationScope,
} from "./FrontendVoiceTools";
import { mcpClient } from "./McpClient";
import { voiceSession } from "./VoiceSession";
import { voiceIssues } from "./VoiceIssues";
import { describeCause } from "./Errors";
import { FrontendVoiceContextConflict } from "./FrontendVoiceContext";

const originalFetch = globalThis.fetch;
let owner: FrontendPreparation;
let scope: FrontendPreparationScope;
const manifest = {
  apiVersion: 1,
  service: "example",
  webShell: { voiceGateway: { url: "/" }, toolGroups: [{ name: "items", endpoint: "/mcp" }] },
};
function mount(
  preparation: () => FrontendPreparationScope,
  options?: Partial<
    Pick<BrowserVoiceShellProps, "authorize" | "mcpEndpoint" | "gatewayHeaders" | "messages" | "children">
  >,
) {
  const { children, ...configuration } = options ?? {};
  return render(() => (
    <Router
      root={() => (
        <HostModeProvider>
          <A href="/?goModeHost=1">Native mode</A>
          <BrowserVoiceShell
            service="example"
            toolGroup="items"
            clientName="example-web"
            preparation={preparation()}
            {...configuration}
          >
            {children ?? (() => <div data-testid="voice-runtime">Runtime mounted</div>)}
          </BrowserVoiceShell>
        </HostModeProvider>
      )}
    />
  ));
}
beforeEach(() => {
  // Ending a conversation plays the disconnect chime.
  vi.stubGlobal("AudioContext", FakeAudioContext);
  Object.defineProperty(navigator, "mediaDevices", {
    configurable: true,
    value: { getUserMedia: vi.fn(), enumerateDevices: vi.fn(async () => []) },
  });
  window.history.replaceState({}, "", "/");
  owner = createFrontendPreparationClient().publishAuth({ authChanged: true, nativeAccess: true });
  scope = owner.createScope();
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockImplementation(async (url) => {
    if (String(url).endsWith("/gomode.json")) return Response.json(manifest);
    return Response.json({ choices: [], defaults: [] });
  });
});
afterEach(() => {
  cleanup();
  owner.dispose();
  delete window.goModeHost;
  globalThis.fetch = originalFetch;
  voiceSession.disconnect();
  voiceIssues.resolve(...voiceIssues.list().map((issue) => issue.key));
  vi.unstubAllGlobals();
});

it("replaces host resource subscriptions when a new voice conversation starts", async () => {
  const close = vi.fn();
  const subscribe = vi.spyOn(mcpClient, "subscribeResources").mockReturnValue({ close });
  const prepareAudio = vi.spyOn(voiceSession, "prepareAudio").mockImplementation(() => {});
  try {
    scope.setTools([]);
    scope.setDataReady(true);
    mount(() => scope, {
      children: (runtime) => {
        createEffect(() => {
          const subscription = runtime.mcp.subscribeResources(
            { resourceSubscriptions: ["fixture://catalog"] },
            () => {},
          );
          onCleanup(() => subscription.close());
        });
        return <div data-testid="voice-runtime">Runtime mounted</div>;
      },
    });
    await screen.findByTestId("voice-runtime");
    const previous = voiceSession.conversationID;
    expect(subscribe.mock.calls[0]?.[0]?.sessionID).toBe(previous);
    await voiceSession.connect();
    expect(voiceSession.conversationID).not.toBe(previous);
    await waitFor(() => expect(subscribe).toHaveBeenCalledTimes(2));
    expect(close).toHaveBeenCalledOnce();
    expect(subscribe.mock.calls[1]?.[0]?.sessionID).toBe(voiceSession.conversationID);
  } finally {
    prepareAudio.mockRestore();
    subscribe.mockRestore();
  }
});

it("keeps one service monitor through automatic recovery and closes it when the conversation ends", async () => {
  const capabilities = vi.spyOn(mcpClient, "resourceCapabilities").mockResolvedValue({ subscribe: true });
  const read = vi.spyOn(mcpClient, "readTextResource").mockResolvedValue("[]");
  const discovery = vi
    .spyOn(mcpClient, "listModelResources")
    .mockResolvedValue({ resources: [{ uri: "fixture://catalog", name: "catalog" }], notifications: true });
  const close = vi.fn();
  const subscribe = vi.spyOn(mcpClient, "subscribeResources").mockReturnValue({ close });
  try {
    scope.setTools([]);
    scope.setDataReady(true);
    mount(() => scope);
    await screen.findByTestId("voice-runtime");
    voiceSession.setState((state) => ({ ...state, connected: true, conversationActive: true }));
    await waitFor(() => expect(subscribe).toHaveBeenCalledOnce());
    const reads = read.mock.calls.length;

    voiceSession.setState((state) => ({
      ...state,
      connected: false,
      connectStatus: { key: "reconnecting", detail: null },
    }));
    voiceSession.setState((state) => ({ ...state, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    voiceSession.setState((state) => ({ ...state, connected: true, connectStatus: null }));
    await Promise.resolve();
    expect(capabilities).toHaveBeenCalledOnce();
    expect(discovery).toHaveBeenCalledOnce();
    expect(subscribe).toHaveBeenCalledOnce();
    expect(read.mock.calls.length).toBe(reads);
    expect(close).not.toHaveBeenCalled();

    voiceSession.setState((state) => ({ ...state, connected: false, conversationActive: false }));
    expect(close).toHaveBeenCalledOnce();
  } finally {
    discovery.mockRestore();
    capabilities.mockRestore();
    read.mockRestore();
    subscribe.mockRestore();
  }
});

it("captures the host preparation callback and aborts it when its runtime retires", async () => {
  const gate = deferred<void>();
  const prepare = vi.fn(async (_sessionID: string, _signal: AbortSignal) => gate.promise);
  const audio = vi.spyOn(voiceSession, "prepareAudio").mockImplementation(() => {});
  const reads = vi.spyOn(mcpClient, "listModelResources");
  try {
    scope.setTools([]);
    scope.setDataReady(true);
    scope = owner.createScope({
      selection: () => null,
      createPublisher: (sessionID) => ({
        publish: (_selection, _current, signal) => prepare(sessionID, signal),
        dispose() {},
      }),
    });
    scope.setTools([]);
    scope.setDataReady(true);
    mount(() => scope);
    await screen.findByTestId("voice-runtime");
    const pending = voiceSession.connect();
    await waitFor(() => expect(prepare).toHaveBeenCalledOnce());
    expect(prepare.mock.calls[0]?.[0]).toBe(voiceSession.conversationID);
    expect(reads).not.toHaveBeenCalled();
    scope.setDataReady(false);
    await waitFor(() => expect(screen.queryByTestId("voice-runtime")).toBeNull());
    expect(prepare.mock.calls[0]?.[1].aborted).toBe(true);
    gate.resolve();
    await pending;
    expect(reads).not.toHaveBeenCalled();
  } finally {
    gate.resolve();
    audio.mockRestore();
    reads.mockRestore();
  }
});

it("owns service context reads with the connected runtime and rejects retired results", async () => {
  const capabilities = vi.spyOn(mcpClient, "resourceCapabilities").mockResolvedValue({ subscribe: true });
  const read = vi.spyOn(mcpClient, "readTextResource");
  const discovery = vi
    .spyOn(mcpClient, "listModelResources")
    .mockResolvedValue({ resources: [{ uri: "fixture://catalog", name: "catalog" }], notifications: true });
  const subscribe = vi.spyOn(mcpClient, "subscribeResources");
  const announce = vi.spyOn(voiceSession, "announce").mockImplementation(() => {});
  const close = vi.fn();
  const pending = deferred<string>();
  read.mockImplementation(() => pending.promise);
  subscribe.mockReturnValue({ close });
  try {
    scope.setTools([]);
    scope.setDataReady(true);
    mount(() => scope);
    await screen.findByTestId("voice-runtime");
    expect(read).not.toHaveBeenCalled();
    voiceSession.setState((state) => ({ ...state, connected: true, conversationActive: true }));
    await waitFor(() =>
      expect(read).toHaveBeenCalledWith("gomode://notifications", expect.any(AbortSignal), {
        sessionID: voiceSession.conversationID,
      }),
    );
    await waitFor(() =>
      expect(read).toHaveBeenCalledWith("fixture://catalog", expect.any(AbortSignal), {
        sessionID: voiceSession.conversationID,
      }),
    );
    scope.setDataReady(false);
    await waitFor(() => expect(screen.queryByTestId("voice-runtime")).toBeNull());
    expect(read.mock.calls.every(([, signal]) => signal?.aborted)).toBe(true);
    pending.resolve(JSON.stringify([{ id: "old", title: "Retired alert", body: "Other account" }]));
    await pending.promise;
    expect(announce).not.toHaveBeenCalled();
    expect(close).toHaveBeenCalledOnce();
  } finally {
    discovery.mockRestore();
    capabilities.mockRestore();
    read.mockRestore();
    subscribe.mockRestore();
    announce.mockRestore();
  }
});

it("does not discover or mount before explicit readiness, and unmounts/disconnects when revoked", async () => {
  const disconnect = vi.spyOn(voiceSession, "disconnect");
  mount(() => scope);
  expect(globalThis.fetch).not.toHaveBeenCalled();
  scope.setTools([]);
  expect(globalThis.fetch).not.toHaveBeenCalled();
  scope.setDataReady(true);
  await screen.findByTestId("voice-runtime");
  scope.setDataReady(false);
  await waitFor(() => expect(screen.queryByTestId("voice-runtime")).toBeNull());
  expect(disconnect).toHaveBeenCalled();
  disconnect.mockRestore();
});

it("suppresses discovery for native host and query host mode", () => {
  scope.setTools([]);
  scope.setDataReady(true);
  window.goModeHost = { isVoiceConnected: () => true };
  mount(() => scope);
  expect(globalThis.fetch).not.toHaveBeenCalled();
  cleanup();
  delete window.goModeHost;
  window.history.replaceState({}, "", "/?goModeHost=1");
  mount(() => scope);
  expect(globalThis.fetch).not.toHaveBeenCalled();
  expect(screen.queryByTestId("voice-runtime")).toBeNull();
});

it("aborts old discovery and cannot configure old MCP clients after scope replacement", async () => {
  const delayed = deferred<Response>();
  const fetch = vi
    .fn<typeof globalThis.fetch>()
    .mockReturnValueOnce(delayed.promise)
    .mockImplementation(async () => Response.json(manifest));
  globalThis.fetch = fetch;
  scope.setTools([]);
  scope.setDataReady(true);
  const [selected, setSelected] = createSignal(scope);
  // eslint-disable-next-line solid/reactivity -- mount passes this accessor into JSX under the Router.
  mount(selected);
  await waitFor(() => expect(fetch).toHaveBeenCalledOnce());
  const signal = fetch.mock.calls[0]?.[1]?.signal;
  const replacement = owner.createScope();
  setSelected(replacement);
  expect(signal?.aborted).toBe(true);
  replacement.setTools([]);
  replacement.setDataReady(true);
  await screen.findByTestId("voice-runtime");
  delayed.resolve(
    Response.json({
      ...manifest,
      webShell: { ...manifest.webShell, toolGroups: [{ name: "items", endpoint: "/retired-mcp" }] },
    }),
  );
  await Promise.resolve();
  const request = vi
    .fn<typeof globalThis.fetch>()
    .mockResolvedValue(Response.json({ jsonrpc: "2.0", result: { tools: [] } }));
  globalThis.fetch = request;
  await mcpClient.listTools();
  expect(request.mock.calls[0]?.[0]).toBe("/mcp");
});

it("ignores discovery completing after disposal and lists the setup problem with its cause, logging it", async () => {
  const errors = vi.spyOn(console, "error").mockImplementation(() => {});
  const delayed = deferred<Response>();
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockReturnValue(delayed.promise);
  scope.setTools([]);
  scope.setDataReady(true);
  const rendered = mount(() => scope);
  rendered.unmount();
  delayed.resolve(Response.json(manifest));
  await Promise.resolve();
  expect(screen.queryByTestId("voice-runtime")).toBeNull();
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockResolvedValue(Response.json({ service: "wrong" }));
  mount(() => scope);
  expect(await screen.findByRole("alert")).toHaveTextContent(defaultVoiceMessages.setupFailed);
  expect(voiceIssues.problem("setup")).toEqual({
    action: "setupFailed",
    cause: describeCause("invalidResponse", null),
  });
  expect(errors).toHaveBeenCalledOnce();
  expect(errors.mock.calls[0]?.[1]).toBeInstanceOf(Error);
});

it("retries setup once while retaining the focused recovery controls and current translation", async () => {
  const errors = vi.spyOn(console, "error").mockImplementation(() => {});
  const retried = deferred<Response>();
  const fetch = vi.fn<typeof globalThis.fetch>().mockRejectedValueOnce(new TypeError("Failed to fetch"));
  fetch.mockImplementationOnce(() => retried.promise);
  globalThis.fetch = fetch;
  scope.setTools([]);
  scope.setDataReady(true);
  const [messages, setMessages] = createSignal({ ...defaultVoiceMessages, retry: "Try voice again" });
  mount(() => scope, { messages });
  const notice = await screen.findByRole("alert");
  const retry = screen.getByRole("button", { name: "Try voice again" });
  retry.focus();
  fireEvent.click(retry);
  expect(retry).toHaveAttribute("aria-disabled", "true");
  expect(retry).toHaveFocus();
  expect(screen.getByRole("alert")).toBe(notice);
  fireEvent.click(retry);
  expect(fetch).toHaveBeenCalledTimes(2);
  setMessages({ ...defaultVoiceMessages, retry: "Erneut versuchen" });
  expect(screen.getByRole("button", { name: "Erneut versuchen" })).toBe(retry);
  fetch.mockImplementation(async () => Response.json({ choices: [], defaults: [] }));
  retried.resolve(Response.json(manifest));
  await screen.findByTestId("voice-runtime");
  expect(screen.queryByRole("alert")).toBeNull();
  expect(errors).toHaveBeenCalledOnce();
});

for (const interruption of ["readiness", "replacement", "disposal", "native mode"]) {
  it(`retires setup retry during ${interruption} before late discovery can mount or report`, async () => {
    const errors = vi.spyOn(console, "error").mockImplementation(() => {});
    const retried = deferred<Response>();
    const fetch = vi
      .fn<typeof globalThis.fetch>()
      .mockRejectedValueOnce(new Error("Initial discovery unavailable"))
      .mockImplementationOnce(() => retried.promise)
      .mockImplementation(async () => Response.json(manifest));
    globalThis.fetch = fetch;
    scope.setTools([]);
    scope.setDataReady(true);
    const [selected, setSelected] = createSignal(scope);
    // eslint-disable-next-line solid/reactivity -- mount reads this accessor in JSX under the Router.
    const rendered = mount(selected);
    await screen.findByRole("alert");
    fireEvent.click(screen.getByRole("button", { name: defaultVoiceMessages.retry }));
    expect(fetch).toHaveBeenCalledTimes(2);
    const signal = fetch.mock.calls[1]?.[1]?.signal;
    expect(signal?.aborted).toBe(false);
    if (interruption === "readiness") scope.setDataReady(false);
    else if (interruption === "replacement") {
      const replacement = owner.createScope();
      replacement.setTools([]);
      replacement.setDataReady(true);
      setSelected(replacement);
      await screen.findByTestId("voice-runtime");
    } else if (interruption === "disposal") rendered.unmount();
    else fireEvent.click(screen.getByRole("link", { name: "Native mode" }));
    await waitFor(() => expect(signal?.aborted).toBe(true));
    const before = screen.queryByTestId("voice-runtime");
    retried.resolve(Response.json({ service: "retired malformed response" }));
    await retried.promise;
    await Promise.resolve();
    expect(screen.queryByTestId("voice-runtime")).toBe(before);
    expect(screen.queryByRole("alert")).toBeNull();
    expect(errors).toHaveBeenCalledOnce();
  });
}

it("releases an active browser runtime when routing enables host mode", async () => {
  scope.setTools([]);
  scope.setDataReady(true);
  const disconnect = vi.spyOn(voiceSession, "disconnect");
  mount(() => scope);
  await screen.findByTestId("voice-runtime");
  const before = disconnect.mock.calls.length;
  fireEvent.click(screen.getByRole("link", { name: "Native mode" }));
  await waitFor(() => expect(screen.queryByTestId("voice-runtime")).toBeNull());
  expect(disconnect.mock.calls.length).toBeGreaterThan(before);
  disconnect.mockRestore();
});

it("configures scoped embedded MCP and gateway headers while translating the lazy overlay", async () => {
  const requests: Array<{ url: string; headers: Headers }> = [];
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockImplementation(async (url, init) => {
    requests.push({ url: String(url), headers: new Headers(init?.headers) });
    if (String(url).endsWith("/gomode.json")) return Response.json(manifest);
    if (String(url).startsWith("/mcp")) return Response.json({ jsonrpc: "2.0", result: { tools: [] } });
    return Response.json({ choices: [], defaults: [] });
  });
  scope.setTools([]);
  scope.setDataReady(true);
  const [messages, setMessages] = createSignal({ ...defaultVoiceMessages, connect: "Speak now" });
  mount(() => scope, {
    mcpEndpoint: (endpoint) => `${endpoint}?session=original`,
    gatewayHeaders: { "X-Example-Session": "original" },
    messages,
  });
  await screen.findByTestId("voice-runtime");
  expect(screen.getByRole("button", { name: "Speak now" })).toBeInTheDocument();
  setMessages({ ...defaultVoiceMessages, connect: "Parler" });
  expect(screen.getByRole("button", { name: "Parler" })).toBeInTheDocument();
  await mcpClient.listTools();
  expect(requests.some((request) => request.url === "/mcp?session=original")).toBe(true);
  await waitFor(() =>
    expect(
      requests.some(
        (request) => request.url.includes("/voice/choices") && request.headers.get("X-Example-Session") === "original",
      ),
    ).toBe(true),
  );
});

it("configures external gateways without forwarding host headers or exchanging tokens during discovery", async () => {
  const requests: Array<{ url: string; headers: Headers }> = [];
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockImplementation(async (url, init) => {
    requests.push({ url: String(url), headers: new Headers(init?.headers) });
    if (String(url).endsWith("/gomode.json"))
      return Response.json({
        ...manifest,
        webShell: {
          ...manifest.webShell,
          voiceGateway: { url: "https://voice.example", tokenEndpoint: "/authorize" },
        },
      });
    return Response.json({ choices: [], defaults: [] });
  });
  const authorize = vi.fn(async () => ({
    kind: "example",
    instanceID: "test",
    baseURL: window.location.origin,
    token: "scoped",
  }));
  scope.setTools([]);
  scope.setDataReady(true);
  mount(() => scope, { authorize, gatewayHeaders: { "X-Example-Session": "original" } });
  await screen.findByTestId("voice-runtime");
  await waitFor(() => expect(requests.some((request) => request.url.startsWith("https://voice.example/"))).toBe(true));
  expect(authorize).not.toHaveBeenCalled();
  expect(
    requests
      .filter((request) => request.url.startsWith("https://voice.example/"))
      .every((request) => !request.headers.has("X-Example-Session")),
  ).toBe(true);
});

it("rejects a missing external authorization adapter and unsafe host endpoint decoration before runtime mounting", async () => {
  const errors = vi.spyOn(console, "error").mockImplementation(() => {});
  scope.setTools([]);
  scope.setDataReady(true);
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockResolvedValue(
    Response.json({
      ...manifest,
      webShell: {
        ...manifest.webShell,
        voiceGateway: { url: "https://voice.example", tokenEndpoint: "/authorize" },
      },
    }),
  );
  mount(() => scope);
  await screen.findByRole("alert");
  expect(screen.queryByTestId("voice-runtime")).toBeNull();
  cleanup();
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockResolvedValue(Response.json(manifest));
  mount(() => scope, { mcpEndpoint: () => "https://other.example/mcp" });
  await screen.findByRole("alert");
  expect(screen.queryByTestId("voice-runtime")).toBeNull();
  expect(errors.mock.calls.map(([label, error]) => [label, (error as Error).message])).toEqual([
    ["Voice setup failed", "Host has no voice authorization policy"],
    ["Voice setup failed", "Voice token and MCP endpoints must be same-origin"],
  ]);
});

for (const interruption of ["disposal", "replacement", "native mode"]) {
  it(`cannot connect after a click's device enumeration outlives ${interruption}`, async () => {
    const enumeration = deferred<void>();
    const enumerate = vi.spyOn(voiceSession, "enumerateDevices").mockResolvedValue();
    const connect = vi.spyOn(voiceSession, "connect").mockResolvedValue();
    const prepare = vi.spyOn(voiceSession, "prepareAudio").mockImplementation(() => {});
    try {
      scope.setTools([]);
      scope.setDataReady(true);
      const [selected, setSelected] = createSignal(scope);
      // eslint-disable-next-line solid/reactivity -- mount reads the accessor in JSX under the Router.
      mount(selected);
      await screen.findByTestId("voice-runtime");
      enumerate.mockImplementation(() => enumeration.promise);
      fireEvent.click(screen.getByRole("button", { name: defaultVoiceMessages.connect }));
      expect(prepare).toHaveBeenCalledOnce();
      expect(connect).not.toHaveBeenCalled();
      if (interruption === "replacement") {
        const replacement = owner.createScope();
        replacement.setTools([]);
        replacement.setDataReady(true);
        setSelected(replacement);
        await screen.findByTestId("voice-runtime");
      } else {
        if (interruption === "disposal") scope.dispose();
        else fireEvent.click(screen.getByRole("link", { name: "Native mode" }));
        await waitFor(() => expect(screen.queryByTestId("voice-runtime")).toBeNull());
      }
      const fetch = vi.mocked(globalThis.fetch);
      const requests = fetch.mock.calls.length;
      enumeration.resolve();
      await enumeration.promise;
      await Promise.resolve();
      expect(connect).not.toHaveBeenCalled();
      expect(fetch.mock.calls).toHaveLength(requests);
    } finally {
      enumerate.mockRestore();
      connect.mockRestore();
      prepare.mockRestore();
    }
  });
}

it("renders one native advisory and shares keyboard-retry work without loading browser voice", async () => {
  window.history.replaceState({}, "", "/?goModeHost=1");
  const warning = vi.spyOn(console, "warn").mockImplementation(() => {});
  const gate = deferred<void>();
  const publish = vi.fn(async () => {});
  publish.mockRejectedValueOnce(new Error("private server response"));
  scope = owner.createScope({ selection: () => "selected", createPublisher: () => ({ publish, dispose() {} }) });
  scope.setTools([]);
  scope.setDataReady(true);
  mount(() => scope);
  await expect(scope.prepareSession("native", new AbortController().signal)).rejects.toThrow();
  const notice = await screen.findByRole("alert");
  expect(notice.textContent).toContain(defaultVoiceMessages.contextUnavailable);
  expect(screen.getAllByRole("alert")).toHaveLength(1);
  expect(scope.ready()).toBe(true);
  expect(globalThis.fetch).not.toHaveBeenCalled();
  const retry = screen.getByRole("button", { name: defaultVoiceMessages.retry });
  publish.mockImplementationOnce(() => gate.promise);
  retry.focus();
  fireEvent.click(retry);
  expect(retry).toHaveAttribute("aria-disabled", "true");
  fireEvent.click(retry);
  expect(screen.getByRole("alert")).toBe(notice);
  await vi.waitFor(() => expect(publish).toHaveBeenCalledTimes(2));
  gate.resolve();
  await waitFor(() => expect(screen.queryByRole("alert")).toBeNull());
  expect(globalThis.fetch).not.toHaveBeenCalled();
  expect(warning).toHaveBeenCalledExactlyOnceWith("Voice context operation failed", {
    operation: "publish",
    failure: "request",
  });
});

it("words a context timeout with its cause and a concurrent update as its own problem", async () => {
  window.history.replaceState({}, "", "/?goModeHost=1");
  vi.spyOn(console, "warn").mockImplementation(() => {});
  const publish = vi.fn(async () => {});
  publish.mockRejectedValueOnce(new DOMException("late", "TimeoutError"));
  publish.mockRejectedValueOnce(new FrontendVoiceContextConflict());
  scope = owner.createScope({ selection: () => "selected", createPublisher: () => ({ publish, dispose() {} }) });
  scope.setTools([]);
  scope.setDataReady(true);
  mount(() => scope);
  await expect(scope.prepareSession("native", new AbortController().signal)).rejects.toThrow();
  await waitFor(() =>
    expect(voiceIssues.problem("context")).toEqual({
      action: "contextUnavailable",
      cause: describeCause("timeout", null),
    }),
  );
  fireEvent.click(screen.getByRole("button", { name: defaultVoiceMessages.retry }));
  await waitFor(() => expect(voiceIssues.problem("context")).toEqual({ action: "contextChanged", cause: null }));
});

it("lists setup and context problems together before the runtime loads, and hands them to the overlay", async () => {
  const errors = vi.spyOn(console, "error").mockImplementation(() => {});
  const publish = vi.fn(async () => {});
  publish.mockRejectedValueOnce(new Error("private server response"));
  scope = owner.createScope({ selection: () => "selected", createPublisher: () => ({ publish, dispose() {} }) });
  scope.setTools([]);
  scope.setDataReady(true);
  const fetch = vi.fn<typeof globalThis.fetch>().mockRejectedValueOnce(new TypeError("Failed to fetch"));
  fetch.mockImplementation(async (url) =>
    String(url).endsWith("/gomode.json") ? Response.json(manifest) : Response.json({ choices: [], defaults: [] }),
  );
  globalThis.fetch = fetch;
  const warning = vi.spyOn(console, "warn").mockImplementation(() => {});
  mount(() => scope);
  await expect(scope.prepareSession("browser", new AbortController().signal)).rejects.toThrow();
  const items = () => screen.queryAllByRole("listitem").map((item) => item.textContent);
  await waitFor(() => expect(items()).toHaveLength(2));
  expect(items()).toEqual(
    expect.arrayContaining([
      `${defaultVoiceMessages.contextUnavailable}Retry`,
      expect.stringMatching(new RegExp(`^${defaultVoiceMessages.setupFailed}.*Retry$`)),
    ]),
  );
  expect(screen.getAllByRole("alert")).toHaveLength(1);
  expect(screen.queryByRole("button", { name: defaultVoiceMessages.connect })).toBeNull();
  const retrySetup = screen
    .getAllByRole("listitem")
    .find((item) => item.textContent?.startsWith(defaultVoiceMessages.setupFailed));
  fireEvent.click(within(retrySetup!).getByRole("button", { name: defaultVoiceMessages.retry }));
  await screen.findByTestId("voice-runtime");
  // The overlay lists the remaining context problem, and the shell's list is gone.
  expect(screen.getByRole("button", { name: defaultVoiceMessages.connect })).toBeInTheDocument();
  expect(screen.getAllByRole("alert")).toHaveLength(1);
  expect(screen.getByRole("alert")).toHaveTextContent(defaultVoiceMessages.contextUnavailable);
  expect(screen.queryByText(defaultVoiceMessages.setupFailed, { exact: false })).toBeNull();
  expect(errors).toHaveBeenCalledExactlyOnceWith("Voice setup failed", expect.any(Error));
  expect(warning).toHaveBeenCalledExactlyOnceWith("Voice context operation failed", {
    operation: "publish",
    failure: "request",
  });
});

it("words a setup network failure in the host's current catalog and restores focus after the X", async () => {
  const errors = vi.spyOn(console, "error").mockImplementation(() => {});
  globalThis.fetch = vi.fn<typeof globalThis.fetch>().mockRejectedValue(new TypeError("Failed to fetch"));
  scope.setTools([]);
  scope.setDataReady(true);
  const [catalog, setCatalog] = createSignal<VoiceMessages>(defaultVoiceMessages);
  mount(() => scope, { messages: catalog });
  expect(await screen.findByRole("alert")).toHaveTextContent(defaultVoiceMessages.errorNetwork);
  setCatalog(germanVoiceMessages);
  expect(screen.getByRole("alert")).toHaveTextContent(germanVoiceMessages.setupFailed);
  expect(screen.getByRole("alert")).toHaveTextContent(germanVoiceMessages.errorNetwork);
  expect(screen.getByRole("alert")).not.toHaveTextContent("Failed to fetch");
  const link = screen.getByRole("link", { name: "Native mode" });
  link.focus();
  screen.getByRole("button", { name: germanVoiceMessages.dismissErrors }).focus();
  fireEvent.click(screen.getByRole("button", { name: germanVoiceMessages.dismissErrors }));
  expect(screen.queryByRole("alert")).toBeNull();
  expect(link).toHaveFocus();
  expect(errors).toHaveBeenCalledExactlyOnceWith("Voice setup failed", expect.any(Error));
});
