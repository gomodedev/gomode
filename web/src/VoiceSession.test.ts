// Tests for the browser voice gateway session manager.

import { readFileSync } from "node:fs";
import { ok } from "node:assert/strict";
import { afterEach, beforeEach, describe, it } from "node:test";
import { createEffect, createRoot } from "solid-js";
import { expect, vi } from "../tests/expect";
import { createVoiceSession, silentChime, silentThinking } from "../tests/voice-session";
import { FakeMicrophoneContext, microphoneFrames } from "../tests/microphone-audio";

import {
  buildRecoveryContext,
  MAX_RECOVERY_CONTEXT_CHARS,
  summarizeSDPCandidates,
  configureVoiceGateway,
  voiceToolDeclarations,
} from "./VoiceSession";
import {
  captureFrontendVoiceTools,
  createFrontendPreparationClient,
  type FrontendVoiceToolContext,
} from "./FrontendVoiceTools";
import { mcpClient } from "./McpClient";
import { voiceProblem } from "./VoiceIssues";
import { FakeRecognition, fakeSynthesis, installBrowserSpeech } from "../tests/browser-speech";

// MCP calls are spied on; gateway signaling is exercised through fetch.
const mcpMocks = {
  mcpListModelResources: vi.spyOn(mcpClient, "listModelResources"),
  mcpCallTool: vi.spyOn(mcpClient, "callTool"),
  mcpListTools: vi.spyOn(mcpClient, "listTools"),
  mcpReadTextResource: vi.spyOn(mcpClient, "readTextResource"),
  mcpServerInstructions: vi.spyOn(mcpClient, "serverInstructions"),
};
import {
  MessageKindError,
  MessageKindPeerAnswer,
  MessageKindPeerOffer,
  MessageKindPeerPlan,
  MessageKindSessionReady,
  MessageKindToolCall,
  MessageKindTurnStatus,
  TurnStateIdle,
  TurnStateThinking,
  type SessionSetup,
} from "../../sdk/voicegateway/ts/v3/types.gen";

/** A data channel whose test opens it and delivers its messages. */
class FakeDataChannel {
  binaryType: BinaryType = "blob";
  readyState: RTCDataChannelState = "connecting";
  onopen: (() => void) | null = null;
  onmessage: ((evt: MessageEvent<string | ArrayBuffer>) => void) | null = null;
  readonly send = vi.fn((_data: string) => {});

  constructor(
    readonly label: string,
    readonly init?: RTCDataChannelInit,
  ) {}

  open(): void {
    this.readyState = "open";
    this.onopen?.();
  }

  message(data: string | ArrayBuffer): void {
    this.onmessage?.(new MessageEvent("message", { data }));
  }
}

class FakePeerConnection extends EventTarget {
  readonly sender = { track: { kind: "audio" }, replaceTrack: vi.fn(async (_track: MediaStreamTrack) => {}) };
  readonly addedTracks: MediaStreamTrack[] = [];

  getSenders() {
    return [this.sender];
  }
  static completeICE = true;
  static reflexiveCandidateDelayMs: number | null = null;
  static last: FakePeerConnection | null = null;
  static instances: FakePeerConnection[] = [];

  connectionState: RTCPeerConnectionState = "new";
  iceConnectionState: RTCIceConnectionState = "new";
  iceGatheringState: RTCIceGatheringState = "new";
  localDescription: RTCSessionDescription | null = null;
  readonly remoteDescriptions: RTCSessionDescriptionInit[] = [];
  oniceconnectionstatechange: ((this: RTCPeerConnection, ev: Event) => unknown) | null = null;
  ontrack: ((this: RTCPeerConnection, ev: RTCTrackEvent) => unknown) | null = null;
  ondatachannel: ((ev: RTCDataChannelEvent) => unknown) | null = null;

  constructor(readonly configuration?: RTCConfiguration) {
    super();
    FakePeerConnection.last = this;
    FakePeerConnection.instances.push(this);
  }

  readonly addTransceiver = vi.fn();
  readonly dataChannels: string[] = [];
  readonly channels: FakeDataChannel[] = [];
  /** The inbound-rtp audio statistics the receiver reports, null before any arrive. */
  inbound: Record<string, unknown> | null = null;

  createDataChannel(label: string, init?: RTCDataChannelInit): RTCDataChannel {
    this.dataChannels.push(label);
    const dc = new FakeDataChannel(label, init);
    this.channels.push(dc);
    return dc as unknown as RTCDataChannel;
  }

  /** The remote end opens a channel. */
  remoteChannel(label: string): FakeDataChannel {
    const dc = new FakeDataChannel(label);
    this.ondatachannel?.({ channel: dc } as unknown as RTCDataChannelEvent);
    return dc;
  }

  getReceivers() {
    return [
      {
        track: { kind: "audio" },
        getStats: async () => new Map(this.inbound === null ? [] : [["inbound", this.inbound]]),
      },
    ];
  }

  addTrack(track: MediaStreamTrack): void {
    this.addedTracks.push(track);
  }

  createOffer(): Promise<RTCSessionDescriptionInit> {
    return Promise.resolve({ type: "offer", sdp: "initial-offer" });
  }

  setLocalDescription(): Promise<void> {
    if (this.remoteDescriptions.at(-1)?.type === "offer") {
      this.localDescription = { type: "answer", sdp: "renegotiated-answer" } as RTCSessionDescription;
      return Promise.resolve();
    }
    this.iceGatheringState = "gathering";
    this.localDescription = { type: "offer", sdp: "initial-offer" } as RTCSessionDescription;
    queueMicrotask(() => {
      this.localDescription = {
        type: "offer",
        sdp: "v=0\r\na=candidate:1 1 udp 2130706431 192.0.2.2 50000 typ host\r\n",
      } as RTCSessionDescription;
      const candidateEvent = new Event("icecandidate");
      Object.defineProperty(candidateEvent, "candidate", {
        value: { candidate: "candidate:1 1 udp 2130706431 192.0.2.2 50000 typ host" },
      });
      this.dispatchEvent(candidateEvent);
      if (FakePeerConnection.reflexiveCandidateDelayMs !== null) {
        window.setTimeout(() => {
          this.localDescription = {
            type: "offer",
            sdp: "v=0\r\na=candidate:1 1 udp 2130706431 192.0.2.2 50000 typ host\r\na=candidate:2 1 udp 1694498815 203.0.113.2 50000 typ srflx raddr 192.0.2.2 rport 50000\r\n",
          } as RTCSessionDescription;
          const reflexiveCandidateEvent = new Event("icecandidate");
          Object.defineProperty(reflexiveCandidateEvent, "candidate", {
            value: {
              candidate: "candidate:2 1 udp 1694498815 203.0.113.2 50000 typ srflx raddr 192.0.2.2 rport 50000",
            },
          });
          this.dispatchEvent(reflexiveCandidateEvent);
        }, FakePeerConnection.reflexiveCandidateDelayMs);
      }
      if (FakePeerConnection.completeICE) {
        this.iceGatheringState = "complete";
        this.dispatchEvent(new Event("icegatheringstatechange"));
      }
    });
    return Promise.resolve();
  }

  setRemoteDescription(desc: RTCSessionDescriptionInit): Promise<void> {
    this.remoteDescriptions.push(desc);
    return Promise.resolve();
  }

  close(): void {}
}

/**
 * A control WebSocket whose fake gateway negotiates media: it answers session.setup on a webrtc
 * ticket with peer.plan and peer.offer with peer.answer. Tests open it and deliver other messages.
 */
class FakeControlSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static instances: FakeControlSocket[] = [];
  static plans = 0;
  readonly send = vi.fn((text: string) => this.gateway(text));
  readonly close = vi.fn((_code?: number, _reason?: string) => {
    this.readyState = FakeControlSocket.CLOSED;
  });
  readyState: number = FakeControlSocket.OPEN;
  onclose: ((event: CloseEvent) => void) | null = null;
  onmessage: ((event: MessageEvent<unknown>) => void) | null = null;
  private openHandler: (() => void) | null = null;
  private opened = false;

  /** The connection opens on the next microtask; a test that calls onopen first opens it earlier, once. */
  get onopen(): (() => void) | null {
    return this.openHandler === null ? null : () => this.open();
  }
  set onopen(handler: (() => void) | null) {
    this.openHandler = handler;
    queueMicrotask(() => this.open());
  }

  private open(): void {
    if (this.opened || this.readyState !== FakeControlSocket.OPEN) return;
    this.opened = true;
    this.openHandler?.();
  }

  constructor(
    readonly url: URL,
    readonly protocols: string[],
  ) {
    FakeControlSocket.instances.push(this);
  }

  get transport(): string | undefined {
    const ticket = this.protocols
      .find((protocol) => protocol.startsWith("gomode.ticket."))
      ?.slice("gomode.ticket.".length);
    return ticketRequests.find((request) => request.ticket === ticket)?.body.transport;
  }

  /** The messages the client sent, decoded. */
  sentMessages(): Array<{ kind: string } & Record<string, unknown>> {
    return this.send.mock.calls.map(([text]) => JSON.parse(text) as { kind: string } & Record<string, unknown>);
  }

  receive(value: unknown): void {
    this.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
  }

  /** The connection drops with the close code the browser reports; 1006 without a peer close frame. */
  drop(code: number): void {
    this.readyState = FakeControlSocket.CLOSED;
    this.onclose?.(new CloseEvent("close", { code }));
  }

  private gateway(text: string): void {
    const msg = JSON.parse(text) as { kind: string; planID?: string };
    if (msg.kind === "session.setup" && this.transport === "webrtc")
      queueMicrotask(() =>
        this.receive({
          kind: MessageKindPeerPlan,
          id: `plan-${++FakeControlSocket.plans}`,
          ...(providerMedia
            ? { remote: "provider", dataChannels: [{ label: "events", relay: true }] }
            : { remote: "gateway" }),
          ...(planICEServers === null ? {} : { iceServers: [{ urls: planICEServers }] }),
        }),
      );
    if (msg.kind === MessageKindPeerOffer)
      queueMicrotask(() => this.receive({ kind: MessageKindPeerAnswer, planID: msg.planID, sdp: "answer-sdp" }));
  }
}

function dispatchToolCall(channel: FakeControlSocket | undefined, id: string, name: string): void {
  channel?.onmessage?.(
    new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindToolCall, id, name, args: {} }) }),
  );
}

function deferred<T>() {
  let resolve: (value: T) => void = () => {
    throw new Error("Deferred promise was not initialized");
  };
  let reject: (reason: unknown) => void = () => {
    throw new Error("Deferred promise was not initialized");
  };
  const promise = new Promise<T>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise;
    reject = rejectPromise;
  });
  return { promise, resolve, reject };
}

function outgoingMicrophoneTrack(): MediaStreamTrack | undefined {
  return [...FakeMicrophoneContext.instances]
    .reverse()
    .find((context) => context.destinations.length > 0)
    ?.destinations.at(-1)
    ?.stream.getAudioTracks()[0];
}

const originalFetch = globalThis.fetch;
interface TicketRequest {
  url: string;
  authorization: string | null;
  body: { choiceID?: string; transport: string; service?: unknown };
  ticket: string;
}
let ticketRequests: TicketRequest[] = [];
/** Holds the next ticket response, so tests can end the session while it is pending. */
let ticketResponse: Promise<void> | null = null;
let offeredVoices: string[] | null = null;
let planICEServers: string[] | null = null;
/** The fake gateway plans media with the provider as remote. */
let providerMedia = false;
let mixedSpeech = false;
let independentSpeech = false;

function serviceToken(subject: string, serial: number): string {
  const claims = {
    serviceKind: "example",
    serviceInstanceID: "home",
    backendOrigin: "https://service.example.com",
    sub: subject,
  };
  return `${btoa(JSON.stringify(claims)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "")}.${serial}`;
}

afterEach(() => {
  globalThis.fetch = originalFetch;
});

beforeEach(() => {
  vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(() => {});
  localStorage.clear();
  ticketRequests = [];
  ticketResponse = null;
  offeredVoices = null;
  planICEServers = null;
  providerMedia = false;
  mixedSpeech = false;
  independentSpeech = false;
  globalThis.fetch = async (input, init) => {
    const url = String(input);
    const authorization = new Headers(init?.headers).get("Authorization");
    if (url.endsWith("/voice/choices"))
      return new Response(
        JSON.stringify({
          choices: [
            {
              id: "gemini",
              label: "Gemini Live",
              transports: ["webrtc", "text"],
              ...(independentSpeech ? { composable: true } : {}),
              ...(offeredVoices === null ? {} : { voices: offeredVoices.map((name) => ({ name })) }),
              ...(mixedSpeech
                ? {
                    speechModes: [
                      { input: "gateway", output: "gateway" },
                      { input: "gateway", output: "client" },
                      { input: "client", output: "gateway" },
                      { input: "client", output: "client" },
                    ],
                  }
                : {}),
            },
          ],
          ...(independentSpeech
            ? {
                recognitionModels: [
                  { id: "asr-a", label: "ASR A" },
                  { id: "asr-b", label: "ASR B" },
                ],
                synthesisModels: [
                  { id: "tts-a", label: "TTS A" },
                  {
                    id: "tts-b",
                    label: "TTS B",
                    voices: [
                      { name: "French", language: "fr" },
                      { name: "Luna", language: "en" },
                    ],
                  },
                ],
              }
            : {}),
          defaults: [
            { transport: "webrtc", id: "gemini" },
            { transport: "text", id: "gemini" },
          ],
        }),
      );
    if (url.endsWith("/voice/session/ticket")) {
      const ticket = `ticket-${ticketRequests.length + 1}`;
      ticketRequests.push({
        url,
        authorization,
        body: JSON.parse(String(init?.body)) as TicketRequest["body"],
        ticket,
      });
      if (ticketResponse !== null) await ticketResponse;
      return new Response(JSON.stringify({ ticket }));
    }
    throw new Error(`unexpected gateway request ${url}`);
  };
  configureVoiceGateway("/", null);
  FakePeerConnection.completeICE = true;
  FakePeerConnection.reflexiveCandidateDelayMs = null;
  FakePeerConnection.last = null;
  FakePeerConnection.instances = [];
  FakeControlSocket.instances = [];
  FakeControlSocket.plans = 0;
  mcpMocks.mcpCallTool.mockReset();
  mcpMocks.mcpListTools.mockReset();
  mcpMocks.mcpListTools.mockResolvedValue([]);
  mcpMocks.mcpListModelResources.mockResolvedValue({
    resources: [
      { uri: "fixture://context", name: "context" },
      { uri: "fixture://catalog", name: "catalog" },
    ],
    notifications: false,
  });
  mcpMocks.mcpReadTextResource.mockReset();
  mcpMocks.mcpReadTextResource.mockResolvedValue('{"items":[]}');
  mcpMocks.mcpServerInstructions.mockReset();
  mcpMocks.mcpServerInstructions.mockResolvedValue("instructions");
  vi.stubGlobal("RTCPeerConnection", FakePeerConnection as unknown as typeof RTCPeerConnection);
  vi.stubGlobal("WebSocket", FakeControlSocket as unknown as typeof WebSocket);
  vi.stubGlobal("AudioContext", FakeMicrophoneContext as unknown as typeof AudioContext);
  vi.stubGlobal(
    "requestAnimationFrame",
    vi.fn(() => 1),
  );
  Object.defineProperty(navigator, "mediaDevices", {
    configurable: true,
    value: {
      enumerateDevices: vi.fn(async () => []),
      getUserMedia: vi.fn(async () => ({
        getAudioTracks: () => [{}],
        getTracks: () => [],
      })),
    },
  });
});

describe("VoiceSession", () => {
  for (const native of [true, false]) {
    it(`prepares real audio for the cold restored ${native ? "native" : "browser"} setup`, async () => {
      const restore = installBrowserSpeech("Chrome desktop");
      configureVoiceGateway("https://unrelated.example", null);
      const chime = { prepare: vi.fn(), play: vi.fn() };
      const thinking = { prepare: vi.fn(), setThinking: vi.fn() };
      const session = createVoiceSession({ chime, thinking });
      session.setState((s) => ({
        ...s,
        speechInput: native ? "client" : "gateway",
        speechOutput: native ? "client" : "gateway",
      }));
      configureVoiceGateway("https://cold.example", null);
      localStorage.setItem(
        "gomode.voiceSetup.https://cold.example",
        JSON.stringify({
          mode: native ? "all-in-one" : "parts",
          nativeChoiceID: "native",
          partsChoiceID: "parts",
          partsInput: "client",
          partsOutput: "client",
          recognitionModelID: null,
          synthesisModelID: null,
        }),
      );
      const meter = vi.spyOn(session, "enableMicrophoneMeter").mockResolvedValue();
      const catalog = deferred<Response>();
      const requested = deferred<void>();
      let requests = 0;
      globalThis.fetch = async () => {
        requests++;
        requested.resolve();
        return catalog.promise;
      };
      try {
        // This is the overlay's synchronous user-gesture path, before enumeration.
        session.prepareAudio();
        expect(session.speech).toEqual({ input: native ? "gateway" : "client", output: native ? "gateway" : "client" });
        expect(chime.prepare).toHaveBeenCalledOnce();
        expect(thinking.prepare).toHaveBeenCalledTimes(native ? 0 : 1);
        session.setState((s) => ({
          ...s,
          speechInput: native ? "client" : "gateway",
          speechOutput: native ? "client" : "gateway",
        }));
        const prepareAudio = session.prepareAudio;
        const prepare = vi.spyOn(session, "prepareAudio").mockImplementation(() => {
          expect(session.speech).toEqual({
            input: native ? "gateway" : "client",
            output: native ? "gateway" : "client",
          });
          prepareAudio.call(session);
        });
        const connecting = session.connect();
        expect(prepare).toHaveBeenCalledOnce();
        expect(thinking.prepare).toHaveBeenCalledTimes(native ? 0 : 2);
        await requested.promise;
        expect(requests).toBe(1);
        session.disconnect();
        catalog.resolve(new Response(JSON.stringify({ choices: [], defaults: [] })));
        await connecting;
        prepare.mockRestore();
      } finally {
        session.disconnect();
        meter.mockRestore();
        restore();
      }
    });
  }

  it("restores saved native and mixed setups on cold connect ahead of delayed settings discovery", async () => {
    const restore = installBrowserSpeech("Chrome desktop");
    const catalog = {
      choices: [
        { id: "native", label: "Gemini Live", transports: ["webrtc"], voices: [{ name: "Kore" }] },
        {
          id: "parts",
          label: "Language model",
          composable: true,
          transports: ["text", "webrtc"],
          speechModes: [
            { input: "gateway", output: "gateway" },
            { input: "gateway", output: "client" },
            { input: "client", output: "gateway" },
            { input: "client", output: "client" },
          ],
        },
      ],
      recognitionModels: [{ id: "asr", label: "Whisper" }],
      synthesisModels: [{ id: "tts", label: "Kokoro" }],
      defaults: [
        { transport: "webrtc", id: "native" },
        { transport: "text", id: "parts" },
      ],
    };
    const signaling = globalThis.fetch;
    try {
      for (const native of [true, false]) {
        localStorage.clear();
        configureVoiceGateway("https://voice.example", null);
        globalThis.fetch = async (input, init) =>
          String(input).endsWith("/voice/choices") ? new Response(JSON.stringify(catalog)) : signaling(input, init);
        const saved = createVoiceSession();
        await saved.loadVoiceChoices();
        if (native) {
          saved.selectSetupMode("all-in-one");
          saved.selectSpeakingVoice("Kore");
        } else {
          saved.selectSetupMode("parts");
          saved.selectSpeechStage("output", "client", null);
        }
        saved.disconnect();
        // Construction happened before the host configured this gateway.
        configureVoiceGateway("https://unrelated.example", null);
        const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
        configureVoiceGateway("https://voice.example", null);
        let finishSettings!: (response: Response) => void;
        let finishConnection!: (response: Response) => void;
        let requests = 0;
        globalThis.fetch = async (input, init) => {
          if (!String(input).endsWith("/voice/choices")) return signaling(input, init);
          requests++;
          return new Promise<Response>((resolve) => {
            if (requests === 1) finishSettings = resolve;
            else finishConnection = resolve;
          });
        };
        try {
          const settings = session.loadVoiceChoices();
          const connection = session.connect();
          await vi.waitFor(() => expect(requests).toBe(2));
          expect(session.state.setupMode).toBe(native ? "all-in-one" : "parts");
          expect(session.speech).toEqual({ input: "gateway", output: native ? "gateway" : "client" });
          expect(session.transport).toBe("webrtc");
          // External changes during admission cannot replace the captured setup.
          const key = "gomode.voiceSetup.https://voice.example";
          const preference = JSON.parse(localStorage.getItem(key)!);
          preference.mode = native ? "parts" : "all-in-one";
          localStorage.setItem(key, JSON.stringify(preference));
          finishConnection(new Response(JSON.stringify(catalog)));
          await connection;
          expect(session.issues.problem("connection")).toBeNull();
          const channel = FakeControlSocket.instances.at(-1)!;
          channel.onopen?.();
          const start = JSON.parse(channel.send.mock.calls[0]![0] as string);
          expect(start).toMatchObject({
            speech: { input: "gateway", output: native ? "gateway" : "client" },
          });
          expect(ticketRequests.at(-1)!.body).toMatchObject({ choiceID: native ? "native" : "parts" });
          if (native) expect(start.voice).toMatchObject({ name: "Kore" });
          else {
            expect(start.recognitionModelID).toBe("asr");
            expect(start).not.toHaveProperty("synthesisModelID");
          }
          finishSettings(new Response(JSON.stringify({ ...catalog, choices: [catalog.choices[0]] })));
          await settings;
          expect(session.state.setupMode).toBe(native ? "all-in-one" : "parts");
          expect(session.state.choiceIDs.webrtc).toBe(native ? "native" : "parts");
          expect(session.state.choices).toHaveLength(2);
        } finally {
          session.disconnect();
        }
      }
    } finally {
      restore();
    }
  });

  it("pins independent stages through reconnect and omits client-owned stage IDs", async () => {
    const restore = installBrowserSpeech("Chrome desktop");
    configureVoiceGateway("https://voice.example", null);
    independentSpeech = true;
    mixedSpeech = true;
    try {
      for (const [input, output] of [
        ["gateway", "gateway"],
        ["gateway", "client"],
        ["client", "gateway"],
      ] as const) {
        const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
        try {
          session.selectSpeechInput(input);
          session.selectSpeechOutput(output);
          await session.loadVoiceChoices();
          if (input === "gateway") session.selectSpeechModel("input", "asr-b");
          if (output === "gateway") {
            session.selectSpeechModel("output", "tts-b");
            expect(session.speakingVoices).toEqual(["Luna"]);
            session.selectSpeakingVoice("Luna");
          }
          await session.connect();
          const channel = FakeControlSocket.instances.at(-1)!;
          channel.onopen?.();
          const expected = {
            ...(input === "gateway" ? { recognitionModelID: "asr-b" } : {}),
            ...(output === "gateway" ? { synthesisModelID: "tts-b", voice: { name: "Luna" } } : {}),
          };
          expect(JSON.parse(channel.send.mock.calls[0]![0] as string)).toMatchObject(expected);
          if (input === "client")
            expect(JSON.parse(channel.send.mock.calls[0]![0] as string)).not.toHaveProperty("recognitionModelID");
          if (output === "client") {
            expect(JSON.parse(channel.send.mock.calls[0]![0] as string)).not.toHaveProperty("synthesisModelID");
            expect(JSON.parse(channel.send.mock.calls[0]![0] as string)).not.toHaveProperty("voice.name");
          }
          channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
          localStorage.setItem("gomode.voiceSpeechModel.https://voice.example.input", "asr-a");
          localStorage.setItem("gomode.voiceSpeechModel.https://voice.example.output", "tts-a");
          const offers = ticketRequests.length;
          vi.useFakeTimers();
          await failMedia(session);
          await vi.waitFor(() => expect(ticketRequests.length).toBe(offers + 1));
          const replacement = FakeControlSocket.instances.at(-1)!;
          replacement.onopen?.();
          expect(JSON.parse(replacement.send.mock.calls[0]![0] as string)).toMatchObject(expected);
        } finally {
          session.disconnect();
          vi.useRealTimers();
        }
      }
    } finally {
      restore();
    }
  });

  it("uses the first recognition model for a withdrawn saved one without saving it", async () => {
    configureVoiceGateway("https://voice.example", null);
    independentSpeech = true;
    mixedSpeech = true;
    localStorage.setItem("gomode.voiceSpeechModel.https://voice.example.input", "removed");
    const session = createVoiceSession();
    try {
      await session.connect();
      expect(session.issues.problem("connection")).toBeNull();
      const channel = FakeControlSocket.instances.at(-1)!;
      channel.onopen?.();
      expect(JSON.parse(channel.send.mock.calls[0]![0] as string)).toMatchObject({ recognitionModelID: "asr-a" });
      expect(localStorage.getItem("gomode.voiceSpeechModel.https://voice.example.input")).toBe("removed");
    } finally {
      session.disconnect();
    }
  });

  it("fails recovery when the gateway withdraws the session's speech model", async () => {
    configureVoiceGateway("https://voice.example", null);
    independentSpeech = true;
    mixedSpeech = true;
    const session = createVoiceSession({ chime: silentChime() });
    try {
      await session.loadVoiceChoices();
      session.selectSpeechModel("input", "asr-b");
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1)!;
      channel.onopen?.();
      channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
      const gatewayFetch = globalThis.fetch;
      globalThis.fetch = async (input, init) => {
        const response = await gatewayFetch(input, init);
        if (!String(input).endsWith("/voice/choices")) return response;
        const catalog = await response.json();
        return new Response(JSON.stringify({ ...catalog, recognitionModels: [{ id: "asr-a", label: "ASR A" }] }));
      };
      vi.useFakeTimers();
      await failMedia(session);
      await vi.waitFor(() => expect(session.issues.problem("choices")?.action).toBe("sessionModelUnavailable"));
      expect(ticketRequests).toHaveLength(1);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("uses gateway recognition with browser TTS without requiring browser recognition", async () => {
    const restore = installBrowserSpeech("Firefox/150");
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    mixedSpeech = true;
    const remoteAudio = vi.fn();
    vi.stubGlobal("Audio", remoteAudio);
    try {
      session.selectSpeechOutput("client");
      await session.connect();
      expect(session.issues.problem("connection")).toBeNull();
      const pc = FakePeerConnection.last!;
      const channel = FakeControlSocket.instances.at(-1)!;
      const message = (value: unknown) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
      channel.onopen?.();
      expect(JSON.parse(channel.send.mock.calls[0]![0] as string).speech).toEqual({
        input: "gateway",
        output: "client",
      });
      expect(pc.addedTracks).toHaveLength(1);
      pc.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
      expect(remoteAudio).not.toHaveBeenCalled();
      message({ kind: "session.ready" });
      message({ kind: "transcript.draft", id: "draft", text: "Question" });
      expect(session.state.transcriptDraft).toEqual({ id: "draft", text: "Question" });
      message({ kind: "transcript.delta", speaker: "user", draft_id: "draft", text: "Question?" });
      expect(session.state.transcript.at(-1)?.text).toBe("Question?");
      message({ kind: "turn.status", state: "thinking" });
      message({ kind: "assistant.text.delta", text: "An answer." });
      message({ kind: "turn.status", state: "idle" });
      expect(fakeSynthesis.spoken.at(-1)?.text).toBe("An answer.");
      expect(session.state.speaking).toBe(true);
      expect(FakeRecognition.instances).toHaveLength(0);
      const cancel = vi.spyOn(fakeSynthesis, "cancel");
      // The gateway's new VAD onset must stop playback even after generation is idle.
      message({ kind: "interrupted" });
      expect(cancel).toHaveBeenCalled();
      expect(session.state.speaking).toBe(false);
      message({ kind: "transcript.delta", speaker: "user", text: "Next question" });
      message({ kind: "turn.status", state: "thinking" });
      message({ kind: "assistant.text.delta", text: "Next answer." });
      message({ kind: "turn.status", state: "idle" });
      expect(fakeSynthesis.spoken.at(-1)?.text).toBe("Next answer.");
      fakeSynthesis.complete();
      expect(session.state.speaking).toBe(false);
    } finally {
      session.disconnect();
      restore();
    }
  });

  it("reads a complete long browser reply over RTC at playback speed before releasing mute-once", async () => {
    const restore = installBrowserSpeech("Firefox/150");
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    mixedSpeech = true;
    try {
      session.selectSpeechOutput("client");
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1)!;
      const message = (value: unknown) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
      channel.onopen?.();
      message({ kind: "session.ready" });
      message({ kind: "turn.status", state: "thinking" });
      session.setMicrophoneMode("muteOnce");
      session.setServiceContext(new Map([["test://context", "Deferred notice"]]));
      const sentences = Array.from({ length: 200 }, (_, index) => `Sentence ${index} ${"word ".repeat(20)}ends.`);
      message({ kind: "assistant.text.delta", text: sentences.join(" ") + " " });
      message({ kind: "turn.status", state: "idle" });
      expect(session.issues.problem("connection")).toBeNull();
      expect(fakeSynthesis.spoken).toHaveLength(1);
      for (const sentence of sentences) {
        expect(session.state.microphoneMode).toBe("muteOnce");
        expect(fakeSynthesis.spoken.at(-1)?.text).toBe(sentence);
        fakeSynthesis.complete();
      }
      expect(fakeSynthesis.spoken.map((entry) => entry.text)).toEqual(sentences);
      expect(session.state.microphoneMode).toBe("listening");
      expect(session.state.speaking).toBe(false);
      expect(channel.send.mock.calls.some(([text]) => (text as string).includes("Deferred notice"))).toBe(true);
    } finally {
      session.disconnect();
      restore();
    }
  });

  it("retains delayed browser speech ownership after idle and cancels it on a new microphone onset", async () => {
    const restore = installBrowserSpeech("Firefox/150");
    localStorage.setItem("gomode.browserVoiceURI", "chosen");
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    mixedSpeech = true;
    try {
      session.selectSpeechOutput("client");
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1)!;
      const message = (value: unknown) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
      channel.onopen?.();
      message({ kind: "session.ready" });
      session.setMicrophoneMode("muteOnce");
      message({ kind: "assistant.text.delta", text: "Waiting for voices." });
      expect(fakeSynthesis.spoken).toHaveLength(0);
      session.setServiceContext(new Map([["test://context", "Deferred notification"]]));
      message({ kind: "turn.status", state: "idle" });
      expect(session.state.microphoneMode).toBe("muteOnce");
      expect(session.state.speaking).toBe(true);
      expect(channel.send.mock.calls.some(([text]) => JSON.parse(text as string).kind === "context.update")).toBe(
        false,
      );
      session.setMicrophoneMode("listening");
      message({ kind: "interrupted" });
      expect(session.state.speaking).toBe(false);
      fakeSynthesis.voices = [{ voiceURI: "chosen", name: "Chosen", lang: "en-US" } as SpeechSynthesisVoice];
      fakeSynthesis.dispatchEvent(new Event("voiceschanged"));
      expect(fakeSynthesis.spoken).toHaveLength(0);
      expect(session.issues.problem("connection")).toBeNull();
      message({ kind: "assistant.text.delta", text: "Replacement answer." });
      message({ kind: "turn.status", state: "idle" });
      expect(fakeSynthesis.spoken.at(-1)?.text).toBe("Replacement answer.");
      expect(session.state.speaking).toBe(true);
      fakeSynthesis.complete();
      expect(session.state.speaking).toBe(false);
    } finally {
      session.disconnect();
      restore();
    }
  });

  it("uses browser recognition with gateway speech and cancels remote playback without losing tools", async () => {
    const restore = installBrowserSpeech("Chrome desktop");
    Reflect.deleteProperty(window, "speechSynthesis");
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    mixedSpeech = true;
    vi.stubGlobal("Audio", window.Audio);
    vi.spyOn(HTMLMediaElement.prototype, "play").mockResolvedValue();
    let audio: HTMLAudioElement | null = null;
    const create = window.Audio;
    // This mock must be constructible.
    // eslint-disable-next-line prefer-arrow-callback
    vi.stubGlobal("Audio", function () {
      audio = new create();
      return audio;
    });
    try {
      session.selectSpeechInput("client");
      await session.connect();
      expect(session.issues.problem("connection")).toBeNull();
      const pc = FakePeerConnection.last!;
      const channel = FakeControlSocket.instances.at(-1)!;
      const message = (value: unknown) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
      channel.onopen?.();
      expect(JSON.parse(channel.send.mock.calls[0]![0] as string).speech).toEqual({
        input: "client",
        output: "gateway",
      });
      expect(pc.addedTracks).toHaveLength(0);
      expect(pc.addTransceiver).toHaveBeenCalledWith("audio", { direction: "recvonly" });
      pc.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
      message({ kind: "session.ready" });
      message({ kind: "turn.status", state: "idle" });
      const recognition = FakeRecognition.instances.at(-1)!;
      expect(recognition).toBeDefined();
      message({ kind: "speech.started", speaker: "assistant" });
      recognition.result([["Interrupt", false]]);
      expect(audio!.muted).toBe(true);
      expect(channel.send.mock.calls.some(([text]) => JSON.parse(text as string).kind === "turn.cancel")).toBe(true);
      const beforeAlert = channel.send.mock.calls.length;
      session.announce("Deferred until recognition commits");
      expect(channel.send).toHaveBeenCalledTimes(beforeAlert);
      message({ kind: "speech.started", speaker: "assistant" });
      expect(session.state.speaking).toBe(false);
      message({ kind: "session.usage", sessionID: "cancelled-session", totals: { outputTokens: 12 } });
      expect(session.state.usage?.totals.outputTokens).toBe(12);
      mcpMocks.mcpCallTool.mockResolvedValue({ structuredContent: {} });
      message({ kind: "tool.call", id: "late-tool", name: "lookup", args: {} });
      await vi.waitFor(() =>
        expect(channel.send.mock.calls.some(([text]) => JSON.parse(text as string).kind === "tool.result")).toBe(true),
      );
      message({ kind: "interrupted" });
      recognition.result([["Interrupt", true]]);
      recognition.end();
      expect(channel.send.mock.calls.slice(-2).map(([text]) => JSON.parse(text as string))).toEqual([
        { kind: "context.update", context: { text: "Deferred until recognition commits" } },
        { kind: "user.message", text: "Interrupt" },
      ]);
      message({ kind: "turn.status", state: "idle" });
      message({ kind: "turn.status", state: "thinking" });
      expect(audio!.muted).toBe(false);
      message({ kind: "speech.started", speaker: "assistant" });
      expect(session.state.speaking).toBe(true);
      expect(fakeSynthesis.spoken).toHaveLength(0);
    } finally {
      session.disconnect();
      vi.mocked(HTMLMediaElement.prototype.pause).mockClear();
      restore();
    }
  });

  it("mutes active browser recognition for a gateway tool continuation and resumes after that reply", async () => {
    const restore = installBrowserSpeech("Chrome desktop");
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    mixedSpeech = true;
    const tool = deferred<{ structuredContent: Record<string, never> }>();
    mcpMocks.mcpCallTool.mockReturnValue(tool.promise);
    try {
      session.selectSpeechInput("client");
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1)!;
      const message = (value: unknown) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
      channel.onopen?.();
      message({ kind: "session.ready" });
      message({ kind: "turn.status", state: "idle" });
      message({ kind: "speech.started", speaker: "assistant" });
      message({ kind: "speech.ended", speaker: "assistant" });
      const recognition = FakeRecognition.instances.at(-1)!;
      expect(session.state.listening).toBe(true);
      expect(recognition.aborted).toBe(false);
      message({ kind: "tool.call", id: "continuation", name: "lookup", args: {} });
      expect(session.state.activeTool).toBe("lookup");
      session.setMicrophoneMode("muteOnce");
      expect(recognition.aborted).toBe(true);
      tool.resolve({ structuredContent: {} });
      await vi.waitFor(() =>
        expect(channel.send.mock.calls.some(([text]) => JSON.parse(text as string).kind === "tool.result")).toBe(true),
      );
      message({ kind: "speech.started", speaker: "assistant" });
      expect(session.state.speaking).toBe(true);
      expect(session.state.listening).toBe(false);
      expect(recognition.aborted).toBe(true);
      const sent = channel.send.mock.calls.length;
      recognition.result([["Do not interrupt", false]]);
      recognition.result([["Do not submit", true]]);
      recognition.end();
      expect(channel.send.mock.calls.length).toBe(sent);
      expect(session.state.microphoneMode).toBe("muteOnce");
      message({ kind: "speech.ended", speaker: "assistant" });
      expect(session.state.microphoneMode).toBe("listening");
      expect(session.state.listening).toBe(true);
      const resumed = FakeRecognition.instances.at(-1)!;
      expect(resumed).not.toBe(recognition);
      resumed.result([["Next question", true]]);
      resumed.end();
      expect(channel.send.mock.calls.slice(sent).map(([text]) => JSON.parse(text as string))).toEqual([
        { kind: "user.message", text: "Next question" },
      ]);
    } finally {
      tool.resolve({ structuredContent: {} });
      session.disconnect();
      restore();
    }
  });

  it("reconnects mixed sessions with the same speech selection and retires old playback callbacks", async () => {
    const restore = installBrowserSpeech("Firefox/150");
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    mixedSpeech = true;
    try {
      session.selectSpeechOutput("client");
      await session.connect();
      const old = FakeControlSocket.instances.at(-1)!;
      old.onopen?.();
      old.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
      vi.useFakeTimers();
      await failMedia(session);
      await vi.waitFor(() => expect(ticketRequests).toHaveLength(2));
      const current = FakeControlSocket.instances.at(-1)!;
      current.onopen?.();
      expect(JSON.parse(current.send.mock.calls[0]![0] as string).speech).toEqual({
        input: "gateway",
        output: "client",
      });
      old.onmessage?.(
        new MessageEvent("message", { data: JSON.stringify({ kind: "assistant.text.delta", text: "Stale answer." }) }),
      );
      expect(fakeSynthesis.spoken).toHaveLength(0);
      expect(session.state.transcript.some((entry) => entry.text.includes("Stale"))).toBe(false);
    } finally {
      session.disconnect();
      vi.useRealTimers();
      restore();
    }
  });

  it("speaks gateway replies with the browser default when the saved browser voice is gone", async () => {
    const restore = installBrowserSpeech("Firefox/150");
    localStorage.setItem("gomode.browserVoiceURI", "missing");
    fakeSynthesis.voices = [{ voiceURI: "other", lang: "en-US" } as SpeechSynthesisVoice];
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    mixedSpeech = true;
    try {
      session.selectSpeechOutput("client");
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1)!;
      channel.onopen?.();
      const message = (value: unknown) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
      message({ kind: "session.ready" });
      message({ kind: "assistant.text.delta", text: "An answer." });
      message({ kind: "turn.status", state: "idle" });
      expect(session.state.connected).toBe(true);
      expect(session.issues.problem("connection")).toBeNull();
      expect(fakeSynthesis.spoken.map((utterance) => utterance.text)).toEqual(["An answer."]);
    } finally {
      session.disconnect();
      restore();
    }
  });

  it("rejects saved browser speech when its platform capability is unavailable before capturing audio", async () => {
    localStorage.setItem("gomode.voiceInput", "client");
    localStorage.setItem("gomode.voiceOutput", "gateway");
    const restore = installBrowserSpeech("Firefox/150");
    const session = createVoiceSession({ chime: silentChime(), thinking: silentThinking() });
    try {
      await session.connect();
      expect(session.issues.problem("connection")?.action).toBe("browserSpeechUnavailable");
      expect(navigator.mediaDevices.getUserMedia).not.toHaveBeenCalled();
    } finally {
      session.disconnect();
      restore();
    }
  });

  it("attenuates the transmitted microphone during replies and restores it after interruption and input replacement", async () => {
    FakeMicrophoneContext.instances = [];
    const session = createVoiceSession();
    try {
      await session.connect();
      readyNow();
      const context = FakeMicrophoneContext.instances.find((context) => context.gains.length > 0);
      expect(context).toBeDefined();
      context!.state = "suspended";
      await session.enableMicrophoneMeter();
      expect(context!.state).toBe("running");
      const gain = context!.gains[0]!;
      expect(gain.gain.value).toBe(1);
      expect(FakePeerConnection.last?.addedTracks[0]).toBe(context!.destinations[0]!.stream.getAudioTracks()[0]);
      const event = (kind: string) =>
        FakeControlSocket.instances
          .at(-1)
          ?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind }) }));
      event("speech.started");
      expect(gain.gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(0.1, 0.03);
      event("speech.started");
      expect(gain.gain.linearRampToValueAtTime).toHaveBeenCalledOnce();
      await session.selectInputDevice("headset");
      const replacement = context!.gains.at(-1)!;
      expect(replacement.gain.value).toBeLessThanOrEqual(0.1);
      session.setMicrophoneMode("muted");
      expect(outgoingMicrophoneTrack()?.enabled).toBe(false);
      event("interrupted");
      expect(replacement.gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(1, 0.1);
      expect(outgoingMicrophoneTrack()?.enabled).toBe(false);
      session.setMicrophoneMode("listening");
      expect(outgoingMicrophoneTrack()?.enabled).toBe(true);
      event("speech.started");
      event("speech.ended");
      expect(replacement.gain.linearRampToValueAtTime).toHaveBeenLastCalledWith(1, 0.1);
    } finally {
      session.disconnect();
    }
  });
  it("lists a paused level meter with its gesture recovery until the meter runs again", async () => {
    FakeMicrophoneContext.instances = [];
    const session = createVoiceSession({ chime: silentChime() });
    try {
      await session.connect();
      const meter = FakeMicrophoneContext.instances.find((context) => context.gains.length === 0);
      ok(meter);
      expect(session.issues.problem("micLevel")).toBeNull();
      meter.state = "suspended";
      meter.onstatechange?.();
      expect(session.issues.problem("micLevel")?.action).toBe("micLevelPaused");
      expect(session.issues.list().find((issue) => issue.key === "micLevel")?.recovery?.label).toBe(
        "enableMicrophoneMeter",
      );
      const resumes = meter.resume.mock.calls.length;
      await session.issues.recover("micLevel");
      expect(meter.resume.mock.calls.length).toBe(resumes + 1);
      expect(session.issues.problem("micLevel")).toBeNull();
    } finally {
      session.disconnect();
    }
  });

  it("keeps the gesture-unlocked meter and meters during cloud playback without freezing on mute or silence", async () => {
    FakeMicrophoneContext.instances = [];
    const poll = microphoneFrames();
    const session = createVoiceSession({ chime: silentChime() });
    session.prepareAudio();
    const context = FakeMicrophoneContext.instances[0];
    expect(context).toBeDefined();
    await session.connect();
    readyNow();
    expect(FakeMicrophoneContext.instances.filter((context) => context.gains.length === 0)).toHaveLength(1);
    poll();
    expect(session.state.micLevel).toBeGreaterThan(0.3);
    session.setState((s) => ({ ...s, speaking: true }));
    poll();
    expect(session.state.micLevel).toBeGreaterThan(0.3);
    session.setMicrophoneMode("muteOnce");
    poll();
    expect(session.state.micLevel).toBe(0);
    session.setMicrophoneMode("listening");
    context!.sample = 0;
    poll();
    expect(session.state.micLevel).toBe(0);
    context!.sample = 0.01;
    session.setMicrophoneMode("muted");
    poll();
    expect(session.state.micLevel).toBe(0);
    session.setMicrophoneMode("listening");
    poll();
    expect(session.state.micLevel).toBeGreaterThan(0.3);
    session.disconnect();
    poll();
    expect(session.state.micLevel).toBe(0);
    expect(context!.source.disconnect).toHaveBeenCalledOnce();
  });

  it("coalesces access requests and releases a late stream without clearing a newer failure", async () => {
    const media = deferred<MediaStream>();
    const getMedia = vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValue(media.promise);
    const session = createVoiceSession();
    const first = session.requestMicrophoneAccess();
    await session.requestMicrophoneAccess();
    expect(getMedia).toHaveBeenCalledOnce();
    session.disconnect();
    const newer = voiceProblem("microphoneFailed", null);
    session.issues.raise("microphone", newer, null);
    const stop = vi.fn();
    media.resolve({ getTracks: () => [{ stop }] } as unknown as MediaStream);
    await first;
    expect(stop).toHaveBeenCalledOnce();
    expect(session.issues.problem("microphone")).toBe(newer);
    expect(session.state.microphoneAccessPending).toBe(false);
  });

  it("reacts to microphone revocation and releases its permission subscription", async () => {
    const originalPermissions = navigator.permissions;
    const status = new EventTarget() as PermissionStatus;
    Object.defineProperty(status, "state", { configurable: true, value: "granted" });
    Object.defineProperty(navigator, "permissions", {
      configurable: true,
      value: { query: async () => status },
    });
    const session = createVoiceSession();
    const stopObserving = session.observeMicrophoneAccess();
    try {
      await Promise.resolve();
      expect(session.state.microphoneAccess).toBe("granted");
      await session.connect();
      Object.defineProperty(status, "state", { configurable: true, value: "denied" });
      status.dispatchEvent(new Event("change"));
      expect(session.state.microphoneAccess).toBe("denied");
      expect(session.state.connectStatus).toBeNull();
      expect(FakeControlSocket.instances.at(-1)?.readyState).toBe(FakeControlSocket.CLOSED);
      const gateway = voiceProblem("gatewaySessionUnavailable", null);
      const device = voiceProblem("microphoneSwitchFailed", null);
      session.issues.raise("connection", gateway, null);
      session.issues.raise("audioInput", device, null);
      window.dispatchEvent(new window.Event("focus"));
      expect(session.issues.problem("connection")).toBe(gateway);
      expect(session.issues.problem("audioInput")).toBe(device);
      Object.defineProperty(status, "state", { configurable: true, value: "granted" });
      status.dispatchEvent(new Event("change"));
      expect(session.state.microphoneAccess).toBe("granted");
      expect(session.state.connected).toBe(false);
      stopObserving();
      Object.defineProperty(status, "state", { configurable: true, value: "denied" });
      status.dispatchEvent(new Event("change"));
      expect(session.state.microphoneAccess).toBe("granted");
    } finally {
      stopObserving();
      session.disconnect();
      Object.defineProperty(navigator, "permissions", { configurable: true, value: originalPermissions });
    }
  });

  it("configures only the ICE servers the gateway's peer.plan names", async () => {
    for (const [advertised, want] of [
      [null, []],
      [["stun:stun.example:3478", "stuns:stun.example"], [{ urls: ["stun:stun.example:3478", "stuns:stun.example"] }]],
    ] as const) {
      planICEServers = advertised === null ? null : [...advertised];
      const session = createVoiceSession();
      try {
        await session.connect();
        expect(FakePeerConnection.last?.configuration?.iceServers).toEqual(want);
      } finally {
        session.disconnect();
      }
    }
  });

  it("keeps blocked playback recoverable and ignores playback results after disconnect", async () => {
    vi.stubGlobal("Audio", window.Audio);
    const play = vi.spyOn(HTMLMediaElement.prototype, "play");
    const pause = vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(() => {});
    const session = createVoiceSession();
    try {
      play.mockRejectedValueOnce(new DOMException("Autoplay blocked", "NotAllowedError"));
      await session.connect();
      FakePeerConnection.last?.ontrack?.call(
        FakePeerConnection.last as unknown as RTCPeerConnection,
        { streams: [{}] } as unknown as RTCTrackEvent,
      );
      await Promise.resolve();
      expect(session.issues.problem("playback")?.action).toBe("playbackFailed");
      expect(session.state.microphoneAccess).toBe("granted");
      play.mockResolvedValueOnce();
      // The bullet's action replays the same element from the gesture.
      expect(session.issues.list().find((issue) => issue.key === "playback")?.recovery?.label).toBe("enableSound");
      const plays = play.mock.calls.length;
      await session.issues.recover("playback");
      expect(play.mock.calls.length).toBe(plays + 1);
      expect(session.issues.problem("playback")).toBeNull();
      let reject: (error: Error) => void = () => {};
      play.mockImplementationOnce(
        () =>
          new Promise<void>((_, fail) => {
            reject = fail;
          }),
      );
      const pending = session.resumeAudio();
      session.disconnect();
      reject(new Error("late failure"));
      await pending;
      expect(session.issues.problem("playback")).toBeNull();
      expect(pause).toHaveBeenCalledOnce();
    } finally {
      session.disconnect();
      play.mockRestore();
      pause.mockRestore();
    }
  });

  for (const outcome of ["resolve", "reject"] as const) {
    it(`ignores a pending playback ${outcome} after going offline`, async (t) => {
      vi.useFakeTimers();
      let online = true;
      t.mock.getter(navigator, "onLine", () => online);
      const connection = new EventTarget();
      Object.defineProperty(navigator, "connection", { configurable: true, value: connection });
      t.after(() => Reflect.deleteProperty(navigator, "connection"));
      vi.stubGlobal("Audio", window.Audio);
      const playback = deferred<void>();
      const play = vi.spyOn(HTMLMediaElement.prototype, "play").mockReturnValue(playback.promise);
      const pause = vi.spyOn(HTMLMediaElement.prototype, "pause").mockImplementation(() => {});
      const session = createVoiceSession();
      try {
        await session.connect();
        FakePeerConnection.last?.ontrack?.call(
          FakePeerConnection.last as unknown as RTCPeerConnection,
          { streams: [{}] } as unknown as RTCTrackEvent,
        );
        expect(play).toHaveBeenCalledOnce();
        online = false;
        connection.dispatchEvent(new Event("change"));
        const warning = voiceProblem("playbackFailed", null);
        session.issues.raise("playback", warning, null);
        if (outcome === "reject") playback.reject(new DOMException("Playback interrupted", "AbortError"));
        else playback.resolve();
        await vi.advanceTimersByTimeAsync(0);
        expect(session.issues.problem("playback")).toBe(warning);
        await session.resumeAudio();
        expect(play).toHaveBeenCalledOnce();
        expect(session.issues.problem("connection")).toBeNull();
        expect(session.state.connectStatus?.key).toBe("waitingForNetwork");
      } finally {
        playback.resolve();
        session.disconnect();
        play.mockRestore();
        pause.mockRestore();
        vi.useRealTimers();
      }
    });
  }

  it("offers microphone recovery after denial without starting a session on re-enable", async () => {
    const session = createVoiceSession();
    const getMedia = vi.mocked(navigator.mediaDevices.getUserMedia);
    getMedia.mockRejectedValueOnce(new DOMException("Permission denied", "NotAllowedError"));
    await session.connect();
    expect(session.state.connected).toBe(false);
    expect(session.state.microphoneAccess).toBe("denied");
    expect(session.issues.problem("connection")).toBeNull();
    const stop = vi.fn();
    getMedia.mockResolvedValueOnce({ getTracks: () => [{ stop }] } as unknown as MediaStream);
    await session.requestMicrophoneAccess();
    expect(session.state.microphoneAccess).toBe("granted");
    expect(session.state.connected).toBe(false);
    expect(stop).toHaveBeenCalledOnce();
    expect(ticketRequests).toHaveLength(0);
    session.disconnect();
  });

  for (const late of [false, true]) {
    it(`publishes the host caller name and clears it on hang-up (late discovery: ${late})`, async () => {
      const mediaSession = { metadata: null as MediaMetadata | null, playbackState: "none" };
      Object.defineProperty(navigator, "mediaSession", { configurable: true, value: mediaSession });
      vi.stubGlobal(
        "MediaMetadata",
        class {
          readonly title: string;
          constructor(init: MediaMetadataInit) {
            this.title = init.title ?? "";
          }
        },
      );
      const discovery = deferred<Response>();
      const gatewayFetch = globalThis.fetch;
      globalThis.fetch = (input, init) =>
        String(input) === "/.well-known/gomode.json" ? discovery.promise : gatewayFetch(input, init);
      const session = createVoiceSession({ chime: silentChime() });
      try {
        await session.connect();
        FakeControlSocket.instances[0]?.onmessage?.(
          new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }),
        );
        if (late) session.disconnect();
        discovery.resolve(
          Response.json({
            service: "My Server",
            apiVersion: 1,
            webShell: { bridgeVersion: 3, toolGroups: [], voiceGateway: { url: "/", required: false } },
          }),
        );
        if (!late) {
          await vi.waitFor(() => expect(mediaSession.metadata?.title).toBe("My Server"));
          expect(mediaSession.playbackState).toBe("playing");
          session.disconnect();
        } else {
          await new Promise<void>((resolve) => setImmediate(resolve));
        }
        expect(mediaSession.metadata).toBeNull();
        expect(mediaSession.playbackState).toBe("none");
      } finally {
        session.disconnect();
        Reflect.deleteProperty(navigator, "mediaSession");
        vi.unstubAllGlobals();
      }
    });
  }
  it("does not report a device-list failure when the browser has no media APIs", async () => {
    Object.defineProperty(navigator, "mediaDevices", { configurable: true, value: undefined });
    const session = createVoiceSession();
    await session.enumerateDevices();
    expect(session.issues.problem("audioDevices")).toBeNull();
    expect(session.state.audioInputs).toEqual([]);
    expect(session.state.audioOutputs).toEqual([]);
  });

  it("prefers newly connected Bluetooth and remembers its routes across sessions", async () => {
    const sink = vi.fn(async (_id: string) => {});
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
    const session = createVoiceSession();
    const speaker = { kind: "audiooutput", deviceId: "speaker", label: "Speakers" } as MediaDeviceInfo;
    const headset = [
      { kind: "audioinput", deviceId: "bt-mic", label: "Bluetooth microphone" } as MediaDeviceInfo,
      { kind: "audiooutput", deviceId: "bt-out", label: "Bluetooth headphones" } as MediaDeviceInfo,
    ];
    try {
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([speaker]);
      await session.enumerateDevices();
      await session.selectOutputDevice("speaker");
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([speaker, ...headset]);
      await session.enumerateDevices();
      expect(session.state.selectedOutputId).toBe("bt-out");
      expect(session.state.selectedInputId).toBe("bt-mic");
      // A manual speaker choice lasts until the next Bluetooth arrival.
      await session.selectOutputDevice("speaker");
      await session.enumerateDevices();
      expect(session.state.selectedOutputId).toBe("speaker");
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([speaker]);
      await session.enumerateDevices();
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
        speaker,
        ...headset.map((d) => ({ ...d, label: "Headset" })),
      ]);
      await session.enumerateDevices();
      expect(session.state.selectedOutputId).toBe("bt-out");
      // Device IDs restore routes even when the browser stops exposing a descriptive label.
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue(
        headset.map((d) => ({ ...d, label: "Headset" })),
      );
      const restored = createVoiceSession();
      await restored.enumerateDevices();
      expect(restored.state.selectedOutputId).toBe("bt-out");
      expect(restored.state.selectedInputId).toBe("bt-mic");
    } finally {
      session.disconnect();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  it("routes a Bluetooth arrival after an outstanding microphone switch completes", async () => {
    const session = createVoiceSession();
    const microphone = { stop: vi.fn(), enabled: true };
    const stream = { getTracks: () => [microphone], getAudioTracks: () => [microphone] } as unknown as MediaStream;
    try {
      await session.connect();
      const acquiring = deferred<MediaStream>();
      vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValueOnce(acquiring.promise).mockResolvedValue(stream);
      const selecting = session.selectInputDevice("usb");
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
        { kind: "audioinput", deviceId: "usb", label: "USB microphone" } as MediaDeviceInfo,
        { kind: "audioinput", deviceId: "bt-mic", label: "Bluetooth microphone" } as MediaDeviceInfo,
      ]);
      await session.enumerateDevices();
      acquiring.resolve(stream);
      await selecting;
      await vi.waitFor(() => expect(session.state.selectedInputId).toBe("bt-mic"));
    } finally {
      session.disconnect();
    }
  });

  it("keeps a Bluetooth arrival queued across overlapping unplug recovery refreshes", async () => {
    const session = createVoiceSession();
    const microphone = { stop: vi.fn(), enabled: true };
    const stream = { getTracks: () => [microphone], getAudioTracks: () => [microphone] } as unknown as MediaStream;
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue(stream);
    vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
      { kind: "audioinput", deviceId: "usb", label: "USB microphone" } as MediaDeviceInfo,
    ]);
    try {
      await session.selectInputDevice("usb");
      await session.connect();
      const recovering = deferred<MediaStream>();
      vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValueOnce(recovering.promise).mockResolvedValue(stream);
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
        { kind: "audioinput", deviceId: "bt-mic", label: "Bluetooth microphone" } as MediaDeviceInfo,
      ]);
      const first = session.enumerateDevices();
      await vi.waitFor(() => expect(session.state.audioSwitching).toBe("input"));
      await session.enumerateDevices();
      recovering.resolve(stream);
      await first;
      await vi.waitFor(() => expect(session.state.selectedInputId).toBe("bt-mic"));
    } finally {
      session.disconnect();
    }
  });

  it("keeps pre-connect routes provisional when applying them fails", async () => {
    localStorage.setItem("gomode.voiceInputDevice", "usb-mic");
    localStorage.setItem("gomode.voiceOutputDevice", "usb-out");
    const sink = vi.fn(async (_id: string): Promise<void> => {
      throw new Error("Speaker permission denied");
    });
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
    const audio = new window.Audio();
    vi.spyOn(audio, "play").mockResolvedValue();
    vi.stubGlobal(
      "Audio",
      class {
        constructor() {
          return audio;
        }
      },
    );
    const session = createVoiceSession();
    try {
      await session.selectInputDevice("bt-mic");
      await session.selectOutputDevice("bt-out");
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBe("usb-mic");
      expect(localStorage.getItem("gomode.voiceOutputDevice")).toBe("usb-out");
      vi.mocked(navigator.mediaDevices.getUserMedia).mockRejectedValueOnce(new Error("Microphone permission denied"));
      await session.connect();
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBe("usb-mic");
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
        { kind: "audioinput", deviceId: "bt-mic", label: "Headset mic" } as MediaDeviceInfo,
        { kind: "audiooutput", deviceId: "bt-out", label: "Headset speaker" } as MediaDeviceInfo,
      ]);
      await session.connect();
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBe("bt-mic");
      const pc = FakePeerConnection.last;
      pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
      await vi.waitFor(() => expect(session.issues.problem("audioOutput")?.action).toBe("speakerSwitchFailed"));
      expect(localStorage.getItem("gomode.voiceOutputDevice")).toBe("usb-out");
      sink.mockResolvedValue();
      await session.selectOutputDevice("bt-out");
      expect(localStorage.getItem("gomode.voiceOutputDevice")).toBe("bt-out");
      // The successful switch removes the failure it replaces.
      expect(session.issues.problem("audioOutput")).toBeNull();
    } finally {
      session.disconnect();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  it("preserves provisional system-default choices through pre-connect enumeration", async () => {
    localStorage.setItem("gomode.voiceInputDevice", "usb-mic");
    localStorage.setItem("gomode.voiceOutputDevice", "usb-out");
    const sink = vi.fn(async (_id: string) => {});
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
    const audio = new window.Audio();
    vi.spyOn(audio, "play").mockResolvedValue();
    vi.stubGlobal(
      "Audio",
      class {
        constructor() {
          return audio;
        }
      },
    );
    const session = createVoiceSession();
    try {
      await session.selectInputDevice("");
      await session.selectOutputDevice("");
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
        { kind: "audioinput", deviceId: "usb-mic", label: "USB mic" } as MediaDeviceInfo,
        { kind: "audiooutput", deviceId: "usb-out", label: "USB speaker" } as MediaDeviceInfo,
      ]);
      await session.enumerateDevices();
      expect(session.state.selectedInputId).toBe("");
      expect(session.state.selectedOutputId).toBe("");
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBe("usb-mic");
      expect(localStorage.getItem("gomode.voiceOutputDevice")).toBe("usb-out");
      await session.connect();
      const pc = FakePeerConnection.last;
      pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
      await vi.waitFor(() => expect(sink).toHaveBeenCalledWith(""));
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBeNull();
      expect(localStorage.getItem("gomode.voiceOutputDevice")).toBeNull();
    } finally {
      session.disconnect();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  it("applies Bluetooth arriving during initial microphone acquisition", async () => {
    const initial = deferred<MediaStream>();
    const usb = { stop: vi.fn(), enabled: true };
    const bluetooth = { stop: vi.fn(), enabled: true };
    vi.mocked(navigator.mediaDevices.getUserMedia)
      .mockReturnValueOnce(initial.promise)
      .mockResolvedValue({
        getTracks: () => [bluetooth],
        getAudioTracks: () => [bluetooth],
      } as unknown as MediaStream);
    const session = createVoiceSession();
    try {
      await session.selectInputDevice("usb");
      const connecting = session.connect();
      await vi.waitFor(() => expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalledOnce());
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
        { kind: "audioinput", deviceId: "usb", label: "USB mic" } as MediaDeviceInfo,
        { kind: "audioinput", deviceId: "bt", label: "Bluetooth mic" } as MediaDeviceInfo,
      ]);
      await session.enumerateDevices();
      initial.resolve({ getTracks: () => [usb], getAudioTracks: () => [usb] } as unknown as MediaStream);
      await connecting;
      // The first peer.plan installs the initial microphone, then the queued route applies.
      await vi.waitFor(() => expect(session.state.selectedInputId).toBe("bt"));
      expect(FakePeerConnection.last?.sender.replaceTrack).toHaveBeenCalledWith(outgoingMicrophoneTrack());
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBe("bt");
    } finally {
      session.disconnect();
    }
  });

  for (const output of ["", "bt-out"]) {
    it(`routes ${output || "system-default"} audio through refreshes during a Bluetooth microphone switch`, async () => {
      localStorage.setItem("gomode.voiceOutputDevice", "usb-out");
      const sink = vi.fn(async (_id: string) => {});
      Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
      const audio = new window.Audio();
      vi.spyOn(audio, "play").mockResolvedValue();
      vi.stubGlobal(
        "Audio",
        class {
          constructor() {
            return audio;
          }
        },
      );
      const session = createVoiceSession();
      try {
        await session.selectOutputDevice(output);
        await session.connect();
        const acquiring = deferred<MediaStream>();
        vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValueOnce(acquiring.promise);
        vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
          { kind: "audioinput", deviceId: "bt-mic", label: "Bluetooth mic" } as MediaDeviceInfo,
          {
            kind: "audiooutput",
            deviceId: output || "usb-out",
            label: output ? "Bluetooth speaker" : "USB speaker",
          } as MediaDeviceInfo,
        ]);
        const refreshing = session.enumerateDevices();
        await vi.waitFor(() => expect(session.state.audioSwitching).toBe("input"));
        const pc = FakePeerConnection.last;
        pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
        // A device refresh must retain the queued system-default sink request.
        await session.enumerateDevices();
        acquiring.resolve({ getTracks: () => [], getAudioTracks: () => [] } as unknown as MediaStream);
        await refreshing;
        await vi.waitFor(() => expect(sink).toHaveBeenCalledWith(output));
        expect(localStorage.getItem("gomode.voiceOutputDevice")).toBe(output || null);
      } finally {
        session.disconnect();
        Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
      }
    });
  }

  it("switches a live microphone to Bluetooth and preserves its preference after unplugging", async () => {
    const oldTrack = { stop: vi.fn(), enabled: true };
    const newTrack = { stop: vi.fn(), enabled: true };
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [oldTrack],
      getAudioTracks: () => [oldTrack],
    } as unknown as MediaStream);
    const session = createVoiceSession();
    try {
      await session.connect();
      session.setMicrophoneMode("muted");
      vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
        getTracks: () => [newTrack],
        getAudioTracks: () => [newTrack],
      } as unknown as MediaStream);
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
        { kind: "audioinput", deviceId: "bt-mic", label: "Bluetooth microphone" } as MediaDeviceInfo,
      ]);
      await session.enumerateDevices();
      expect(FakePeerConnection.last?.sender.replaceTrack).toHaveBeenCalledWith(outgoingMicrophoneTrack());
      expect(newTrack.enabled).toBe(false);
      expect(oldTrack.stop).toHaveBeenCalledOnce();
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([]);
      await session.enumerateDevices();
      expect(session.state.selectedInputId).toBe("");
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBe("bt-mic");
      await session.selectInputDevice("");
      expect(localStorage.getItem("gomode.voiceInputDevice")).toBeNull();
    } finally {
      session.disconnect();
    }
  });

  it("keeps a failed speaker recovery visible when the same headset microphone recovers", async () => {
    const devices = [
      { kind: "audioinput", deviceId: "usb", label: "Headset microphone" } as MediaDeviceInfo,
      { kind: "audiooutput", deviceId: "bt", label: "Headset speaker" } as MediaDeviceInfo,
    ];
    const sink = vi.fn(async (_id: string) => {});
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
    const audio = new window.Audio();
    vi.spyOn(audio, "play").mockResolvedValue();
    vi.stubGlobal(
      "Audio",
      class {
        constructor() {
          return audio;
        }
      },
    );
    const session = createVoiceSession();
    try {
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue(devices);
      await session.selectInputDevice("usb");
      await session.selectOutputDevice("bt");
      await session.connect();
      const pc = FakePeerConnection.last;
      pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
      await vi.waitFor(() => expect(session.state.audioSwitching).toBeNull());
      sink.mockRejectedValueOnce(new Error("Speaker permission denied"));
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([]);
      await session.enumerateDevices();
      expect(session.state.selectedInputId).toBe("");
      expect(session.state.selectedOutputId).toBe("bt");
      expect(session.issues.problem("audioOutput")?.action).toBe("speakerSwitchFailed");
      expect(session.issues.problem("audioInput")).toBeNull();
    } finally {
      session.disconnect();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  for (const kind of ["input", "output"] as const) {
    it(`does not retain an ${kind} disconnection warning after overlapping refreshes recover it`, async () => {
      const devices = [
        { kind: "audioinput", deviceId: "usb", label: "USB microphone" } as MediaDeviceInfo,
        { kind: "audiooutput", deviceId: "bt", label: "Bluetooth headphones" } as MediaDeviceInfo,
      ];
      const sink = vi.fn(async (_id: string) => {});
      Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
      const audio = new window.Audio();
      vi.spyOn(audio, "play").mockResolvedValue();
      vi.stubGlobal(
        "Audio",
        class {
          constructor() {
            return audio;
          }
        },
      );
      const session = createVoiceSession();
      try {
        vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue(devices);
        await session.selectInputDevice("usb");
        await session.selectOutputDevice("bt");
        await session.connect();
        const pc = FakePeerConnection.last;
        pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
        await vi.waitFor(() => expect(session.state.audioSwitching).toBeNull());
        const microphone = deferred<MediaStream>();
        const speaker = deferred<void>();
        if (kind === "input") vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValueOnce(microphone.promise);
        else sink.mockReturnValueOnce(speaker.promise);
        vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue(
          devices.filter((d) => d.kind !== `audio${kind}`),
        );
        const recovery = session.enumerateDevices();
        await vi.waitFor(() => expect(session.state.audioSwitching).toBe(kind));
        await session.enumerateDevices();
        if (kind === "input")
          microphone.resolve({ getTracks: () => [], getAudioTracks: () => [{}] } as unknown as MediaStream);
        else speaker.resolve();
        await recovery;
        expect(kind === "input" ? session.state.selectedInputId : session.state.selectedOutputId).toBe("");
        expect(session.issues.problem("audioInput")).toBeNull();
        expect(session.issues.problem("audioOutput")).toBeNull();

        // A successful switch must preserve a newer warning about the other route.
        const nextMicrophone = deferred<MediaStream>();
        const nextSpeaker = deferred<void>();
        if (kind === "input")
          vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValueOnce(nextMicrophone.promise);
        else sink.mockReturnValueOnce(nextSpeaker.promise);
        const switching = kind === "input" ? session.selectInputDevice("") : session.selectOutputDevice("");
        vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([]);
        await session.enumerateDevices();
        if (kind === "input")
          nextMicrophone.resolve({ getTracks: () => [], getAudioTracks: () => [{}] } as unknown as MediaStream);
        else nextSpeaker.resolve();
        await switching;
        expect(session.issues.problem(kind === "input" ? "audioOutput" : "audioInput")?.action).toBe(
          kind === "input" ? "speakerDisconnected" : "microphoneDisconnected",
        );
      } finally {
        session.disconnect();
        Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
      }
    });
  }

  it("installs the initial sender before recovering a mic lost during setup", async () => {
    const stop = vi.fn();
    const oldTrack = { stop, enabled: true };
    const newTrack = { stop: vi.fn(), enabled: true };
    vi.mocked(navigator.mediaDevices.getUserMedia)
      .mockResolvedValueOnce({
        getTracks: () => [oldTrack],
        getAudioTracks: () => [oldTrack],
      } as unknown as MediaStream)
      .mockImplementationOnce(async () => {
        expect(FakePeerConnection.last?.addedTracks).toHaveLength(1);
        expect(FakePeerConnection.last?.addedTracks[0]).not.toBe(oldTrack);
        return { getTracks: () => [newTrack], getAudioTracks: () => [newTrack] } as unknown as MediaStream;
      });
    const session = createVoiceSession();
    await session.selectInputDevice("usb");
    await session.connect();
    await vi.waitFor(() =>
      expect(FakePeerConnection.last?.sender.replaceTrack).toHaveBeenCalledWith(outgoingMicrophoneTrack()),
    );
    expect(FakePeerConnection.last?.addedTracks).toHaveLength(1);
    expect(FakePeerConnection.last?.addedTracks[0]).not.toBe(oldTrack);
    expect(stop).toHaveBeenCalledOnce();
    expect(session.state.selectedInputId).toBe("");
    session.disconnect();
  });

  it("applies a manual speaker selection queued during a microphone replacement", async () => {
    const sink = vi.fn(async (_id: string) => {});
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
    const audio = new window.Audio();
    vi.spyOn(audio, "play").mockResolvedValue();
    vi.stubGlobal(
      "Audio",
      class {
        constructor() {
          return audio;
        }
      },
    );
    const session = createVoiceSession();
    try {
      await session.connect();
      const pc = FakePeerConnection.last;
      pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
      const acquiring = deferred<MediaStream>();
      vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValueOnce(acquiring.promise);
      const input = session.selectInputDevice("usb-mic");
      await vi.waitFor(() => expect(session.state.audioSwitching).toBe("input"));
      await session.selectOutputDevice("usb-out");
      acquiring.resolve({ getTracks: () => [], getAudioTracks: () => [] } as unknown as MediaStream);
      await input;
      await vi.waitFor(() => expect(sink).toHaveBeenCalledWith("usb-out"));
      expect(session.state.selectedOutputId).toBe("usb-out");
      expect(localStorage.getItem("gomode.voiceOutputDevice")).toBe("usb-out");
    } finally {
      session.disconnect();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  for (const source of ["manual", "bluetooth", "departed-bluetooth"] as const) {
    for (const kind of ["input", "output"] as const) {
      it(
        source === "departed-bluetooth"
          ? `restores saved ${kind} after a queued Bluetooth arrival disappears during initial capture`
          : `preserves a queued ${source} ${kind} over repeated saved-preference refreshes during initial capture`,
        async () => {
          const desired = source === "manual" ? "manual-usb" : "bt-headset";
          const expected = source === "departed-bluetooth" ? "saved-usb" : desired;
          const preference = kind === "input" ? "Input" : "Output";
          localStorage.setItem(`gomode.voice${preference}Device`, "saved-usb");
          const sink = vi.fn(async (_id: string) => {});
          Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
          const audio = new window.Audio();
          vi.spyOn(audio, "play").mockResolvedValue();
          vi.stubGlobal(
            "Audio",
            class {
              constructor() {
                return audio;
              }
            },
          );
          const initial = deferred<MediaStream>();
          const stream = { getTracks: () => [], getAudioTracks: () => [] } as unknown as MediaStream;
          vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValueOnce(initial.promise).mockResolvedValue(stream);
          vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
            { kind: `audio${kind}`, deviceId: "saved-usb", label: "Saved USB device" } as MediaDeviceInfo,
            {
              kind: `audio${kind}`,
              deviceId: desired,
              label: source === "manual" ? "Manual USB device" : "Bluetooth headset",
            } as MediaDeviceInfo,
          ]);
          const session = createVoiceSession();
          try {
            const connecting = session.connect();
            await vi.waitFor(() => expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalledOnce());
            if (source === "manual") {
              if (kind === "input") await session.selectInputDevice(desired);
              else await session.selectOutputDevice(desired);
            }
            await session.enumerateDevices();
            if (source === "departed-bluetooth")
              vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
                { kind: `audio${kind}`, deviceId: "saved-usb", label: "Saved USB device" } as MediaDeviceInfo,
              ]);
            await session.enumerateDevices();
            initial.resolve(stream);
            await connecting;
            const pc = FakePeerConnection.last;
            pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
            await vi.waitFor(() =>
              expect(kind === "input" ? session.state.selectedInputId : session.state.selectedOutputId).toBe(expected),
            );
            expect(localStorage.getItem(`gomode.voice${preference}Device`)).toBe(expected);
            if (kind === "output") expect(sink).toHaveBeenCalledWith(expected);
            else
              expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalledWith({
                audio: { deviceId: { exact: expected } },
                video: false,
              });
          } finally {
            initial.resolve(stream);
            session.disconnect();
            Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
          }
        },
      );
    }
  }

  for (const retire of [false, true]) {
    it(`${retire ? "retires" : "applies"} a queued system-default microphone while a speaker replacement is pending`, async () => {
      const sink = vi.fn(async (_id: string) => {});
      Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: sink });
      const audio = new window.Audio();
      vi.spyOn(audio, "play").mockResolvedValue();
      vi.stubGlobal(
        "Audio",
        class {
          constructor() {
            return audio;
          }
        },
      );
      const session = createVoiceSession();
      const speaker = deferred<void>();
      try {
        vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
          { kind: "audioinput", deviceId: "usb-mic", label: "USB microphone" } as MediaDeviceInfo,
        ]);
        await session.selectInputDevice("usb-mic");
        await session.connect();
        const pc = FakePeerConnection.last;
        pc?.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
        sink.mockReturnValueOnce(speaker.promise);
        const output = session.selectOutputDevice("usb-out");
        await vi.waitFor(() => expect(session.state.audioSwitching).toBe("output"));
        const captures = vi.mocked(navigator.mediaDevices.getUserMedia).mock.calls.length;
        await session.selectInputDevice("");
        await session.enumerateDevices();
        expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalledTimes(captures);
        if (retire) {
          session.disconnect();
          expect(session.state.audioSwitching).toBeNull();
        }
        speaker.resolve();
        await output;
        if (retire) {
          expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalledTimes(captures);
          expect(session.state.selectedInputId).toBe("usb-mic");
          expect(localStorage.getItem("gomode.voiceInputDevice")).toBe("usb-mic");
        } else {
          await vi.waitFor(() => expect(session.state.selectedInputId).toBe(""));
          expect(localStorage.getItem("gomode.voiceInputDevice")).toBeNull();
        }
      } finally {
        speaker.resolve();
        session.disconnect();
        Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
      }
    });
  }

  it("ignores an older device list that omits a currently selected microphone", async () => {
    const devices = [{ kind: "audioinput", deviceId: "usb", label: "USB headset" } as MediaDeviceInfo];
    vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue(devices);
    const session = createVoiceSession();
    await session.selectInputDevice("usb");
    await session.connect();
    const oldList = deferred<MediaDeviceInfo[]>();
    const newList = deferred<MediaDeviceInfo[]>();
    vi.mocked(navigator.mediaDevices.enumerateDevices)
      .mockReturnValueOnce(oldList.promise)
      .mockReturnValueOnce(newList.promise);
    const older = session.enumerateDevices();
    const newer = session.enumerateDevices();
    newList.resolve(devices);
    await newer;
    oldList.resolve([]);
    await older;
    expect(session.state.selectedInputId).toBe("usb");
    expect(session.state.audioInputs[0]?.deviceId).toBe("usb");
    expect(FakePeerConnection.last?.sender.replaceTrack).not.toHaveBeenCalled();
    session.disconnect();
  });

  it("replaces an unplugged selected microphone with the system default", async () => {
    const stop = vi.fn();
    const oldTrack = { stop, enabled: true };
    const newTrack = { stop: vi.fn(), enabled: true };
    vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([
      { kind: "audioinput", deviceId: "usb", label: "USB headset" } as MediaDeviceInfo,
    ]);
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [oldTrack],
      getAudioTracks: () => [oldTrack],
    } as unknown as MediaStream);
    const session = createVoiceSession();
    await session.selectInputDevice("usb");
    await session.connect();
    vi.mocked(navigator.mediaDevices.enumerateDevices).mockResolvedValue([]);
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [newTrack],
      getAudioTracks: () => [newTrack],
    } as unknown as MediaStream);
    await session.enumerateDevices();
    expect(FakePeerConnection.last?.sender.replaceTrack).toHaveBeenCalledWith(outgoingMicrophoneTrack());
    expect(stop).toHaveBeenCalledOnce();
    expect(session.state.selectedInputId).toBe("");
    expect(session.issues.problem("audioInput")).toBeNull();
    session.disconnect();
  });

  it("keeps the working microphone and selection when switching fails", async () => {
    const stop = vi.fn();
    const track = { stop, enabled: true };
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [track],
      getAudioTracks: () => [track],
    } as unknown as MediaStream);
    const session = createVoiceSession();
    await session.connect();
    vi.mocked(navigator.mediaDevices.getUserMedia).mockRejectedValue(new Error("Permission denied"));
    await session.selectInputDevice("headset");
    expect(stop).not.toHaveBeenCalled();
    expect(session.state.selectedInputId).toBe("");
    expect(session.issues.problem("audioInput")?.action).toBe("microphoneSwitchFailed");
    expect(localStorage.getItem("gomode.voiceInputDevice")).toBeNull();
    expect(session.state.audioSwitching).toBeNull();
    session.disconnect();
  });

  it("returns mute once to listening after a reply or interruption and retains full mute", async () => {
    const track = { stop: vi.fn(), enabled: true };
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [track],
      getAudioTracks: () => [track],
    } as unknown as MediaStream);
    const session = createVoiceSession();
    try {
      await session.connect();
      readyNow();
      const channel = FakeControlSocket.instances.at(-1);
      const event = (kind: string) =>
        channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind }) }));
      session.setMicrophoneMode("muteOnce");
      expect(track.enabled).toBe(false);
      event("speech.started");
      expect(track.enabled).toBe(false);
      event("speech.ended");
      expect(track.enabled).toBe(true);
      expect(session.state.microphoneMode).toBe("listening");
      event("speech.started");
      expect(track.enabled).toBe(true);
      session.setMicrophoneMode("muteOnce");
      expect(track.enabled).toBe(false);
      event("interrupted");
      expect(track.enabled).toBe(true);
      expect(session.state.microphoneMode).toBe("listening");
      session.setMicrophoneMode("muted");
      expect(track.enabled).toBe(false);
      event("speech.started");
      event("speech.ended");
      event("interrupted");
      expect(track.enabled).toBe(false);
      session.setMicrophoneMode("listening");
      expect(track.enabled).toBe(true);
      expect(session.state.microphoneMode).toBe("listening");
    } finally {
      session.disconnect();
    }
  });

  for (const retirement of ["disconnect", "replacement", "offline"] as const) {
    for (const settlement of ["resolve", "reject"] as const) {
      it(`releases pending microphone resources on ${retirement} before a late ${settlement}`, async (t) => {
        let online = true;
        const connection = new EventTarget();
        if (retirement === "offline") {
          t.mock.getter(navigator, "onLine", () => online);
          Object.defineProperty(navigator, "connection", { configurable: true, value: connection });
          t.after(() => Reflect.deleteProperty(navigator, "connection"));
        }
        const oldTrack = { stop: vi.fn(), enabled: true };
        const pendingTrack = { stop: vi.fn(), enabled: true };
        const currentTrack = { stop: vi.fn(), enabled: true };
        const stream = (track: typeof oldTrack) =>
          ({
            getTracks: () => [track],
            getAudioTracks: () => [track],
          }) as unknown as MediaStream;
        vi.mocked(navigator.mediaDevices.getUserMedia)
          .mockResolvedValueOnce(stream(oldTrack))
          .mockResolvedValueOnce(stream(pendingTrack))
          .mockResolvedValue(stream(currentTrack));
        const session = createVoiceSession();
        const currentWarning = voiceProblem("microphoneSwitchFailed", null);
        const entered = deferred<void>();
        const replacement = deferred<void>();
        let switching: Promise<void> | null = null;
        try {
          await session.connect();
          FakePeerConnection.last!.sender.replaceTrack.mockImplementation(() => {
            entered.resolve();
            return replacement.promise;
          });
          switching = session.selectInputDevice("headset");
          await entered.promise;
          const outgoing = outgoingMicrophoneTrack()!;
          const processing = [...FakeMicrophoneContext.instances]
            .reverse()
            .find((context) =>
              context.destinations.some((destination) => destination.stream.getAudioTracks()[0] === outgoing),
            )!;
          const gain = processing.gains.at(-1)!;
          expect(oldTrack.stop).not.toHaveBeenCalled();
          expect(pendingTrack.stop).not.toHaveBeenCalled();
          expect(outgoing.stop).not.toHaveBeenCalled();
          if (retirement === "replacement") {
            await session.connect();
            session.issues.raise("audioInput", currentWarning, null);
          } else if (retirement === "offline") {
            online = false;
            connection.dispatchEvent(new Event("change"));
          } else session.disconnect();
          // These checks happen while replaceTrack remains gated. Test cleanup
          // and a late operation settlement must not be what releases capture.
          expect(oldTrack.stop).toHaveBeenCalledTimes(retirement === "offline" ? 0 : 1);
          expect(pendingTrack.stop).toHaveBeenCalledOnce();
          expect(outgoing.stop).toHaveBeenCalledOnce();
          expect(gain.disconnect).toHaveBeenCalledOnce();
          expect(currentTrack.stop).not.toHaveBeenCalled();
          if (settlement === "reject") replacement.reject(new Error("retired sender"));
          else replacement.resolve();
          await switching;
          expect(pendingTrack.stop).toHaveBeenCalledOnce();
          expect(outgoing.stop).toHaveBeenCalledOnce();
          expect(gain.disconnect).toHaveBeenCalledOnce();
          expect(currentTrack.stop).not.toHaveBeenCalled();
          expect(session.state.selectedInputId).toBe("");
          expect(session.issues.problem("audioInput")).toBe(retirement === "replacement" ? currentWarning : null);
          expect(session.issues.problem("connection")).toBeNull();
        } finally {
          replacement.resolve();
          await switching;
          session.disconnect();
        }
      });
    }
  }

  for (const failure of ["graph", "sender"] as const) {
    it(`releases failed ${failure} replacement resources and keeps the working microphone until retry`, async () => {
      const oldTrack = { stop: vi.fn(), enabled: true };
      const pendingTrack = { stop: vi.fn(), enabled: true };
      const retryTrack = { stop: vi.fn(), enabled: true };
      const stream = (track: typeof oldTrack) =>
        ({
          getTracks: () => [track],
          getAudioTracks: () => [track],
        }) as unknown as MediaStream;
      vi.mocked(navigator.mediaDevices.getUserMedia)
        .mockResolvedValueOnce(stream(oldTrack))
        .mockResolvedValueOnce(stream(pendingTrack))
        .mockResolvedValueOnce(stream(retryTrack));
      const session = createVoiceSession();
      try {
        await session.connect();
        const processing = [...FakeMicrophoneContext.instances]
          .reverse()
          .find((context) => context.destinations.length > 0)!;
        const originalGain = processing.gains.at(-1)!;
        if (failure === "graph")
          processing.source.connect.mockImplementationOnce(() => {
            throw new Error("graph failed");
          });
        else FakePeerConnection.last!.sender.replaceTrack.mockRejectedValueOnce(new Error("sender failed"));
        await session.selectInputDevice("headset");
        const failedOutgoing = outgoingMicrophoneTrack()!;
        const failedGain = processing.gains.at(-1)!;
        expect(oldTrack.stop).not.toHaveBeenCalled();
        expect(originalGain.disconnect).not.toHaveBeenCalled();
        expect(pendingTrack.stop).toHaveBeenCalledOnce();
        expect(failedOutgoing.stop).toHaveBeenCalledOnce();
        expect(failedGain.disconnect).toHaveBeenCalledOnce();
        expect(session.issues.problem("audioInput")?.action).toBe("microphoneSwitchFailed");
        expect(session.state.selectedInputId).toBe("");
        await session.selectInputDevice("headset");
        expect(session.issues.problem("audioInput")).toBeNull();
        expect(session.state.selectedInputId).toBe("headset");
        expect(oldTrack.stop).toHaveBeenCalledOnce();
        expect(pendingTrack.stop).toHaveBeenCalledOnce();
        expect(retryTrack.stop).not.toHaveBeenCalled();
      } finally {
        session.disconnect();
      }
    });
  }

  it("keeps an in-flight microphone replacement gated when agent speech starts", async () => {
    const oldTrack = { stop: vi.fn(), enabled: true };
    const newTrack = { stop: vi.fn(), enabled: true };
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [oldTrack],
      getAudioTracks: () => [oldTrack],
    } as unknown as MediaStream);
    const session = createVoiceSession();
    try {
      await session.connect();
      readyNow();
      session.setMicrophoneMode("muteOnce");
      const replacement = deferred<void>();
      FakePeerConnection.last?.sender.replaceTrack.mockImplementation(() => replacement.promise);
      vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
        getTracks: () => [newTrack],
        getAudioTracks: () => [newTrack],
      } as unknown as MediaStream);
      const switching = session.selectInputDevice("headset");
      await vi.waitFor(() => expect(FakePeerConnection.last?.sender.replaceTrack).toHaveBeenCalled());
      FakeControlSocket.instances.at(-1)?.onmessage?.(
        new MessageEvent("message", {
          data: JSON.stringify({ kind: "speech.started" }),
        }),
      );
      expect(newTrack.enabled).toBe(false);
      replacement.resolve();
      await switching;
      expect(newTrack.enabled).toBe(false);
      FakeControlSocket.instances.at(-1)?.onmessage?.(
        new MessageEvent("message", {
          data: JSON.stringify({ kind: "speech.ended" }),
        }),
      );
      expect(newTrack.enabled).toBe(true);
    } finally {
      session.disconnect();
    }
  });

  it("replaces a muted microphone before stopping the old stream", async () => {
    const stop = vi.fn();
    const oldTrack = { stop, enabled: true };
    const newTrack = { stop: vi.fn(), enabled: true };
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [oldTrack],
      getAudioTracks: () => [oldTrack],
    } as unknown as MediaStream);
    const session = createVoiceSession();
    await session.connect();
    session.setMicrophoneMode("muted");
    const pc = FakePeerConnection.last;
    pc?.sender.replaceTrack.mockImplementation(async () => {
      expect(stop).not.toHaveBeenCalled();
    });
    vi.mocked(navigator.mediaDevices.getUserMedia).mockResolvedValue({
      getTracks: () => [newTrack],
      getAudioTracks: () => [newTrack],
    } as unknown as MediaStream);
    await session.selectInputDevice("headset");
    expect(pc?.sender.replaceTrack).toHaveBeenCalledWith(outgoingMicrophoneTrack());
    expect(newTrack.enabled).toBe(false);
    expect(stop).toHaveBeenCalledOnce();
    expect(session.state.selectedInputId).toBe("headset");
    session.disconnect();
  });

  it("does not resume setup when disconnected during MCP discovery", async () => {
    const tools = deferred<Awaited<ReturnType<typeof mcpClient.listTools>>>();
    mcpMocks.mcpListTools.mockReturnValue(tools.promise);
    const session = createVoiceSession();

    const connecting = session.connect();
    await vi.waitFor(() => expect(mcpMocks.mcpListTools).toHaveBeenCalled());
    session.disconnect();
    tools.resolve([]);
    await connecting;

    expect(FakePeerConnection.instances).toHaveLength(0);
    expect(ticketRequests).toHaveLength(0);
    expect(session.state.connectStatus).toBeNull();
    expect(session.issues.problem("connection")).toBeNull();
  });

  it("stops a late microphone stream after disconnect", async () => {
    const media = deferred<MediaStream>();
    const stop = vi.fn();
    vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValue(media.promise);
    const session = createVoiceSession();

    const connecting = session.connect();
    await vi.waitFor(() => expect(navigator.mediaDevices.getUserMedia).toHaveBeenCalled());
    session.disconnect();
    media.resolve({ getTracks: () => [{ stop }], getAudioTracks: () => [{ stop }] } as unknown as MediaStream);
    await connecting;

    expect(stop).toHaveBeenCalledOnce();
    expect(ticketRequests).toHaveLength(0);
    expect(session.state.connectStatus).toBeNull();
    expect(session.issues.problem("connection")).toBeNull();
  });

  it("opens no control WebSocket for a ticket that arrives after disconnect", async () => {
    const ticket = deferred<void>();
    ticketResponse = ticket.promise;
    const session = createVoiceSession();

    const connecting = session.connect();
    await vi.waitFor(() => expect(ticketRequests).toHaveLength(1));
    session.disconnect();
    ticket.resolve();
    await connecting;

    expect(FakeControlSocket.instances).toHaveLength(0);
    expect(session.state.connectStatus).toBeNull();
    expect(session.state.listening).toBe(false);
    expect(session.issues.problem("connection")).toBeNull();
  });

  it("stops a device-switch microphone stream returned after disconnect", async () => {
    const session = createVoiceSession();
    await session.connect();
    const media = deferred<MediaStream>();
    const stop = vi.fn();
    vi.mocked(navigator.mediaDevices.getUserMedia).mockReturnValue(media.promise);

    const switching = session.selectInputDevice("other-microphone");
    session.disconnect();
    media.resolve({ getTracks: () => [{ stop }], getAudioTracks: () => [{ stop }] } as unknown as MediaStream);
    await switching;

    expect(stop).toHaveBeenCalledOnce();
    expect(session.state.connected).toBe(false);
    expect(session.issues.problem("connection")).toBeNull();
  });

  it("mutes through a local tool without disconnecting or calling MCP", async () => {
    const session = createVoiceSession({ chime: silentChime() });
    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
      for (const id of ["mute-1", "mute-2"]) {
        dispatchToolCall(channel, id, "mute");
        await vi.waitFor(() =>
          expect(channel?.send).toHaveBeenCalledWith(
            JSON.stringify({ kind: "tool.result", id, name: "mute", result: {}, ignoreNextMicrophoneTurn: true }),
          ),
        );
      }
      expect(session.state.microphoneMode).toBe("muteOnce");
      expect(outgoingMicrophoneTrack()?.enabled).toBe(false);
      expect(session.state.connected).toBe(true);
      expect(mcpMocks.mcpCallTool).not.toHaveBeenCalled();
      channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "speech.started" }) }));
      channel?.onmessage?.(
        new MessageEvent("message", { data: JSON.stringify({ kind: "turn.status", state: "idle" }) }),
      );
      expect(outgoingMicrophoneTrack()?.enabled).toBe(false);
      channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "speech.ended" }) }));
      expect(session.state.microphoneMode).toBe("listening");
      expect(outgoingMicrophoneTrack()?.enabled).toBe(true);
      for (const end of [{ kind: "interrupted" }, { kind: "turn.status", state: "idle" }]) {
        dispatchToolCall(channel, "mute-again", "mute");
        expect(outgoingMicrophoneTrack()?.enabled).toBe(false);
        channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify(end) }));
        expect(session.state.microphoneMode).toBe("listening");
        expect(outgoingMicrophoneTrack()?.enabled).toBe(true);
      }
    } finally {
      session.disconnect();
    }
    expect(() =>
      voiceToolDeclarations([{ name: "mute", description: "Conflicting tool", inputSchema: {} }], []),
    ).toThrow('MCP tool "mute" conflicts with the reserved voice command.');
  });

  it("keeps hang_up local to voice and rejects MCP name conflicts", async () => {
    const tools = voiceToolDeclarations(
      [
        {
          name: "items_list",
          description: "List items",
          inputSchema: { type: "object", properties: {} },
        },
      ],
      [],
    );
    expect(tools.map((tool) => tool.name)).toEqual(["hang_up", "mute", "items_list"]);
    expect(tools[0]?.parameters).toEqual({ type: "object", properties: {} });

    expect(() =>
      voiceToolDeclarations(
        [
          {
            name: "hang_up",
            description: "Unexpected MCP tool",
            inputSchema: { type: "object", properties: {} },
          },
        ],
        [],
      ),
    ).toThrow('MCP tool "hang_up" conflicts with the reserved voice command.');

    const chime = { prepare: vi.fn(), play: vi.fn() };
    const session = createVoiceSession({ chime });
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
    dispatchToolCall(channel, "hang-up-1", "hang_up");

    expect(mcpMocks.mcpCallTool).not.toHaveBeenCalled();
    expect(chime.play.mock.calls.slice(-2)).toEqual([["disconnecting"], ["disconnected"]]);
    expect(channel?.close).toHaveBeenCalledWith(1000);
    expect(session.state.connected).toBe(false);
  });

  it("preserves MCP success status when structured content contains domain error data", async () => {
    const session = createVoiceSession({ chime: silentChime() });
    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      channel?.onopen?.();
      for (const [index, error] of [null, "domain validation metadata"].entries()) {
        const content = { error, result: "saved" };
        mcpMocks.mcpCallTool.mockResolvedValue({ isError: false, structuredContent: content });
        const id = `mcp-success-${index}`;
        dispatchToolCall(channel, id, "save");
        await vi.waitFor(() =>
          expect(channel?.send).toHaveBeenCalledWith(
            JSON.stringify({ kind: "tool.result", id, name: "save", result: content }),
          ),
        );
        expect(session.state.transcript).not.toEqual(
          expect.arrayContaining([expect.objectContaining({ text: expect.stringContaining("[save]") })]),
        );
      }
      mcpMocks.mcpCallTool.mockResolvedValue({ structuredContent: { error: "ordinary domain field" } });
      dispatchToolCall(channel, "mcp-default-success", "save");
      await vi.waitFor(() =>
        expect(channel?.send).toHaveBeenCalledWith(
          JSON.stringify({
            kind: "tool.result",
            id: "mcp-default-success",
            name: "save",
            result: { error: "ordinary domain field" },
          }),
        ),
      );
      expect(session.state.transcript).not.toEqual(
        expect.arrayContaining([expect.objectContaining({ text: expect.stringContaining("[save]") })]),
      );
    } finally {
      session.disconnect();
    }
  });

  it("declares only read-only MCP tools readOnly and async", () => {
    const tools = voiceToolDeclarations(
      [
        { name: "lookup", description: "Look up", inputSchema: {}, annotations: { readOnlyHint: true } },
        {
          name: "write",
          description: "Write",
          inputSchema: {},
          annotations: { readOnlyHint: false, idempotentHint: true },
        },
        { name: "plain", description: "Plain", inputSchema: {} },
      ],
      [{ name: "select_item", description: "Select", parameters: {} }],
    );
    expect(Object.fromEntries(tools.map((tool) => [tool.name, [tool.readOnly, tool.async]]))).toEqual({
      select_item: [undefined, undefined],
      hang_up: [undefined, undefined],
      mute: [undefined, undefined],
      lookup: [true, true],
      write: [undefined, undefined],
      plain: [undefined, undefined],
    });
  });

  it("aborts the call tool.cancel names and sends no result for it", async () => {
    const signals = new Map<string, AbortSignal>();
    const answers = new Map<string, () => void>();
    mcpMocks.mcpCallTool.mockImplementation((name, _args, _opts, signal) => {
      if (signal === undefined) throw new Error("tool call without a cancellation signal");
      signals.set(name, signal);
      return new Promise((resolve, reject) => {
        // fetch rejects once its signal aborts, as MCP cancellation closes the response stream.
        signal.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")));
        answers.set(name, () => resolve({ structuredContent: { tool: name } }));
      });
    });
    const session = createVoiceSession({ chime: silentChime() });
    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
      dispatchToolCall(channel, "call-1", "lookup");
      dispatchToolCall(channel, "call-2", "status");
      await vi.waitFor(() => expect(signals.size).toBe(2));
      channel?.onmessage?.(
        new MessageEvent("message", { data: JSON.stringify({ kind: "tool.cancel", id: "call-1" }) }),
      );
      expect(signals.get("lookup")?.aborted).toBe(true);
      expect(signals.get("status")?.aborted).toBe(false);
      answers.get("status")?.();
      await vi.waitFor(() =>
        expect(channel?.send).toHaveBeenCalledWith(
          JSON.stringify({ kind: "tool.result", id: "call-2", name: "status", result: { tool: "status" } }),
        ),
      );
      const sent = (channel?.send.mock.calls ?? []).map(([data]) => String(data));
      expect(sent.filter((data) => data.includes('"call-1"'))).toEqual([]);
      expect(session.state.transcript).toEqual([]);
      expect(session.state.activeTool).toBeNull();
    } finally {
      session.disconnect();
    }
  });

  it("normalizes empty frontend tool schemas", () => {
    const tools = voiceToolDeclarations([], [{ name: "select_item", description: "Select", parameters: {} }]);
    expect(tools.find((tool) => tool.name === "select_item")?.parameters).toEqual({ type: "object", properties: {} });
  });

  it("executes frontend tools locally and returns errors through the gateway", async () => {
    const execute = vi.fn(() => ({ selected: "item-1" }));
    const preparation = createFrontendPreparationClient().publishAuth({ authChanged: true, nativeAccess: true });
    const scope = preparation.createScope();
    scope.setTools([
      {
        declaration: { name: "select_item", description: "Select an item", parameters: { type: "object" } },
        execute,
      },
    ]);
    scope.setDataReady(true);
    const session = createVoiceSession({ chime: silentChime() });
    try {
      const declarations = captureFrontendVoiceTools().declarations;
      expect(voiceToolDeclarations([], declarations).some((tool) => tool.name === "select_item")).toBe(true);
      expect(() =>
        voiceToolDeclarations([{ name: "select_item", description: "Conflict", inputSchema: {} }], declarations),
      ).toThrow(/conflicts/);
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      channel?.onopen?.();
      dispatchToolCall(channel, "frontend-1", "select_item");
      await vi.waitFor(() => expect(execute).toHaveBeenCalledOnce());
      expect(mcpMocks.mcpCallTool).not.toHaveBeenCalled();
      expect(channel?.send).toHaveBeenCalledWith(
        JSON.stringify({ kind: "tool.result", id: "frontend-1", name: "select_item", result: { selected: "item-1" } }),
      );
      execute.mockImplementation(() => {
        throw new Error("Missing item");
      });
      dispatchToolCall(channel, "frontend-2", "select_item");
      await vi.waitFor(() =>
        expect(channel?.send).toHaveBeenCalledWith(
          JSON.stringify({
            kind: "tool.result",
            id: "frontend-2",
            name: "select_item",
            result: { error: "Missing item" },
          }),
        ),
      );
      expect(session.state.transcript).toEqual(
        expect.arrayContaining([expect.objectContaining({ text: "[select_item] Missing item" })]),
      );
      const replacement = preparation.createScope();
      const replacementExecute = vi.fn(() => ({ selected: "replacement" }));
      replacement.setTools([
        { declaration: { name: "select_item", description: "Select", parameters: {} }, execute: replacementExecute },
      ]);
      replacement.setDataReady(true);
      dispatchToolCall(channel, "frontend-retired", "select_item");
      await vi.waitFor(() =>
        expect(channel?.send).toHaveBeenCalledWith(
          JSON.stringify({
            kind: "tool.result",
            id: "frontend-retired",
            name: "select_item",
            result: { error: 'Frontend voice tool "select_item" is unavailable.' },
          }),
        ),
      );
      expect(replacementExecute).not.toHaveBeenCalled();
      expect(mcpMocks.mcpCallTool).not.toHaveBeenCalled();
    } finally {
      session.disconnect();
      preparation.dispose();
    }
  });

  it("keeps replacement setup alive when fatal-error observers reconnect", async () => {
    const session = createVoiceSession({ chime: silentChime() });
    let replacement: Promise<void> | null = null;
    const dispose = createRoot((dispose) => {
      createEffect(() => {
        if (session.issues.list().length > 0 && replacement === null) replacement = session.connect();
      });
      return dispose;
    });
    try {
      await session.connect();
      const retired = FakeControlSocket.instances[0]!;
      retired.onmessage?.(
        new MessageEvent("message", {
          data: JSON.stringify({ kind: MessageKindError, message: "retired failure" }),
        }),
      );
      await vi.waitFor(() => expect(replacement).not.toBeNull());
      await replacement;
      expect(FakePeerConnection.instances).toHaveLength(2);
      const current = FakeControlSocket.instances[1]!;
      current.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
      expect(session.state.connected).toBe(true);
      expect(session.issues.problem("connection")).toBeNull();
      expect(retired.readyState).toBe(FakeControlSocket.CLOSED);
      expect(current.readyState).toBe(FakeControlSocket.OPEN);
    } finally {
      dispose();
      session.disconnect();
    }
  });

  it("cannot dispatch a host action after synchronous voice retirement", async () => {
    const preparation = createFrontendPreparationClient().publishAuth({ authChanged: true, nativeAccess: true });
    const scope = preparation.createScope();
    const execute = vi.fn(() => ({ selected: true }));
    scope.setTools([{ declaration: { name: "select_item", description: "Select", parameters: {} }, execute }]);
    scope.setDataReady(true);
    const session = createVoiceSession();
    const dispose = createRoot((dispose) => {
      createEffect(() => {
        if (session.state.activeTool === "select_item") session.disconnect();
      });
      return dispose;
    });
    try {
      await session.connect();
      dispatchToolCall(FakeControlSocket.instances[0], "retired-before-host", "select_item");
      await Promise.resolve();
      expect(execute).not.toHaveBeenCalled();
    } finally {
      dispose();
      session.disconnect();
      preparation.dispose();
    }
  });

  for (const kind of ["frontend", "mcp"] as const) {
    it(`cannot publish ${kind} failure after synchronous completion retirement`, async () => {
      const preparation = createFrontendPreparationClient().publishAuth({ authChanged: true, nativeAccess: true });
      const scope = preparation.createScope();
      scope.setTools(
        kind === "frontend"
          ? [
              {
                declaration: { name: "select_item", description: "Select", parameters: {} },
                execute: () => ({ error: "old failure" }),
              },
            ]
          : [],
      );
      scope.setDataReady(true);
      if (kind === "mcp") mcpMocks.mcpCallTool.mockRejectedValueOnce(new Error("old failure"));
      const session = createVoiceSession();
      let active = false;
      let replaced = false;
      let replacement: Promise<void> | undefined;
      const dispose = createRoot((dispose) => {
        createEffect(() => {
          if (session.state.activeTool === "select_item") active = true;
          else if (active && !replaced) {
            replaced = true;
            session.disconnect();
            replacement = session.connect();
          }
        });
        return dispose;
      });
      try {
        await session.connect();
        const previous = session.conversationID;
        const channel = FakeControlSocket.instances[0];
        dispatchToolCall(channel, "retired-result", "select_item");
        await vi.waitFor(() => expect(replaced).toBe(true));
        await replacement;
        expect(session.conversationID).not.toBe(previous);
        expect(session.state.transcript.some((entry) => entry.text.includes("old failure"))).toBe(false);
        expect(channel?.send).not.toHaveBeenCalledWith(expect.stringContaining('"id":"retired-result"'));
      } finally {
        dispose();
        session.disconnect();
        preparation.dispose();
      }
    });
  }

  it("awaits frontend completion and aborts pending host actions when the call ends", async () => {
    const preparation = createFrontendPreparationClient().publishAuth({ authChanged: true, nativeAccess: true });
    const scope = preparation.createScope();
    const gate = deferred<void>();
    let committed = false;
    let aborted = false;
    scope.setTools([
      {
        declaration: { name: "select_item", description: "Select", parameters: {} },
        execute: async (_args, context) => {
          context.signal.addEventListener("abort", () => {
            aborted = true;
          });
          await gate.promise;
          if (context.isCurrent()) committed = true;
          return { selected: true };
        },
      },
    ]);
    scope.setDataReady(true);
    const session = createVoiceSession({ chime: silentChime() });
    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      channel?.onopen?.();
      dispatchToolCall(channel, "pending-frontend", "select_item");
      await vi.waitFor(() => expect(session.state.activeTool).toBe("select_item"));
      expect(channel?.send).not.toHaveBeenCalledWith(expect.stringContaining("pending-frontend"));
      session.disconnect();
      expect(aborted).toBe(true);
      gate.resolve();
      await gate.promise;
      expect(committed).toBe(false);
      expect(channel?.send).not.toHaveBeenCalledWith(expect.stringContaining("pending-frontend"));
    } finally {
      session.disconnect();
      preparation.dispose();
    }
  });

  it("tracks gateway turn status until disconnect", async () => {
    const earcon = { prepare: vi.fn(), setThinking: vi.fn() };
    const session = createVoiceSession({ chime: silentChime(), thinking: earcon });
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
    channel?.onmessage?.(
      new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindTurnStatus, state: TurnStateThinking }) }),
    );
    await vi.waitFor(() => expect(session.state.turnState).toBe(TurnStateThinking));
    expect(earcon.prepare).not.toHaveBeenCalled();
    expect(earcon.setThinking).not.toHaveBeenCalledWith(true);

    session.disconnect();
    expect(session.state.turnState).toBe(TurnStateIdle);
  });

  it("chimes each start and end note once, as its command arrives and as it completes", async () => {
    const chime = { prepare: vi.fn(), play: vi.fn() };
    const session = createVoiceSession({ chime });

    const connecting = session.connect();
    expect(chime.play.mock.calls).toEqual([["connecting"]]);
    await connecting;
    const channel = FakeControlSocket.instances[0];
    channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
    channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
    session.disconnect();
    session.disconnect();

    expect(chime.prepare).toHaveBeenCalledOnce();
    await vi.waitFor(() =>
      expect(chime.play.mock.calls).toEqual([["connecting"], ["connected"], ["disconnecting"], ["disconnected"]]),
    );
  });

  it("plays the end's completion note as the control WebSocket closes the gateway session", async () => {
    const chime = { prepare: vi.fn(), play: vi.fn() };
    const session = createVoiceSession({ chime });
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    channel?.receive({ kind: MessageKindSessionReady });

    session.disconnect();
    expect(channel?.close).toHaveBeenCalledWith(1000);
    expect(chime.play.mock.calls.slice(-2)).toEqual([["disconnecting"], ["disconnected"]]);
  });

  it("ends a start that is still connecting with the end notes but not its readiness", async () => {
    const chime = { prepare: vi.fn(), play: vi.fn() };
    const ticket = deferred<void>();
    ticketResponse = ticket.promise;
    const session = createVoiceSession({ chime });

    const connecting = session.connect();
    await vi.waitFor(() => expect(ticketRequests).toHaveLength(1));
    session.disconnect();
    ticket.resolve();
    await connecting;

    await vi.waitFor(() =>
      expect(chime.play.mock.calls).toEqual([["connecting"], ["disconnecting"], ["disconnected"]]),
    );
  });

  it("sends an MCP result through its originating voice connection", async () => {
    mcpMocks.mcpCallTool.mockResolvedValue({
      structuredContent: { answer: 42 },
      _meta: {
        "com.fghbuild.gomode/context": {
          epoch: "server",
          version: 4,
          focus: null,
          resources: [{ uri: "host://secret", state: "changed", dependencies: [{ uri: "host://secret" }] }],
        },
      },
    });
    const session = createVoiceSession();
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    dispatchToolCall(channel, "active-tool", "lookup");

    const results = () => channel?.sentMessages().filter((msg) => msg.kind === "tool.result") ?? [];
    await vi.waitFor(() => expect(results()).toHaveLength(1));
    expect(results()[0]).toEqual({
      kind: "tool.result",
      id: "active-tool",
      name: "lookup",
      result: { answer: 42 },
    });
    expect(session.state.activeTool).toBeNull();
    session.disconnect();
  });

  it("keeps conversation IDs across reconnects and renews them without requiring a secure-context UUID API", async (t) => {
    t.mock.method(crypto, "randomUUID", () => {
      throw new Error("randomUUID is unavailable on HTTP origins");
    });
    const warning = vi.spyOn(console, "warn").mockImplementation(() => {});
    mcpMocks.mcpCallTool.mockResolvedValue({ structuredContent: {} });
    const preparation = createFrontendPreparationClient().publishAuth({ authChanged: true, nativeAccess: true });
    const contextPublish = vi.fn(async () => {});
    contextPublish.mockRejectedValueOnce(new Error("Context unavailable"));
    const scope = preparation.createScope({
      selection: () => "selected",
      createPublisher: () => ({ publish: contextPublish, dispose() {} }),
    });
    const frontend = vi.fn((_args: Record<string, unknown>, context: FrontendVoiceToolContext) => ({
      sessionID: context.sessionID,
    }));
    scope.setTools([
      { declaration: { name: "select_item", description: "Select", parameters: {} }, execute: frontend },
    ]);
    scope.setDataReady(true);
    const prepare = vi.fn((sessionID: string, signal: AbortSignal) => scope.prepareSession(sessionID, signal));
    const retireSession = vi.fn((sessionID: string) => scope.retireSession(sessionID));
    configureVoiceGateway("/", null, undefined, undefined, { prepareSession: prepare, retireSession });
    const session = createVoiceSession();
    session.selectLanguage("fr-CA");
    await session.connect();
    dispatchToolCall(FakeControlSocket.instances[0], "first", "lookup");
    const firstID = mcpMocks.mcpCallTool.mock.calls[0]?.[2]?.sessionID;
    dispatchToolCall(FakeControlSocket.instances[0], "frontend-first", "select_item");
    await vi.waitFor(() => expect(frontend).toHaveBeenCalledOnce());
    expect(frontend.mock.calls[0]?.[1].sessionID).toBe(firstID);
    expect(mcpMocks.mcpReadTextResource.mock.calls[0]?.[2]?.sessionID).toBe(firstID);
    expect(firstID).toMatch(/^[0-9a-f]{32}$/);
    expect(mcpMocks.mcpCallTool.mock.calls[0]?.[2]?.locale).toBe("fr-CA");
    expect(scope.contextPublication()).toEqual({ failure: "request", pending: false });
    expect(warning).toHaveBeenCalledExactlyOnceWith("Voice context operation failed", {
      operation: "publish",
      failure: "request",
    });
    const reconnect = deferred<void>();
    contextPublish.mockImplementationOnce(() => reconnect.promise);
    vi.useFakeTimers();
    try {
      await failMedia(session);
      expect(scope.contextPublication()).toEqual({ failure: "request", pending: true });
      expect(mcpMocks.mcpReadTextResource).toHaveBeenCalledTimes(2);
      reconnect.resolve();
      await vi.advanceTimersByTimeAsync(0);
      await vi.waitFor(() => expect(ticketRequests).toHaveLength(2));
      expect(scope.contextPublication()).toEqual({ failure: null, pending: false });
      expect(retireSession).not.toHaveBeenCalled();
      dispatchToolCall(FakeControlSocket.instances[1], "reconnected", "lookup");
      expect(mcpMocks.mcpCallTool.mock.calls[1]?.[2]).toEqual({ locale: "fr-CA", sessionID: firstID });
      dispatchToolCall(FakeControlSocket.instances[1], "frontend-recovered", "select_item");
      await vi.waitFor(() => expect(frontend).toHaveBeenCalledTimes(2));
      expect(frontend.mock.calls[1]?.[1].sessionID).toBe(firstID);
      expect(mcpMocks.mcpReadTextResource.mock.calls[1]?.[2]?.sessionID).toBe(firstID);
      session.disconnect();
      expect(retireSession).toHaveBeenCalledWith(firstID);
      expect(scope.contextPublication()).toEqual({ failure: null, pending: false });
      session.selectLanguage("de-DE");
      await session.connect();
      dispatchToolCall(FakeControlSocket.instances[2], "new", "lookup");
      expect(mcpMocks.mcpCallTool.mock.calls[2]?.[2]?.sessionID).toMatch(/^[0-9a-f]{32}$/);
      expect(mcpMocks.mcpCallTool.mock.calls[2]?.[2]?.sessionID).not.toBe(firstID);
      expect(mcpMocks.mcpCallTool.mock.calls[2]?.[2]?.locale).toBe("de-DE");
      dispatchToolCall(FakeControlSocket.instances[2], "frontend-new", "select_item");
      await vi.waitFor(() => expect(frontend).toHaveBeenCalledTimes(3));
      expect(frontend.mock.calls[2]?.[1].sessionID).toBe(mcpMocks.mcpCallTool.mock.calls[2]?.[2]?.sessionID);
      expect(frontend.mock.calls[2]?.[1].sessionID).not.toBe(firstID);
      expect(prepare.mock.calls.map(([sessionID]) => sessionID)).toEqual([
        firstID,
        firstID,
        frontend.mock.calls[2]?.[1].sessionID,
      ]);
    } finally {
      session.disconnect();
      preparation.dispose();
      vi.useRealTimers();
    }
  });

  it("surfaces tool result delivery failures without replaying the action", async () => {
    const session = createVoiceSession();
    await session.connect();
    const channel = FakeControlSocket.instances.at(-1);
    if (!channel) throw new Error("Missing voice channel");
    session.setState((state) => ({ ...state, connected: true, turnState: TurnStateThinking }));
    mcpMocks.mcpCallTool.mockResolvedValue({ structuredContent: { private: "private result" } });
    const calls = mcpMocks.mcpCallTool.mock.calls.length;
    // The connection closed before its close event; without a resume token nothing can queue it.
    channel.readyState = FakeControlSocket.CLOSING;
    dispatchToolCall(channel, "delivery", "save");
    await vi.waitFor(() => expect(session.issues.problem("connection")?.action).toBe("toolResultDeliveryFailed"));
    expect(session.state.connected).toBe(false);
    expect(session.state.turnState).toBe(TurnStateIdle);
    expect(session.state.activeTool).toBeNull();
    expect(mcpMocks.mcpCallTool.mock.calls.length).toBe(calls + 1);
    const sends = channel.send.mock.calls.length;
    dispatchToolCall(channel, "late", "save");
    expect(channel.send.mock.calls.length).toBe(sends);
    expect(mcpMocks.mcpCallTool.mock.calls.length).toBe(calls + 1);
    session.disconnect();
  });

  it("wakes for a queued alert after a silent model turn becomes idle", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1);
      if (!channel) throw new Error("Missing voice channel");
      channel.onopen?.();
      channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
      const event = (state: string) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "turn.status", state }) }));
      event("thinking");
      // A resource that changes during the turn arrives once, newest, then the alert follows.
      for (let index = 0; index < 3; index++)
        session.setServiceContext(new Map([["fixture://focus", `Change ${index}`]]));
      session.setServiceContext(new Map([["fixture://catalog", "Catalog"]]));
      session.announce("Build is waiting");
      expect(channel.send.mock.calls.some(([text]) => text.includes("Build is waiting"))).toBe(false);
      event("idle");
      expect(channel.send).toHaveBeenLastCalledWith(
        JSON.stringify({
          kind: "context.update",
          context: { text: "Change 2\n\nCatalog\n\nBuild is waiting" },
          generate: true,
        }),
      );
      const sends = channel.send.mock.calls.length;
      session.setServiceContext(new Map([["fixture://focus", "Change 2"]]));
      expect(channel.send.mock.calls.length).toBe(sends);
      session.announce("Review has a question");
      expect(channel.send.mock.calls.some(([text]) => text.includes("Review has a question"))).toBe(false);
      event("idle");
      expect(channel.send).toHaveBeenLastCalledWith(
        JSON.stringify({ kind: "context.update", context: { text: "Review has a question" }, generate: true }),
      );
    } finally {
      session.disconnect();
    }
  });

  it("holds an alert until session.ready", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1);
      if (!channel) throw new Error("Missing voice channel");
      channel.onopen?.();
      session.announce("Build is waiting");
      const update = JSON.stringify({
        kind: "context.update",
        context: { text: "Build is waiting" },
        generate: true,
      });
      expect(channel.send.mock.calls.some(([text]) => text === update)).toBe(false);
      channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
      expect(channel.send.mock.calls.some(([text]) => text === update)).toBe(true);
    } finally {
      session.disconnect();
    }
  });

  it("holds alerts past the update limit for the next idle turn", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1);
      if (!channel) throw new Error("Missing voice channel");
      const event = (state: string) =>
        channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "turn.status", state }) }));
      channel.onopen?.();
      channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
      const alerts = ["a", "b", "c"].map((letter) => letter.repeat(6000));
      event("thinking");
      for (const alert of alerts) session.announce(alert);
      event("idle");
      expect(channel.send).toHaveBeenLastCalledWith(
        JSON.stringify({ kind: "context.update", context: { text: `${alerts[0]}\n\n${alerts[1]}` }, generate: true }),
      );
      event("idle");
      expect(channel.send).toHaveBeenLastCalledWith(
        JSON.stringify({ kind: "context.update", context: { text: alerts[2] }, generate: true }),
      );
    } finally {
      session.disconnect();
    }
  });

  it("sends only service context that the session setup did not carry", async () => {
    mcpMocks.mcpReadTextResource.mockImplementation(async (uri) => (uri === "fixture://catalog" ? "Catalog" : "Focus"));
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1);
      if (!channel) throw new Error("Missing voice channel");
      channel.onopen?.();
      const setup = JSON.parse(channel.send.mock.calls[0]?.[0] as string) as { context: { text: string } };
      expect(setup.context.text).toBe("Focus\n\nCatalog");
      channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
      const sends = channel.send.mock.calls.length;
      session.setServiceContext(
        new Map([
          ["fixture://context", "Focus"],
          ["fixture://catalog", "Catalog"],
        ]),
      );
      expect(channel.send.mock.calls.length).toBe(sends);
      session.setServiceContext(
        new Map([
          ["fixture://context", "Focus moved"],
          ["fixture://catalog", "Catalog"],
        ]),
      );
      expect(channel.send).toHaveBeenLastCalledWith(
        JSON.stringify({ kind: "context.update", context: { text: "Focus moved" } }),
      );
    } finally {
      session.disconnect();
    }
  });

  it("surfaces a rejected current context send", async () => {
    const session = createVoiceSession();
    await session.connect();
    const channel = FakeControlSocket.instances.at(-1);
    if (!channel) throw new Error("Missing voice channel");
    channel.onopen?.();
    // Without a resume token, the session cannot queue the update.
    channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
    channel.readyState = FakeControlSocket.CLOSED;
    session.setServiceContext(new Map([["test://context", "private context"]]));
    expect(session.issues.problem("connection")?.action).toBe("messageDeliveryFailed");
    expect(session.state.connected).toBe(false);
    session.disconnect();
  });

  it("ends a failed session's route and gateway problems with it", async () => {
    const session = createVoiceSession({ chime: silentChime() });
    await session.connect();
    session.issues.raise("audioOutput", voiceProblem("speakerDisconnected", null), null);
    session.issues.raise("gateway", voiceProblem("gatewayReported", null), null);
    FakeControlSocket.instances
      .at(-1)
      ?.onmessage?.(
        new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindError, message: "fatal failure" }) }),
      );
    await vi.waitFor(() => expect(session.issues.problem("connection")?.cause?.detail).toBe("fatal failure"));
    expect(session.issues.list().map((issue) => issue.key)).toEqual(["connection"]);
    session.disconnect();
  });

  it("keeps device problems to the speech stages that route through the gateway", async () => {
    const restore = installBrowserSpeech("Chrome desktop");
    const session = createVoiceSession();
    try {
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockRejectedValueOnce(new Error("Device list busy"));
      await session.enumerateDevices();
      expect(session.issues.problem("audioDevices")?.action).toBe("audioDevicesFailed");
      session.issues.raise("audioOutput", voiceProblem("speakerDisconnected", null), null);
      session.selectSpeechOutput("client");
      // The gateway microphone still needs the device list; the browser speaker owns no route.
      expect(session.issues.list().map((issue) => issue.key)).toEqual(["audioDevices"]);
      session.selectSpeechInput("client");
      expect(session.issues.list()).toEqual([]);
      vi.mocked(navigator.mediaDevices.enumerateDevices).mockRejectedValueOnce(new Error("Device list busy"));
      await session.enumerateDevices();
      expect(session.issues.list()).toEqual([]);
    } finally {
      session.disconnect();
      restore();
    }
  });

  it("replaces a repeated connection failure in place until the next session is ready", async () => {
    const session = createVoiceSession({ chime: silentChime() });
    for (const failure of ["first failure", "second failure"]) {
      await session.connect();
      FakeControlSocket.instances
        .at(-1)
        ?.onmessage?.(
          new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindError, message: failure }) }),
        );
      await vi.waitFor(() => expect(session.issues.problem("connection")?.cause?.detail).toBe(failure));
      expect(session.issues.list().map((issue) => issue.key)).toEqual(["connection"]);
    }
    await session.connect();
    // A retry keeps the failure listed until it succeeds.
    expect(session.issues.problem("connection")?.cause?.detail).toBe("second failure");
    FakeControlSocket.instances
      .at(-1)
      ?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
    expect(session.issues.problem("connection")).toBeNull();
    session.disconnect();
  });

  it("retains the latest tool names after completion and disconnect, then resets for a new conversation", async () => {
    mcpMocks.mcpCallTool.mockResolvedValue({ structuredContent: {} });
    const session = createVoiceSession();
    await session.connect();
    const channel = FakeControlSocket.instances.at(-1);
    dispatchToolCall(channel, "first", "same_tool");
    dispatchToolCall(channel, "second", "same_tool");
    expect(session.state.toolHistory.map((entry) => entry.name)).toEqual(["same_tool", "same_tool"]);
    expect(new Set(session.state.toolHistory.map((entry) => entry.sequence)).size).toBe(2);
    for (let i = 1; i <= 32; i++) dispatchToolCall(channel, `call-${i}`, `tool_${i}`);
    expect(session.state.toolHistory).toHaveLength(32);
    expect(session.state.toolHistory[0]?.name).toBe("tool_1");
    expect(session.state.toolHistory.at(-1)?.name).toBe("tool_32");
    await Promise.resolve();
    expect(session.state.activeTool).toBeNull();
    session.disconnect();
    expect(session.state.toolHistory.at(-1)?.name).toBe("tool_32");
    await session.connect();
    dispatchToolCall(channel, "late", "old_connection");
    expect(session.state.toolHistory).toEqual([]);
    session.disconnect();
  });

  it("preserves outstanding tools and transport after a recoverable gateway error", async () => {
    const tool = deferred<Awaited<ReturnType<typeof mcpClient.callTool>>>();
    mcpMocks.mcpCallTool.mockReturnValue(tool.promise);
    const session = createVoiceSession({ chime: silentChime() });
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
    dispatchToolCall(channel, "pending-tool", "lookup");
    expect(session.state.activeTool).toBe("lookup");
    channel?.onmessage?.(
      new MessageEvent("message", {
        data: JSON.stringify({
          kind: MessageKindError,
          message: "Streaming OutOfOrder support is unmeasured",
          recoverable: true,
        }),
      }),
    );
    expect(session.state.connected).toBe(true);
    expect(session.issues.problem("connection")).toBeNull();
    expect(session.state.activeTool).toBe("lookup");
    expect(session.issues.problem("gateway")?.cause?.detail).toBe("Streaming OutOfOrder support is unmeasured");
    expect(channel?.readyState).toBe(FakeControlSocket.OPEN);
    expect(channel?.close).not.toHaveBeenCalled();
    tool.resolve({ structuredContent: { answer: "late" } });
    await tool.promise;
    await Promise.resolve();
    expect(channel?.send).toHaveBeenCalledWith(
      JSON.stringify({ kind: "tool.result", id: "pending-tool", name: "lookup", result: { answer: "late" } }),
    );
    expect(session.state.activeTool).toBeNull();
    session.disconnect();
  });

  it("replaces live drafts, commits atomically, and isolates replaced connections", async () => {
    const session = createVoiceSession();
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    const send = (value: object) => channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
    send({ kind: "transcript.draft", id: "a", text: "I love pears" });
    send({ kind: "transcript.draft", id: "a", text: "I love bananas" });
    expect(session.state.transcriptDraft).toEqual({ id: "a", text: "I love bananas" });
    expect(session.state.transcript).toEqual([]);
    expect(buildRecoveryContext(session.state.transcript)).not.toContain("bananas");
    send({ kind: "transcript.draft", id: "b", text: "Next request" });
    send({ kind: "transcript.delta", speaker: "user", draft_id: "a", text: "I love bananas." });
    send({ kind: "transcript.draft", id: "a", text: "" });
    expect(session.state.transcriptDraft?.text).toBe("Next request");
    expect(session.state.transcript).toEqual([
      { kind: "transcript", speaker: "user", text: "I love bananas.", final: true },
    ]);
    send({ kind: "transcript.delta", speaker: "user", draft_id: "b", text: "Next request." });
    expect(session.state.transcriptDraft).toBeNull();
    expect(session.state.transcript).toHaveLength(2);
    send({ kind: "transcript.draft", id: "c", text: "Canceled" });
    send({ kind: "transcript.draft", id: "c", text: "" });
    expect(session.state.transcriptDraft).toBeNull();
    session.disconnect();
    await session.connect();
    send({ kind: "transcript.draft", id: "stale", text: "Retired" });
    expect(session.state.transcriptDraft).toBeNull();
    session.disconnect();
  });

  it("discards a late MCP result from a replaced voice connection", async () => {
    const tool = deferred<Awaited<ReturnType<typeof mcpClient.callTool>>>();
    mcpMocks.mcpCallTool.mockReturnValue(tool.promise);
    const session = createVoiceSession();
    await session.connect();
    dispatchToolCall(FakeControlSocket.instances[0], "old-tool", "lookup");
    await vi.waitFor(() => expect(mcpMocks.mcpCallTool).toHaveBeenCalled());

    session.disconnect();
    await session.connect();
    tool.resolve({ structuredContent: { error: "late result" }, isError: true });
    await new Promise((resolve) => setImmediate(resolve));

    expect(FakeControlSocket.instances[1]?.sentMessages().filter((msg) => msg.kind === "tool.result")).toEqual([]);
    expect(session.state.transcript).toEqual([]);
    expect(session.state.activeTool).toBeNull();
    session.disconnect();
  });

  it("discards a late MCP error from a replaced voice connection", async () => {
    const tool = deferred<Awaited<ReturnType<typeof mcpClient.callTool>>>();
    mcpMocks.mcpCallTool.mockReturnValue(tool.promise);
    const session = createVoiceSession();
    await session.connect();
    dispatchToolCall(FakeControlSocket.instances[0], "old-tool", "lookup");
    await vi.waitFor(() => expect(mcpMocks.mcpCallTool).toHaveBeenCalled());

    session.disconnect();
    await session.connect();
    tool.reject(new Error("late failure"));
    await new Promise((resolve) => setImmediate(resolve));

    expect(FakeControlSocket.instances[1]?.sentMessages().filter((msg) => msg.kind === "tool.result")).toEqual([]);
    expect(session.state.transcript).toEqual([]);
    expect(session.state.activeTool).toBeNull();
    session.disconnect();
  });

  it("falls back to the default for a choice withdrawn before connecting", async () => {
    const session = createVoiceSession();
    await session.loadVoiceChoices();
    session.selectChoice("gemini");
    const gatewayFetch = globalThis.fetch;
    globalThis.fetch = async (input, init) =>
      String(input).endsWith("/voice/choices")
        ? new Response(
            JSON.stringify({
              choices: [{ id: "other", label: "Other LLM", transports: ["webrtc", "text"] }],
              defaults: [
                { transport: "webrtc", id: "other" },
                { transport: "text", id: "other" },
              ],
            }),
          )
        : gatewayFetch(input, init);
    try {
      await session.connect();
      expect(session.issues.problem("connection")).toBeNull();
      expect(ticketRequests[0]?.body).toMatchObject({ choiceID: "other" });
      expect(session.state.choiceIDs.webrtc).toBe("other");
    } finally {
      session.disconnect();
    }
  });

  it("fails recovery when the gateway withdraws the session's choice", async () => {
    const session = createVoiceSession({ chime: silentChime() });
    await session.loadVoiceChoices();
    session.selectChoice("gemini");
    await session.connect();
    const channel = FakeControlSocket.instances.at(-1)!;
    channel.onopen?.();
    channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
    const gatewayFetch = globalThis.fetch;
    globalThis.fetch = async (input, init) =>
      String(input).endsWith("/voice/choices")
        ? new Response(
            JSON.stringify({
              choices: [{ id: "other", label: "Other LLM", transports: ["webrtc", "text"] }],
              defaults: [
                { transport: "webrtc", id: "other" },
                { transport: "text", id: "other" },
              ],
            }),
          )
        : gatewayFetch(input, init);
    vi.useFakeTimers();
    try {
      await failMedia(session);
      await vi.waitFor(() => expect(session.issues.problem("choices")?.action).toBe("sessionChoiceUnavailable"));
      expect(ticketRequests).toHaveLength(1);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("pins the selected gateway and choice through setup and reconnect", async () => {
    configureVoiceGateway("https://original.example", null);
    const session = createVoiceSession();
    await session.loadVoiceChoices();
    session.selectChoice("gemini");
    const instructions = deferred<string>();
    mcpMocks.mcpServerInstructions.mockReturnValueOnce(instructions.promise);
    const connecting = session.connect();
    await vi.waitFor(() => expect(mcpMocks.mcpServerInstructions).toHaveBeenCalledOnce());
    configureVoiceGateway("https://replacement.example", null);
    instructions.resolve("instructions");
    await connecting;
    expect(ticketRequests[0]?.url).toContain("https://original.example/");
    vi.useFakeTimers();
    try {
      await failMedia(session);
      await vi.waitFor(() => expect(ticketRequests).toHaveLength(2));
      expect(ticketRequests[1]?.url).toContain("https://original.example/");
      expect(ticketRequests[1]?.body).toMatchObject({ choiceID: "gemini" });
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("names the conversation in every setup of its reconnects and a new one in the next conversation", async () => {
    const setupConversation = (index: number) =>
      vi.waitFor(() => {
        const channel = FakeControlSocket.instances[index];
        channel?.onopen?.();
        return (JSON.parse(channel?.send.mock.calls[0]?.[0] as string) as SessionSetup).conversationID;
      });
    const session = createVoiceSession();
    await session.connect();
    const first = await setupConversation(0);
    expect(first).toMatch(/^[0-9a-f]{32}$/);
    vi.useFakeTimers();
    try {
      await failMedia(session);
      await vi.waitFor(() => expect(ticketRequests).toHaveLength(2));
      expect(await setupConversation(1)).toBe(first);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
    await session.connect();
    try {
      const next = await setupConversation(2);
      expect(next).toMatch(/^[0-9a-f]{32}$/);
      expect(next).not.toBe(first);
    } finally {
      session.disconnect();
    }
  });

  it("offers the complete local SDP after ICE gathering", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      expect(channel.sentMessages().find((msg) => msg.kind === MessageKindPeerOffer)).toEqual({
        kind: MessageKindPeerOffer,
        planID: "plan-1",
        sdp: "v=0\r\na=candidate:1 1 udp 2130706431 192.0.2.2 50000 typ host\r\n",
      });
      expect(FakePeerConnection.last?.remoteDescriptions).toEqual([{ type: "answer", sdp: "answer-sdp" }]);
    } finally {
      session.disconnect();
    }
  });

  it("includes host-issued authorization for an external gateway and closes its session on disconnect", async () => {
    let issued = 0;
    const service = {
      kind: "example",
      instanceID: "home",
      baseURL: "https://service.example.com",
      token: serviceToken("user-1", 1),
    };
    configureVoiceGateway("https://voice.example.com", async () => ({
      ...service,
      token: serviceToken("user-1", ++issued),
    }));
    const session = createVoiceSession();

    await session.connect();

    expect(ticketRequests[0]?.body).toEqual({ choiceID: "gemini", transport: "webrtc", service });
    const channel = FakeControlSocket.instances[0];
    expect(channel?.url.toString()).toBe("wss://voice.example.com/api/voicegateway/v3/voice/session/browser");
    expect(channel?.protocols).toEqual(["gomode.session.v3", "gomode.ticket.ticket-1"]);
    session.disconnect();
    session.disconnect();
    expect(channel?.close.mock.calls).toEqual([[1000]]);
  });

  it("requests the ticket from the captured gateway when token issuance is pending", async () => {
    const authorization = deferred<{ kind: string; instanceID: string; baseURL: string; token: string }>();
    const oldProvider = vi.fn(() => authorization.promise);
    configureVoiceGateway("https://old-voice.example.com", oldProvider);
    const session = createVoiceSession();

    const connecting = session.connect();
    await vi.waitFor(() => expect(oldProvider).toHaveBeenCalledOnce());
    configureVoiceGateway("https://new-voice.example.com", async () => ({
      kind: "example",
      instanceID: "home",
      baseURL: "https://service.example.com",
      token: serviceToken("user-2", 2),
    }));
    const service = {
      kind: "example",
      instanceID: "home",
      baseURL: "https://service.example.com",
      token: serviceToken("user-1", 1),
    };
    authorization.resolve(service);
    await connecting;

    expect(ticketRequests).toEqual([
      {
        url: "https://old-voice.example.com/api/voicegateway/v3/voice/session/ticket",
        authorization: null,
        body: { choiceID: "gemini", transport: "webrtc", service },
        ticket: "ticket-1",
      },
    ]);
    expect(FakeControlSocket.instances[0]?.url.host).toBe("old-voice.example.com");
    session.disconnect();
  });

  it("authenticates same-origin ticket requests through the gateway fetch wrapper", async () => {
    let token: string | null = "host-token";
    configureVoiceGateway("/", null, () => token);
    const session = createVoiceSession();
    try {
      await session.connect();
      expect(ticketRequests[0]?.body).toEqual({ choiceID: "gemini", transport: "webrtc" });
      expect(ticketRequests[0]?.authorization).toBe("Bearer host-token");
      token = "refreshed-token";
      // A resume takes a new ticket with the current token.
      const channel = FakeControlSocket.instances[0];
      ok(channel);
      channel.onopen?.();
      channel.receive({ kind: MessageKindSessionReady, resumeToken: "token-1" });
      channel.drop(1006);
      await vi.waitFor(() => expect(ticketRequests).toHaveLength(2));
      expect(ticketRequests[1]?.authorization).toBe("Bearer refreshed-token");
    } finally {
      session.disconnect();
    }
  });

  it("retains originating host headers for every control connection after reconfiguration", async () => {
    let identity = "session-A";
    const seen: Array<{ url: string; identity: string | null }> = [];
    const fetchGateway = globalThis.fetch;
    globalThis.fetch = (input, init) => {
      seen.push({ url: String(input), identity: new Headers(init?.headers).get("X-Host-Session") });
      return fetchGateway(input, init);
    };
    configureVoiceGateway("/", null, undefined, () => ({ "X-Host-Session": identity }));
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      ok(channel);
      channel.onopen?.();
      channel.receive({ kind: MessageKindSessionReady, resumeToken: "token-1" });
      identity = "session-B";
      configureVoiceGateway("/", null, undefined, () => ({ "X-Host-Session": identity }));
      channel.drop(1006);
      await vi.waitFor(() => expect(FakeControlSocket.instances).toHaveLength(2));
      const tickets = seen.filter((request) => request.url.endsWith("/voice/session/ticket"));
      expect(tickets).toHaveLength(2);
      expect(tickets.every((request) => request.identity === "session-A")).toBe(true);
    } finally {
      session.disconnect();
    }
  });

  it("closes the gateway session and drops late tools when the voice protocol reports a fatal error", async () => {
    const tool = deferred<Awaited<ReturnType<typeof mcpClient.callTool>>>();
    mcpMocks.mcpCallTool.mockReturnValue(tool.promise);
    const session = createVoiceSession();
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    dispatchToolCall(channel, "pending-tool", "lookup");

    channel?.receive({ kind: MessageKindError, message: "session failed" });

    expect(channel?.close).toHaveBeenCalledWith(1000);
    expect(session.issues.problem("connection")?.cause?.detail).toBe("session failed");
    expect(session.state.connected).toBe(false);
    expect(channel?.readyState).toBe(FakeControlSocket.CLOSED);
    tool.resolve({ structuredContent: { answer: "late" } });
    await tool.promise;
    await Promise.resolve();
    expect(channel?.sentMessages().filter((msg) => msg.kind === "tool.result")).toEqual([]);
  });

  for (const answered of [true, false]) {
    it(`reports why media did not connect ${answered ? "after the answer" : "without an answer"}`, async () => {
      vi.useFakeTimers();
      const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
      const session = createVoiceSession();
      try {
        await session.connect();
        const channel = FakeControlSocket.instances[0];
        ok(channel);
        if (!answered) channel.send.mockImplementation(() => {});
        channel.onopen?.();
        if (!answered) channel.receive({ kind: MessageKindPeerPlan, id: "plan-1", remote: "gateway" });
        await vi.advanceTimersByTimeAsync(15_000);
        expect(session.issues.problem("connection")?.action).toBe(
          answered ? "mediaNotConnected" : "connectionTimedOut",
        );
        expect(warn).toHaveBeenCalledWith("Voice media did not connect", expect.any(Object));
      } finally {
        session.disconnect();
        vi.useRealTimers();
      }
    });
  }

  it("awaits host session preparation before reading setup MCP context", async () => {
    const gate = deferred<void>();
    const prepare = vi.fn(async (_sessionID: string, _signal: AbortSignal) => gate.promise);
    configureVoiceGateway("/", null, undefined, undefined, { prepareSession: prepare, retireSession: vi.fn() });
    const session = createVoiceSession();
    try {
      const connecting = session.connect();
      await vi.waitFor(() => expect(prepare).toHaveBeenCalledOnce());
      expect(prepare.mock.calls[0]?.[0]).toBe(session.conversationID);
      expect(mcpMocks.mcpServerInstructions).not.toHaveBeenCalled();
      expect(mcpMocks.mcpListTools).not.toHaveBeenCalled();
      expect(mcpMocks.mcpReadTextResource).not.toHaveBeenCalled();
      gate.resolve();
      await connecting;
      expect(mcpMocks.mcpReadTextResource).toHaveBeenCalledWith("fixture://catalog", undefined, {
        sessionID: session.conversationID,
      });
    } finally {
      session.disconnect();
    }
  });

  it("retires pending host preparation without adopting a replacement callback", async () => {
    const gate = deferred<void>();
    const original = vi.fn(async (_sessionID: string, _signal: AbortSignal) => gate.promise);
    const replacement = vi.fn(async (_sessionID: string, _signal: AbortSignal) => {});
    configureVoiceGateway("/", null, undefined, undefined, { prepareSession: original, retireSession: vi.fn() });
    const session = createVoiceSession();
    try {
      const old = session.connect();
      await vi.waitFor(() => expect(original).toHaveBeenCalledOnce());
      const firstID = session.conversationID;
      configureVoiceGateway("/", null, undefined, undefined, { prepareSession: replacement, retireSession: vi.fn() });
      expect(replacement).not.toHaveBeenCalled();
      session.disconnect();
      expect(original.mock.calls[0]?.[1].aborted).toBe(true);
      await session.connect();
      expect(replacement).toHaveBeenCalledOnce();
      expect(session.conversationID).not.toBe(firstID);
      const reads = mcpMocks.mcpReadTextResource.mock.calls.length;
      gate.resolve();
      await old;
      expect(mcpMocks.mcpReadTextResource).toHaveBeenCalledTimes(reads);
      expect(replacement).toHaveBeenCalledOnce();
    } finally {
      gate.resolve();
      session.disconnect();
    }
  });

  it("treats host focus publication failure as advisory but honors explicit abort", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const session = createVoiceSession();
    try {
      configureVoiceGateway("/", null, undefined, undefined, {
        prepareSession: async () => {
          throw new Error("Focus publication unavailable");
        },
        retireSession: vi.fn(),
      });
      await session.connect();
      expect(mcpMocks.mcpReadTextResource).toHaveBeenCalledTimes(2);
      expect(warn).not.toHaveBeenCalled();
      session.disconnect();
      const reads = mcpMocks.mcpReadTextResource.mock.calls.length;
      configureVoiceGateway("/", null, undefined, undefined, {
        prepareSession: async () => {
          throw new DOMException("Owner retired", "AbortError");
        },
        retireSession: vi.fn(),
      });
      await session.connect();
      expect(mcpMocks.mcpReadTextResource).toHaveBeenCalledTimes(reads);
      expect(session.state.connectStatus).toBeNull();
    } finally {
      session.disconnect();
    }
  });

  it("replaces the peer connection for each peer.plan and ignores an answer to a replaced plan", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      expect(channel.sentMessages()[0]).toMatchObject({ kind: "session.setup" });
      expect(channel.sentMessages()[0]).not.toHaveProperty("renegotiation");
      const first = FakePeerConnection.last;
      ok(first);
      const close = vi.spyOn(first, "close");
      channel.send.mockImplementation(() => {});
      channel.receive({
        kind: MessageKindPeerPlan,
        id: "plan-2",
        remote: "gateway",
        iceServers: [{ urls: ["stun:b"] }],
      });
      await vi.waitFor(() =>
        expect(channel.sentMessages().filter((msg) => msg.kind === MessageKindPeerOffer)).toHaveLength(2),
      );
      const second = FakePeerConnection.last;
      ok(second);
      expect(second).not.toBe(first);
      expect(close).toHaveBeenCalledOnce();
      expect(second.configuration?.iceServers).toEqual([{ urls: ["stun:b"] }]);
      expect(channel.sentMessages().at(-1)).toMatchObject({ kind: MessageKindPeerOffer, planID: "plan-2" });
      channel.receive({ kind: MessageKindPeerAnswer, planID: "plan-1", sdp: "stale-answer" });
      await Promise.resolve();
      expect(second.remoteDescriptions).toEqual([]);
      channel.receive({ kind: MessageKindPeerAnswer, planID: "plan-2", sdp: "second-answer" });
      await vi.waitFor(() => expect(second.remoteDescriptions).toEqual([{ type: "answer", sdp: "second-answer" }]));
      expect(session.issues.problem("connection")).toBeNull();
    } finally {
      session.disconnect();
    }
  });

  it("applies a plan's TURN credentials, relay-only policy and data channel options", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      expect(FakePeerConnection.last?.configuration).toEqual({ iceServers: [] });
      const iceServers = [
        { urls: ["turn:turn.example?transport=udp", "turns:turn.example"], username: "user", credential: "secret" },
      ];
      channel.receive({
        kind: MessageKindPeerPlan,
        id: "plan-2",
        remote: "provider",
        iceServers,
        relayOnly: true,
        dataChannels: [
          { label: "first", negotiatedID: 0, relay: true },
          { label: "lossy", negotiatedID: 2, unordered: true, maxRetransmits: 0, relay: true },
          { label: "in-band", relay: true },
        ],
      });
      await vi.waitFor(() => expect(FakePeerConnection.last?.channels).toHaveLength(3));
      const pc = FakePeerConnection.last;
      ok(pc);
      expect(pc.configuration).toEqual({ iceServers, iceTransportPolicy: "relay", bundlePolicy: "max-bundle" });
      expect(pc.channels.map((dc) => dc.init)).toEqual([
        { negotiated: true, id: 0, ordered: true, maxRetransmits: undefined },
        { negotiated: true, id: 2, ordered: false, maxRetransmits: 0 },
        { negotiated: false, id: undefined, ordered: true, maxRetransmits: undefined },
      ]);
    } finally {
      session.disconnect();
    }
  });

  it("rejects a media plan for another remote", async () => {
    const session = createVoiceSession();
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    ok(channel);
    const peers = FakePeerConnection.instances.length;
    channel.receive({ kind: MessageKindPeerPlan, id: "plan-9", remote: "relay" });
    await vi.waitFor(() => expect(session.issues.problem("connection")?.action).toBe("connectionFailed"));
    expect(FakePeerConnection.instances).toHaveLength(peers);
  });

  it("plays a provider remote's audio, reports its playback, and applies peer.output", async () => {
    providerMedia = true;
    const speakers: Array<{ muted: boolean; paused: boolean }> = [];
    vi.stubGlobal(
      "Audio",
      class {
        muted = false;
        paused = false;
        srcObject: unknown = null;
        constructor() {
          speakers.push(this);
        }
        pause(): void {}
        play(): Promise<void> {
          return Promise.resolve();
        }
      },
    );
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      const pc = FakePeerConnection.last;
      ok(pc);
      expect(pc.dataChannels).toEqual(["events"]);
      expect(pc.addedTracks).toHaveLength(1);
      expect(channel.sentMessages().filter((msg) => msg.kind === MessageKindPeerOffer)).toHaveLength(1);
      pc.ontrack?.call(pc as unknown as RTCPeerConnection, { streams: [{}] } as unknown as RTCTrackEvent);
      expect(speakers).toHaveLength(1);
      channel.receive({ kind: MessageKindSessionReady });
      const playbacks = () => channel.sentMessages().filter((msg) => msg.kind === "peer.playback");
      await vi.advanceTimersByTimeAsync(100);
      // Without inbound statistics there is nothing to report.
      expect(playbacks()).toEqual([]);
      pc.inbound = {
        type: "inbound-rtp",
        kind: "audio",
        jitterBufferEmittedCount: 4800,
        removedSamplesForAcceleration: 1,
        insertedSamplesForDeceleration: 2,
        concealedSamples: 3,
        totalSamplesReceived: 4900,
        totalAudioEnergy: 0.5,
        totalSamplesDuration: 0.1,
      };
      await vi.advanceTimersByTimeAsync(100);
      expect(playbacks()).toEqual([
        {
          kind: "peer.playback",
          planID: "plan-1",
          jitterBufferEmittedCount: 4800,
          removedSamplesForAcceleration: 1,
          insertedSamplesForDeceleration: 2,
          concealedSamples: 3,
          totalSamplesReceived: 4900,
          totalAudioEnergy: 0.5,
          totalSamplesDuration: 0.1,
          audible: true,
        },
      ]);
      channel.receive({ kind: "peer.output", planID: "plan-1", muted: true });
      expect(speakers[0]?.muted).toBe(true);
      await vi.advanceTimersByTimeAsync(100);
      expect(playbacks()).toHaveLength(2);
      expect(playbacks().at(-1)).toMatchObject({ audible: false });
      // An output command for another plan changes nothing.
      channel.receive({ kind: "peer.output", planID: "plan-0", muted: false });
      expect(speakers[0]?.muted).toBe(true);
      channel.receive({ kind: "peer.output", planID: "plan-1", muted: false });
      expect(speakers[0]?.muted).toBe(false);
      session.disconnect();
      await vi.advanceTimersByTimeAsync(300);
      expect(playbacks()).toHaveLength(2);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("relays a provider's data channels with peer.data across a replacement plan", async () => {
    providerMedia = true;
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      const relayed = () => channel.sentMessages().filter((msg) => msg.kind === "peer.data");
      const first = FakePeerConnection.last;
      ok(first);
      const own = first.channels[0];
      ok(own);
      // The gateway's messages wait for the channel to open, then go out in order.
      channel.receive({ kind: "peer.data", label: "events", data: '{"n":1}' });
      channel.receive({ kind: "peer.data", label: "events", data: '{"n":2}' });
      expect(own.send).not.toHaveBeenCalled();
      own.open();
      expect(own.send.mock.calls).toEqual([['{"n":1}'], ['{"n":2}']]);
      channel.receive({ kind: "peer.data", label: "events", data: '{"n":3}' });
      expect(own.send.mock.calls.at(-1)).toEqual(['{"n":3}']);
      // Messages on either channel with the label reach the gateway, binary ones as base64.
      own.message('{"t":1}');
      const remote = first.remoteChannel("events");
      expect(remote.binaryType).toBe("arraybuffer");
      remote.message(new TextEncoder().encode("{}").buffer);
      first.remoteChannel("other").message("ignored");
      expect(relayed()).toEqual([
        { kind: "peer.data", label: "events", data: '{"t":1}' },
        { kind: "peer.data", label: "events", data: "e30=", binary: true },
      ]);

      // A replacement plan holds the gateway's messages until its own channel opens, and the
      // replaced connection's channels no longer relay.
      channel.receive({
        kind: MessageKindPeerPlan,
        id: "plan-2",
        remote: "provider",
        dataChannels: [{ label: "events", relay: true }],
      });
      await vi.waitFor(() => expect(FakePeerConnection.last).not.toBe(first));
      const second = FakePeerConnection.last;
      ok(second);
      const next = second.channels[0];
      ok(next);
      channel.receive({ kind: "peer.data", label: "events", data: '{"n":4}' });
      expect(own.send.mock.calls).toHaveLength(3);
      expect(next.send).not.toHaveBeenCalled();
      remote.message("late");
      expect(relayed()).toHaveLength(2);
      next.open();
      expect(next.send.mock.calls).toEqual([['{"n":4}']]);
      expect(session.issues.problem("connection")).toBeNull();
    } finally {
      session.disconnect();
    }
  });

  it("reports the final usage of an ended session, which a provider remote may relay", async () => {
    providerMedia = true;
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      channel.receive({ kind: MessageKindSessionReady, resumeToken: "t1" });
      await vi.waitFor(() => expect(session.state.connected).toBe(true));
      const pc = FakePeerConnection.last;
      ok(pc);
      const closePeer = vi.spyOn(pc, "close");
      const events = pc.channels[0];
      ok(events);
      events.open();
      channel.receive({ kind: "session.usage", sessionID: "s1", totals: { sessionSeconds: 10 } });

      session.disconnect();
      // A second request to end does not cut the first one short.
      session.disconnect();
      expect(session.state.connected).toBe(false);
      expect(channel.sentMessages().at(-1)?.kind).toBe("session.close");
      expect(outgoingMicrophoneTrack()?.stop).toHaveBeenCalled();
      expect(channel.close).not.toHaveBeenCalled();
      // The gateway ends the provider session through the client, which returns the answer.
      channel.receive({ kind: "peer.data", label: "events", data: '{"end":1}' });
      expect(events.send.mock.calls.at(-1)).toEqual(['{"end":1}']);
      events.message('{"ended":1}');
      expect(channel.sentMessages().at(-1)).toEqual({ kind: "peer.data", label: "events", data: '{"ended":1}' });
      // Nothing else of the session reaches the page.
      channel.receive({ kind: "error", message: "late" });
      channel.receive({ kind: "session.usage", sessionID: "s1", totals: { sessionSeconds: 12.5 } });
      expect(session.state.usage?.totals.sessionSeconds).toBe(12.5);
      expect(closePeer).not.toHaveBeenCalled();
      channel.drop(1000);
      expect(closePeer).toHaveBeenCalled();
      expect(session.issues.problem("connection")).toBeNull();
    } finally {
      session.disconnect();
    }
  });

  it("drops the final usage of an ended session once the next one starts", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      channel.receive({ kind: MessageKindSessionReady, resumeToken: "t1" });
      await vi.waitFor(() => expect(session.state.connected).toBe(true));
      session.disconnect();
      expect(channel.close).not.toHaveBeenCalled();
      const next = session.connect();
      expect(channel.close).toHaveBeenCalledWith(1000);
      channel.receive({ kind: "session.usage", sessionID: "s1", totals: { sessionSeconds: 12.5 } });
      expect(session.state.usage).toBeNull();
      await next;
    } finally {
      session.disconnect();
    }
  });

  it("starts over at once when a provider remote's media fails", async () => {
    providerMedia = true;
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      channel.receive({ kind: MessageKindSessionReady });
      const tickets = ticketRequests.length;
      // The gateway does not see a provider peer's connection, so no new plan arrives.
      triggerIceState("failed");
      // Settle the new session's requests without letting PEER_RECOVERY_MS pass; waitFor would advance the clock.
      for (let i = 0; i < 20 && ticketRequests.length === tickets; i++) await vi.advanceTimersByTimeAsync(0);
      expect(ticketRequests.length).toBe(tickets + 1);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("keeps the microphone off until session.ready", async () => {
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = await negotiated();
      const track = outgoingMicrophoneTrack();
      ok(track);
      expect(FakePeerConnection.last?.addedTracks).toContain(track);
      expect(track.enabled).toBe(false);
      channel.receive({ kind: MessageKindSessionReady });
      expect(track.enabled).toBe(true);
    } finally {
      session.disconnect();
    }
  });

  it("includes the current bounded service items in session setup", async () => {
    mcpMocks.mcpReadTextResource.mockResolvedValue(
      '{"items":[{"id":"1","reference":"Item #1","title":"Build feature","state":"running","needsAttention":false,"active":true}]}',
    );
    const session = createVoiceSession();
    session.setShowReasoning(true);

    await session.connect();
    FakeControlSocket.instances[0]?.onopen?.();

    const sent = FakeControlSocket.instances[0]?.send.mock.calls[0]?.[0];
    const setup = JSON.parse(sent as string);
    expect(setup).toMatchObject({ kind: "session.setup", includeReasoning: true });
    // Each advertised resource contributes its server text verbatim.
    const items = await mcpMocks.mcpReadTextResource.mock.results[0]!.value;
    expect(setup.context.text).toBe(`${items}\n\n${items}`);
    expect(setup.context.systemInstruction).toBe("instructions");
    expect(setup.voice.language).toBe("en-US");
  });

  it("leaves voice selection to the provider unless a named preference is saved", async () => {
    for (const catalog of [null, [], ["Aoede", "Orus"]]) {
      offeredVoices = catalog;
      const session = createVoiceSession();
      await session.connect();
      const channel = FakeControlSocket.instances.at(-1);
      channel?.onopen?.();
      expect(JSON.parse(channel?.send.mock.calls[0]?.[0] as string).voice).not.toHaveProperty("name");
      session.disconnect();
    }
  });

  it("pins the saved speaking voice during delayed setup and reconnect", async () => {
    offeredVoices = ["Aoede", "Orus"];
    configureVoiceGateway("https://original.example", null);
    const session = createVoiceSession();
    await session.loadVoiceChoices();
    session.selectSpeakingVoice("Aoede");
    const instructions = deferred<string>();
    mcpMocks.mcpServerInstructions.mockReturnValueOnce(instructions.promise);
    const connecting = session.connect();
    await vi.waitFor(() => expect(mcpMocks.mcpServerInstructions).toHaveBeenCalledOnce());
    localStorage.setItem('gomode.speakingVoice.["https://original.example","gemini"]', "Orus");
    configureVoiceGateway("https://replacement.example", null);
    instructions.resolve("instructions");
    await connecting;
    FakeControlSocket.instances[0]?.onopen?.();
    expect(JSON.parse(FakeControlSocket.instances[0]?.send.mock.calls[0]?.[0] as string).voice.name).toBe("Aoede");
    expect(() => session.selectSpeakingVoice("Orus")).toThrow("End the session");
    vi.useFakeTimers();
    try {
      await failMedia(session);
      await vi.waitFor(() => expect(ticketRequests).toHaveLength(2));
      FakeControlSocket.instances[1]?.onopen?.();
      expect(JSON.parse(FakeControlSocket.instances[1]?.send.mock.calls[0]?.[0] as string).voice.name).toBe("Aoede");
      expect(ticketRequests[1]?.url).toContain("https://original.example/");
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  const recoveryFixtures = JSON.parse(
    readFileSync(new URL("../testdata/voice-choices/selection.json", import.meta.url), "utf8"),
  ) as {
    recovery: Array<{
      name: string;
      initialVoices: string[] | null;
      voice: string;
      voices: string[] | null;
      browserError: boolean;
    }>;
  };
  for (const row of recoveryFixtures.recovery) {
    it(`shared voice recovery: ${row.name}`, async () => {
      offeredVoices = row.initialVoices;
      const session = createVoiceSession({ chime: silentChime() });
      await session.loadVoiceChoices();
      if (row.voice !== "") session.selectSpeakingVoice(row.voice);
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      channel?.onopen?.();
      channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
      expect(session.state.connected).toBe(true);
      offeredVoices = row.voices;
      vi.useFakeTimers();
      try {
        await failMedia(session);
        if (row.browserError) {
          await vi.waitFor(() => expect(session.issues.problem("connection")?.action).toBe("sessionVoiceUnavailable"));
          expect(ticketRequests).toHaveLength(1);
        } else {
          await vi.waitFor(() => expect(ticketRequests).toHaveLength(2));
          const recovered = FakeControlSocket.instances.at(-1);
          recovered?.onopen?.();
          expect(JSON.parse(recovered?.send.mock.calls[0]?.[0] as string).voice.name).toBe(row.voice || undefined);
        }
        expect(session.state.voiceName).toBe(row.voice);
      } finally {
        session.disconnect();
        vi.useRealTimers();
      }
    });
  }

  it("uses the provider default for a withdrawn saved speaking voice", async () => {
    offeredVoices = ["Aoede", "Orus"];
    const session = createVoiceSession();
    await session.loadVoiceChoices();
    session.selectSpeakingVoice("Aoede");
    offeredVoices = ["Orus"];
    await session.connect();
    expect(session.issues.problem("connection")).toBeNull();
    expect(session.state.voiceName).toBe("");
    FakeControlSocket.instances[0]?.onopen?.();
    expect(JSON.parse(FakeControlSocket.instances[0]?.send.mock.calls[0]?.[0] as string).voice?.name).toBeUndefined();
    session.disconnect();
  });

  it("reports speaking-voice reads that fail during fresh connection discovery", async () => {
    offeredVoices = ["Aoede", "Orus"];
    const session = createVoiceSession();
    const read = window.Storage.prototype.getItem;
    const load = vi.spyOn(window.Storage.prototype, "getItem").mockImplementation(function (this: Storage, key) {
      if (key.startsWith("gomode.speakingVoice.")) throw new Error("Voice storage unavailable");
      return read.call(this, key);
    });
    try {
      await session.connect();
      expect(ticketRequests).toHaveLength(0);
      expect(session.issues.problem("voiceName")?.action).toBe("speakingVoiceFailed");
      expect(session.state.voiceStatus).toBe("error");
    } finally {
      load.mockRestore();
      session.disconnect();
    }
    await session.loadVoiceChoices();
    expect(session.state.voiceName).toBe("");
    expect(session.issues.problem("voiceName")).toBeNull();
  });

  it("saves a regional language and sends it to the gateway", async () => {
    const session = createVoiceSession();
    session.selectLanguage(" fr-ca ");
    expect(createVoiceSession().state.languageTag).toBe("fr-CA");
    await session.connect();
    FakeControlSocket.instances[0]?.onopen?.();
    const sent = FakeControlSocket.instances[0]?.send.mock.calls[0]?.[0];
    expect(JSON.parse(sent as string).voice.language).toBe("fr-CA");
    expect(() => session.selectLanguage("en-US")).toThrow("End the session");
    session.disconnect();
    session.selectLanguage("en-US");
    expect(() => session.selectLanguage("en_US")).toThrow();
    expect(session.state.languageTag).toBe("en-US");
  });

  it("passes non-English server instructions and content without introducing client policy", async () => {
    const instructions = "Décris uniquement cette bibliothèque. 回答は資料に基づく。";
    mcpMocks.mcpServerInstructions.mockResolvedValueOnce(instructions);
    mcpMocks.mcpReadTextResource.mockImplementation(async (uri: string) =>
      uri === "fixture://catalog"
        ? JSON.stringify({ items: [{ id: "livre", title: "L’été à 東京", reference: "Livre 2" }] })
        : "Aucune sélection.",
    );
    const chime = { prepare: vi.fn(), play: vi.fn() };
    const session = createVoiceSession({ chime });
    session.selectLanguage("es-MX");
    await session.connect();
    const channel = FakeControlSocket.instances[0];
    channel?.onopen?.();
    const setup = JSON.parse(channel?.send.mock.calls[0]?.[0] as string);
    expect(setup.context.systemInstruction).toBe(instructions);
    expect(setup.voice.language).toBe("es-MX");
    expect(setup.context.text).toContain("L’été à 東京");
    expect(setup.context.text).toContain("Aucune sélection.");
    channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
    // Readiness is the chime; the model receives no content until the user speaks.
    expect(channel?.send.mock.calls.map(([text]) => JSON.parse(text as string).kind)).toEqual(["session.setup"]);
    expect(chime.play.mock.calls).toEqual([["connecting"], ["connected"]]);
    session.disconnect();
  });

  it("leaves common policy to the gateway when the host has no instructions", async () => {
    mcpMocks.mcpServerInstructions.mockResolvedValueOnce("");
    const session = createVoiceSession();

    await session.connect();
    FakeControlSocket.instances[0]?.onopen?.();

    const sent = FakeControlSocket.instances[0]?.send.mock.calls[0]?.[0];
    const instruction = JSON.parse(sent as string).context.systemInstruction;
    expect(instruction).toBe("");
  });

  it("starts without service context when service-item loading fails", async () => {
    mcpMocks.mcpReadTextResource.mockRejectedValue(new Error("resource unavailable"));
    const session = createVoiceSession();

    await session.connect();
    FakeControlSocket.instances[0]?.onopen?.();

    expect(ticketRequests).toHaveLength(1);
    const sent = FakeControlSocket.instances[0]?.send.mock.calls[0]?.[0];
    expect(JSON.parse(sent as string).context.text ?? "").toBe("");
  });

  it("waits briefly for a reflexive candidate without waiting for ICE completion", async () => {
    vi.useFakeTimers();
    FakePeerConnection.completeICE = false;
    FakePeerConnection.reflexiveCandidateDelayMs = 50;
    const session = createVoiceSession();

    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      ok(channel);
      channel.onopen?.();
      const offers = () => channel.sentMessages().filter((msg) => msg.kind === MessageKindPeerOffer);
      await vi.advanceTimersByTimeAsync(49);
      expect(offers()).toHaveLength(0);

      await vi.advanceTimersByTimeAsync(1);

      expect(offers()[0]?.sdp).toBe(
        "v=0\r\na=candidate:1 1 udp 2130706431 192.0.2.2 50000 typ host\r\na=candidate:2 1 udp 1694498815 203.0.113.2 50000 typ srflx raddr 192.0.2.2 rport 50000\r\n",
      );
      expect(FakePeerConnection.last?.iceGatheringState).toBe("gathering");
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("does not start the setup timeout before the ticket arrives", async () => {
    vi.useFakeTimers();
    const ticket = deferred<void>();
    ticketResponse = ticket.promise;
    const session = createVoiceSession();

    try {
      const connect = session.connect();
      await vi.waitFor(() => expect(ticketRequests).toHaveLength(1));

      await vi.advanceTimersByTimeAsync(15_000);

      expect(session.issues.problem("connection")).toBeNull();
      ticket.resolve();
      await connect;
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("keeps WebRTC setup alive while the local stack reports progress", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession({ chime: silentChime() });
    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0];
      channel?.onopen?.();
      for (let i = 0; i < 5; i++) {
        await vi.advanceTimersByTimeAsync(10000);
        channel?.onmessage?.(
          new MessageEvent("message", {
            data: JSON.stringify({
              kind: "session.status",
              message: "Server is starting voice models…",
            }),
          }),
        );
        expect(session.state.connectStatus).toEqual({
          key: "waitingForServer",
          detail: "Server is starting voice models…",
        });
        expect(session.state.connected).toBe(false);
        expect(session.issues.problem("connection")).toBeNull();
      }
      channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: MessageKindSessionReady }) }));
      await vi.advanceTimersByTimeAsync(15000);
      expect(session.state.connected).toBe(true);
      expect(session.state.connectStatus).toBeNull();
      expect(session.issues.problem("connection")).toBeNull();
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });
});

/** The gateway reports session.ready on the latest control WebSocket, which enables the microphone. */
function readyNow(): void {
  FakeControlSocket.instances.at(-1)?.receive({ kind: MessageKindSessionReady });
}

/** Opens the latest control WebSocket and waits until the fake gateway answered its media offer. */
async function negotiated(): Promise<FakeControlSocket> {
  const channel = FakeControlSocket.instances.at(-1);
  if (!channel) throw new Error("Expected a control WebSocket");
  channel.onopen?.();
  await vi.waitFor(() => expect(FakePeerConnection.last?.remoteDescriptions.length).toBeGreaterThan(0));
  return channel;
}

/** How long a failed peer connection waits for the gateway's next peer.plan; VoiceSession.ts owns it. */
const PEER_RECOVERY_MS = 20_000;

/**
 * Media fails and the gateway sends no new plan, so the session starts over: at once before
 * session.ready, after PEER_RECOVERY_MS once ready. Needs fake timers.
 */
async function failMedia(session: { state: { connected: boolean } }): Promise<void> {
  const ready = session.state.connected;
  triggerIceState("failed");
  await vi.advanceTimersByTimeAsync(ready ? PEER_RECOVERY_MS : 0);
}

function triggerIceState(state: RTCIceConnectionState): void {
  const pc = FakePeerConnection.last;
  if (!pc) throw new Error("Expected a peer connection");
  pc.iceConnectionState = state;
  pc.oniceconnectionstatechange?.call(pc as unknown as RTCPeerConnection, new Event("iceconnectionstatechange"));
}

describe("voice network recovery", () => {
  it("associates response reports independently of text order, fragments and reasoning", async () => {
    const session = createVoiceSession();
    const send = (message: object) =>
      FakeControlSocket.instances[0]?.onmessage?.(new MessageEvent("message", { data: JSON.stringify(message) }));
    const report = (responseID: string | undefined, inputTokens: number) =>
      send({
        kind: "session.usage",
        sessionID: "one",
        provider: "test",
        model: "model",
        totals: { inputTokens: 100 },
        responseID,
        responseUsage: { inputTokens, outputTokens: 0 },
        lastResponse: { inputTokens: 999 },
      });
    const text = (responseID: string | undefined, text: string) =>
      send({
        kind: "transcript.delta",
        speaker: "assistant",
        text,
        responseID,
      });
    try {
      await session.connect();
      session.setState((s) => ({ ...s, showReasoning: true }));
      report("a", 10);
      text("a", "First");
      send({ kind: "reasoning.delta", text: "Reason", responseID: "a" });
      send({ kind: "speech.ended" });
      text("b", "Second");
      text("a", " continued");
      report("b", 20);
      report("a", 11);
      report("a", 11);
      text(undefined, "Uncorrelated");
      report(undefined, 99);
      const rows = session.state.transcript;
      expect(rows).toHaveLength(4);
      expect(rows[0]).toMatchObject({
        text: "First continued",
        final: true,
        responseID: "a",
        responseUsage: { inputTokens: 11, outputTokens: 0 },
      });
      expect(rows[1]?.responseUsage).toBeUndefined();
      expect(rows[2]).toMatchObject({ text: "Second", responseID: "b", responseUsage: { inputTokens: 20 } });
      expect(rows[3]?.responseUsage).toBeUndefined();
      expect(session.state.usage?.totals.inputTokens).toBe(100);
      for (let i = 0; i < 257; i++) report(`pending-${i}`, i);
      text("a", " again");
      expect(session.state.transcript[0]?.responseUsage?.inputTokens).toBe(11);
      expect(session.state.usage?.responses?.size).toBe(256);
      session.disconnect();
      expect(session.state.transcript[0]?.responseUsage?.inputTokens).toBe(11);
    } finally {
      session.disconnect();
    }
  });
  it("retains usage across recovery and disconnect, then resets for a new conversation", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession();
    const report = (channel: FakeControlSocket, sessionID: string, inputTokens: number) =>
      channel.onmessage?.(
        new MessageEvent("message", {
          data: JSON.stringify({
            kind: "session.usage",
            sessionID,
            provider: "test",
            model: "model",
            totals: { inputTokens, outputTokens: 0 },
            responseID: `${sessionID}/response`,
            responseUsage: { inputTokens },
          }),
        }),
      );
    try {
      await session.connect();
      const first = FakeControlSocket.instances[0]!;
      report(first, "one", 100);
      report(first, "one", 100);
      expect(session.state.usage?.totals.inputTokens).toBe(100);
      await failMedia(session);
      await vi.waitFor(() => expect(FakeControlSocket.instances).toHaveLength(2));
      report(FakeControlSocket.instances[1]!, "two", 30);
      report(first, "one", 999);
      const recovered = FakeControlSocket.instances[1]!;
      for (const responseID of ["one/response", "two/response"])
        recovered.onmessage?.(
          new MessageEvent("message", {
            data: JSON.stringify({ kind: "transcript.delta", speaker: "assistant", text: responseID, responseID }),
          }),
        );
      expect(session.state.transcript.map((entry) => entry.responseUsage?.inputTokens)).toEqual([100, 30]);
      expect(session.state.usage?.totals.inputTokens).toBe(130);
      session.disconnect();
      expect(session.state.usage?.totals.inputTokens).toBe(130);
      await session.connect();
      expect(session.state.usage).toBeNull();
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });
  it("retains a fatal delivery error when ICE recovery was pending", async () => {
    const warning = vi.spyOn(console, "warn").mockImplementation(() => {});
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      const channel = FakeControlSocket.instances[0]!;
      channel.onopen?.();
      await vi.advanceTimersByTimeAsync(0);
      channel.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
      triggerIceState("disconnected");
      // The connection closed before its close event; a session without a resume token cannot queue.
      channel.readyState = FakeControlSocket.CLOSING;
      session.setServiceContext(new Map([["test://context", "context"]]));
      const failure = session.issues.problem("connection");
      expect(failure?.action).toBe("messageDeliveryFailed");
      expect(warning).not.toHaveBeenCalled();
      await vi.advanceTimersByTimeAsync(PEER_RECOVERY_MS);
      expect(FakePeerConnection.instances).toHaveLength(1);
      expect(session.issues.problem("connection")).toBe(failure);
      expect(session.state.connected).toBe(false);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("fetches a fresh service-item snapshot for reconnect setup", async () => {
    vi.useFakeTimers();
    mcpMocks.mcpReadTextResource
      .mockResolvedValueOnce('{"items":[{"id":"1","title":"Old state","state":"running","needsAttention":false}]}')
      .mockResolvedValueOnce("Aucune sélection.")
      .mockResolvedValueOnce('{"items":[{"id":"1","title":"Fresh state","state":"waiting","needsAttention":true}]}');
    const session = createVoiceSession();
    try {
      await session.connect();
      FakeControlSocket.instances[0]?.onopen?.();

      await failMedia(session);
      await vi.waitFor(() => expect(FakeControlSocket.instances).toHaveLength(2));
      expect(FakeControlSocket.instances[0]?.close).toHaveBeenCalledWith(1000);
      FakeControlSocket.instances[1]?.onopen?.();

      const firstSetup = FakeControlSocket.instances[0]?.send.mock.calls[0]?.[0];
      const secondSetup = FakeControlSocket.instances[1]?.send.mock.calls[0]?.[0];
      expect(JSON.parse(firstSetup as string).context.text).toContain("Old state");
      expect(JSON.parse(secondSetup as string).context.text).toContain("Fresh state");
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("keeps replacement recovery scheduled when a retired peer reports connected", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      const retired = FakePeerConnection.last!;
      const close = vi.spyOn(retired, "close");
      const retiredChannel = FakeControlSocket.instances[0]!;
      await session.connect();
      expect(close).toHaveBeenCalledOnce();
      expect(retiredChannel.readyState).toBe(FakeControlSocket.CLOSED);
      triggerIceState("disconnected");
      retired.iceConnectionState = "connected";
      retired.oniceconnectionstatechange?.call(
        retired as unknown as RTCPeerConnection,
        new Event("iceconnectionstatechange"),
      );
      await vi.advanceTimersByTimeAsync(PEER_RECOVERY_MS);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(3));
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("cancels the disconnected grace recovery when ICE reconnects", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      triggerIceState("disconnected");
      expect(session.state.connectStatus?.key).toBe("reconnecting");

      await vi.advanceTimersByTimeAsync(4_999);
      triggerIceState("connected");
      await vi.advanceTimersByTimeAsync(1);

      expect(FakePeerConnection.instances).toHaveLength(1);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("waits for the gateway's next plan after ready media drops, then starts over", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      FakeControlSocket.instances[0]?.receive({ kind: MessageKindSessionReady });
      triggerIceState("disconnected");
      await vi.advanceTimersByTimeAsync(PEER_RECOVERY_MS - 1);
      triggerIceState("connected");
      await vi.advanceTimersByTimeAsync(PEER_RECOVERY_MS);
      expect(FakePeerConnection.instances).toHaveLength(1);
      expect(session.state.connected).toBe(true);

      triggerIceState("failed");
      await vi.advanceTimersByTimeAsync(PEER_RECOVERY_MS - 1);
      expect(FakePeerConnection.instances).toHaveLength(1);
      await vi.advanceTimersByTimeAsync(1);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(2));
      expect(FakeControlSocket.instances).toHaveLength(2);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("waits offline without using recovery attempts and reconnects when online", async (t) => {
    vi.useFakeTimers();
    let online = true;
    t.mock.getter(navigator, "onLine", () => online);
    const connection = new EventTarget();
    Object.defineProperty(navigator, "connection", { configurable: true, value: connection });
    t.after(() => {
      Reflect.deleteProperty(navigator, "connection");
    });
    const session = createVoiceSession();
    try {
      await session.connect();
      online = false;
      connection.dispatchEvent(new Event("change"));
      triggerIceState("failed");
      await vi.advanceTimersByTimeAsync(60_000);
      expect(FakePeerConnection.instances).toHaveLength(1);
      expect(session.issues.problem("connection")).toBeNull();
      expect(session.state.connectStatus?.key).toBe("waitingForNetwork");
      online = true;
      connection.dispatchEvent(new Event("change"));
      await vi.advanceTimersByTimeAsync(0);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(2));
      session.disconnect();
      connection.dispatchEvent(new Event("change"));
      await vi.advanceTimersByTimeAsync(0);
      expect(FakePeerConnection.instances).toHaveLength(2);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("releases microphone acquisition that finishes after its network was lost", async (t) => {
    vi.useFakeTimers();
    let online = true;
    t.mock.getter(navigator, "onLine", () => online);
    const connection = new EventTarget();
    Object.defineProperty(navigator, "connection", { configurable: true, value: connection });
    t.after(() => {
      Reflect.deleteProperty(navigator, "connection");
    });
    const media = deferred<MediaStream>();
    const requested = deferred<void>();
    vi.mocked(navigator.mediaDevices.getUserMedia).mockImplementationOnce(() => {
      requested.resolve();
      return media.promise;
    });
    const session = createVoiceSession();
    const connecting = session.connect();
    try {
      await requested.promise;
      online = false;
      connection.dispatchEvent(new Event("change"));
      await vi.advanceTimersByTimeAsync(0);
      const stop = vi.fn();
      media.resolve({ getTracks: () => [{ stop }] } as unknown as MediaStream);
      await connecting;
      expect(stop).toHaveBeenCalledOnce();
      expect(ticketRequests).toHaveLength(0);
      await vi.advanceTimersByTimeAsync(60_000);
      expect(session.issues.problem("connection")).toBeNull();
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("backs off recovery retries and stops five minutes after the loss", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      await failMedia(session);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(2));
      await failMedia(session);
      await vi.advanceTimersByTimeAsync(999);
      expect(FakePeerConnection.instances).toHaveLength(2);
      await vi.advanceTimersByTimeAsync(1);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(3));
      await failMedia(session);
      await vi.advanceTimersByTimeAsync(1499);
      expect(FakePeerConnection.instances).toHaveLength(3);
      await vi.advanceTimersByTimeAsync(1);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(4));

      // Each replacement fails as soon as it has a peer connection, before its setup timeout.
      for (let i = 0; i < 40 && session.issues.problem("connection") === null; i++) {
        const peers = FakePeerConnection.instances.length;
        await failMedia(session);
        for (let waited = 0; waited < 30_000 && FakePeerConnection.instances.length === peers; waited += 500)
          await vi.advanceTimersByTimeAsync(500);
      }
      expect(session.issues.problem("connection")?.action).toBe("connectionLost");
      expect(FakePeerConnection.instances.length).toBeLessThan(25);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("continues backing off when a replacement session drops soon after it is ready", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession();
    const ready = () => {
      const channel = FakeControlSocket.instances.at(-1);
      channel?.onopen?.();
      channel?.onmessage?.(new MessageEvent("message", { data: JSON.stringify({ kind: "session.ready" }) }));
    };
    try {
      await session.connect();
      await failMedia(session);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(2));
      ready();
      await vi.advanceTimersByTimeAsync(0);
      expect(session.issues.problem("connection")).toBeNull();
      // The loss is reported PEER_RECOVERY_MS after media fails, still within the stable period.
      await vi.advanceTimersByTimeAsync(9_000);
      expect(session.state.conversationActive).toBe(true);
      await failMedia(session);
      expect(session.state.conversationActive).toBe(true);
      await vi.advanceTimersByTimeAsync(999);
      expect(FakePeerConnection.instances).toHaveLength(2);
      await vi.advanceTimersByTimeAsync(1);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(3));

      ready();
      await vi.advanceTimersByTimeAsync(30_000);
      await failMedia(session);
      await vi.waitFor(() => expect(FakePeerConnection.instances).toHaveLength(4));
      expect(session.issues.problem("connection")).toBeNull();
      expect(session.state.conversationActive).toBe(true);
      session.disconnect();
      expect(session.state.conversationActive).toBe(false);
    } finally {
      session.disconnect();
      vi.useRealTimers();
    }
  });

  it("cancels a pending recovery when manually disconnected", async () => {
    vi.useFakeTimers();
    const session = createVoiceSession();
    try {
      await session.connect();
      triggerIceState("disconnected");
      session.disconnect();
      await vi.advanceTimersByTimeAsync(PEER_RECOVERY_MS);

      expect(FakePeerConnection.instances).toHaveLength(1);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe("reasoning display preference", () => {
  it("defaults to hidden and persists the choice for later sessions", () => {
    const session = createVoiceSession();
    expect(session.state.showReasoning).toBe(false);
    session.setShowReasoning(true);
    expect(localStorage.getItem("gomode.voiceReasoning")).toBe("on");
    expect(createVoiceSession().state.showReasoning).toBe(true);
    session.setShowReasoning(false);
    expect(localStorage.getItem("gomode.voiceReasoning")).toBe("off");
    expect(createVoiceSession().state.showReasoning).toBe(false);
  });
});

describe("usage display preference", () => {
  it("defaults to hidden and persists the choice for later sessions", () => {
    const session = createVoiceSession();
    expect(session.state.showUsageStats).toBe(false);
    session.setShowUsageStats(true);
    expect(localStorage.getItem("gomode.voiceUsageStats")).toBe("on");
    expect(createVoiceSession().state.showUsageStats).toBe(true);
    session.setShowUsageStats(false);
    expect(localStorage.getItem("gomode.voiceUsageStats")).toBe("off");
    expect(createVoiceSession().state.showUsageStats).toBe(false);
  });
});

describe("buildRecoveryContext", () => {
  it("replays finalized transcript lines in order", () => {
    const context = buildRecoveryContext([
      { kind: "transcript", speaker: "user", text: "first", final: true },
      { kind: "reasoning", speaker: "assistant", text: "weigh both dates", final: true },
      { kind: "transcript", speaker: "assistant", text: "second", final: true },
      { kind: "transcript", speaker: "user", text: "partial", final: false },
    ]);

    expect(context).toBe("user: first\nassistant: second");
  });

  it("bounds recovery messages without splitting finalized history order", () => {
    const context = buildRecoveryContext(
      Array.from({ length: 20 }, (_, index) => ({
        kind: "transcript" as const,
        speaker: "user" as const,
        text: `${index}: ${"x".repeat(600)}`,
        final: true,
      })),
    );

    expect(context.length).toBeLessThanOrEqual(MAX_RECOVERY_CONTEXT_CHARS);
    expect(context.endsWith(`user: 19: ${"x".repeat(600)}`)).toBe(true);
    expect(context.indexOf("user: 19:")).toBeGreaterThan(context.indexOf("user: 18:"));
  });
});

describe("summarizeSDPCandidates", () => {
  it("summarizes candidate host, port, and type", () => {
    const sdp =
      "v=0\r\na=candidate:1 1 udp 2130706431 70.51.33.231 42602 typ srflx raddr 192.168.1.123 rport 42602\r\na=candidate:2 1 udp 2130706431 192.168.1.123 42602 typ host\r\n";

    expect(summarizeSDPCandidates(sdp)).toBe("70.51.33.231:42602 srflx, 192.168.1.123:42602 host");
  });

  it("reports none when SDP has no candidates", () => {
    expect(summarizeSDPCandidates("v=0\r\n")).toBe("none");
  });
});

it("pins the gateway base path for control WebSocket signaling", async () => {
  const prepareSession = vi.fn(async (_sessionID: string, _signal: AbortSignal) => {});
  const retireSession = vi.fn();
  configureVoiceGateway("/test/", null, undefined, undefined, { prepareSession, retireSession });
  const session = createVoiceSession();
  await session.connect();
  expect(prepareSession).toHaveBeenCalledOnce();
  expect(prepareSession.mock.calls[0]?.[0]).toBe(session.conversationID);
  expect(ticketRequests[0]?.url).toBe(window.location.origin + "/test/api/voicegateway/v3/voice/session/ticket");
  const expected = new URL("/test/api/voicegateway/v3/voice/session/browser", window.location.origin);
  expected.protocol = expected.protocol === "https:" ? "wss:" : "ws:";
  expect(FakeControlSocket.instances[0]?.url.toString()).toBe(expected.toString());
  configureVoiceGateway("/replacement/", null);
  session.disconnect();
  expect(retireSession).toHaveBeenCalledExactlyOnceWith(session.conversationID);
  expect(FakeControlSocket.instances[0]?.close).toHaveBeenCalledWith(1000);
});
