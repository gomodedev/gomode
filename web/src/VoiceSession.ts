// Browser voice sessions own transport attempts and delegate audio routes and conversation-bound host tools.

import { AudioRoutes, type AudioRouteState } from "./AudioRoutes";
import { voiceGatewayBaseURL } from "./BrowserVoiceManifest";
import { BrowserSpeechBuffer } from "./BrowserSpeechBuffer";
import { MicrophoneLevel } from "./MicrophoneLevel";
import { MicrophoneInput } from "./MicrophoneInput";
import { voiceIssues, type VoiceIssues, type VoiceIssueKey, type VoiceSettingsIssueKey } from "./VoiceIssues";
import { NetworkRequestError, observeNetworkChanges } from "./NetworkChanges";
import { mergeVoiceUsage, type VoiceUsage } from "./VoiceUsage";
import { ControlChannel } from "./VoiceControl";
import { batch, createSignal, untrack } from "solid-js";
import { createStore, produce } from "solid-js/store";

// TODO: Cleanup imports.
import * as voicegatewaySDK from "../../sdk/voicegateway/ts/v3/api.gen";
import { createApiClient as createGoModeClient } from "../../sdk/gomode/ts/v1/api.gen";
import {
  type ContextUpdate,
  type Error as GatewayError,
  type UserMessage,
  type MessageEnvelope,
  type PeerAnswer,
  type PeerData,
  type PeerOffer,
  type PeerPlan,
  type SessionSetup,
  type ToolResult,
  type ToolCall,
  type ToolCancel,
  type TranscriptDelta,
  type TranscriptDraft,
  type AssistantTextDelta,
  type ReasoningDelta,
  type TurnState,
  type TurnStatus,
  type SessionStatus,
  type SessionUsage,
  type TokenUsage,
  MessageKindContextUpdate,
  MessageKindAssistantTextDelta,
  MessageKindReasoningDelta,
  MessageKindUserMessage,
  MessageKindError,
  MessageKindInterrupted,
  MessageKindPeerAnswer,
  MessageKindPeerData,
  MessageKindPeerOffer,
  MessageKindPeerOutput,
  MessageKindPeerPlan,
  MessageKindPeerPlayback,
  MessageKindSessionReady,
  MessageKindSessionStatus,
  MessageKindSessionUsage,
  MessageKindSessionSetup,
  MessageKindSpeechEnded,
  MessageKindSpeechStarted,
  MessageKindToolCall,
  MessageKindToolCancel,
  MessageKindToolResult,
  MessageKindTranscriptDelta,
  MessageKindTranscriptDraft,
  MessageKindTurnStatus,
  MessageKindTurnCancel,
  TurnStateIdle,
  TurnStateThinking,
  PeerRemoteGateway,
  PeerRemoteProvider,
  type PeerOutput,
  type PeerPlayback,
  type PeerRemote,
  type ServiceAuthorization,
  type VoiceChoice,
  type VoiceChoicesResp,
  type VoiceTransport,
  type SpeechConfig,
  type SpeechLocation,
  type RecognitionModel,
  type SynthesisModel,
  type Voice,
} from "../../sdk/voicegateway/ts/v3/types.gen";

import { mcpClient, type McpToolDescriptor } from "./McpClient";
import {
  captureFrontendVoiceTools,
  type FrontendToolDeclaration,
  type FrontendVoiceToolsSnapshot,
  type FrontendSessionPreparation,
} from "./FrontendVoiceTools";
import { modelContextText, readInitialModelContext } from "./ModelContext";
import { MODEL_CONTEXT_LIMIT } from "./ConversationContext";
import { VoiceModeChime, WebAudioVoiceChime, type VoiceChimePlayer } from "./VoiceChime";
import { WebAudioThinkingEarcon, type ThinkingEarcon } from "./ThinkingEarcon";
import {
  BrowserSpeech,
  browserRecognitionAvailable,
  browserSynthesisAvailable,
  browserVoiceMatchesLanguage,
  browserSpeechAvoidsChimes,
} from "./BrowserSpeech";

// Constants

/** Max time (ms) to wait for session.ready before timing out. */
const SETUP_TIMEOUT_MS = 15000;
const ICE_GATHERING_TIMEOUT_MS = 10000;
const ICE_HOST_CANDIDATE_GRACE_MS = 1000;
/**
 * How long a disconnected or failed peer connection waits for the gateway's next peer.plan before
 * the session starts over. The gateway declares its end failed about 10 s after media stops.
 */
const PEER_RECOVERY_MS = 20_000;
/** The interval of peer.playback reports for a peer whose remote is the provider. */
const PLAYBACK_REPORT_MS = 100;
/** How long a disconnected peer connection may recover before a session that is not ready starts over. */
const ICE_DISCONNECTED_GRACE_MS = 5000;
/** Control WebSocket close codes after which a new session may succeed. */
const RETRYABLE_CLOSE_CODES: readonly number[] = [1001, 1006, 1011, 1012, 1013, 1014];
/**
 * Recovery from a lost connection keeps reconnecting until a replacement session stays ready for
 * RECOVERY_STABLE_MS, or until RECOVERY_WINDOW_MS has passed since the loss, long enough to ride out
 * a slow switch between Wi-Fi and a mobile network. The first attempt waits the delay its loss asks
 * for; each later one waits RECOVERY_BASE_MS, RECOVERY_FACTOR times longer each time, up to
 * RECOVERY_MAX_DELAY_MS. A session that drops within RECOVERY_STABLE_MS of becoming ready continues
 * the same recovery, so a gateway that accepts and then drops sessions cannot reconnect forever.
 * Waiting offline sends no request, so recovery restarts when the network returns.
 */
const RECOVERY_WINDOW_MS = 5 * 60_000;
const RECOVERY_STABLE_MS = 30_000;
const RECOVERY_BASE_MS = 1000;
const RECOVERY_FACTOR = 1.5;
const RECOVERY_MAX_DELAY_MS = 30_000;
/** Max time (ms) an idle browser-speech session may go without listening. */
const BROWSER_LISTENING_STALL_MS = 10000;
const HANG_UP_TOOL_NAME = "hang_up";
const MUTE_TOOL_NAME = "mute";
/** Conservative data-channel/model-safe bound for a recovery context update. */
export const MAX_RECOVERY_CONTEXT_CHARS = 8000;

let gatewayBaseURL: string | null = null;
const [gatewayVersion, setGatewayVersion] = createSignal(0);
type ServiceAuthorizationProvider = () => Promise<ServiceAuthorization>;
let serviceAuthorizationProvider: ServiceAuthorizationProvider | null = null;
let gatewayBearerTokenProvider: (() => string | null | Promise<string | null>) | null = null;
let gatewayHeadersProvider: (() => HeadersInit) | null = null;
let sessionPreparation: FrontendSessionPreparation | null = null;

/** Configure gateway authorization; host headers are captured per session and sent only to same-origin endpoints. */
export function configureVoiceGateway(
  baseURL: string,
  provider: ServiceAuthorizationProvider | null,
  tokenProvider?: () => string | null | Promise<string | null>,
  headersProvider?: () => HeadersInit,
  preparation?: FrontendSessionPreparation,
): void {
  gatewayBaseURL = voiceGatewayBaseURL(baseURL, window.location.origin);
  serviceAuthorizationProvider = provider;
  gatewayBearerTokenProvider = tokenProvider ?? null;
  gatewayHeadersProvider = headersProvider ?? null;
  sessionPreparation = preparation ?? null;
  setGatewayVersion((version) => version + 1);
}

type BearerTokenProvider = () => string | null | Promise<string | null>;

async function gatewayFetch(
  baseURL: string,
  bearerProvider: BearerTokenProvider | null,
  hostHeaders: HeadersInit | undefined,
  path: string,
  init?: RequestInit,
): Promise<Response> {
  const origin = new URL(baseURL).origin;
  const headers = new Headers(init?.headers);
  if (origin === window.location.origin) {
    new Headers(hostHeaders).forEach((value, key) => headers.set(key, value));
  }
  if (origin === window.location.origin && !headers.has("Authorization")) {
    const token = await bearerProvider?.();
    if (token) headers.set("Authorization", `Bearer ${token}`);
  }
  let response: Response;
  try {
    response = await fetch(new URL(path.slice(1), baseURL).toString(), { ...init, headers });
  } catch (error: unknown) {
    if (error instanceof DOMException && error.name === "AbortError") throw error;
    const message =
      error instanceof DOMException && error.name === "TimeoutError"
        ? "Voice connection timed out."
        : "Voice gateway unreachable.";
    throw new NetworkRequestError(message, { cause: error });
  }
  const message = gatewayHTTPError(response.status);
  if (message !== null) {
    await response.body?.cancel();
    throw new globalThis.Error(message);
  }
  return response;
}

// Classify gateway HTTP failures before the SDK tries to decode a proxy's empty
// or HTML response as JSON. Keep application validation errors with the SDK.
function gatewayHTTPError(status: number): string | null {
  switch (status) {
    case 401:
      return `Voice authorization failed (HTTP ${status}).`;
    case 403:
      return "Voice access denied (HTTP 403).";
    case 404:
      return "Voice gateway not found (HTTP 404).";
    case 408:
    case 504:
      return `Voice connection timed out (HTTP ${status}).`;
    case 429:
      return "Voice gateway busy (HTTP 429).";
    default:
      return status >= 500 ? `Voice gateway unavailable (HTTP ${status}).` : null;
  }
}

/** The configured voice gateway's absolute base URL; tracks configureVoiceGateway. */
export function configuredVoiceGatewayURL(): string {
  gatewayVersion();
  return gatewayBaseURL ?? window.location.origin + "/";
}

// Late-bound API for callers outside VoiceSession; session operations use a pinned client.
export const voiceGatewayApi = voicegatewaySDK.createApiClient((path, init) =>
  gatewayFetch(
    gatewayBaseURL ?? window.location.origin + "/",
    gatewayBearerTokenProvider,
    gatewayHeadersProvider?.(),
    path,
    init,
  ),
);

interface GatewaySnapshot {
  url: URL;
  version: number;
  serviceProvider: ServiceAuthorizationProvider | null;
  bearerProvider: BearerTokenProvider | null;
  preparation: FrontendSessionPreparation | null;
  api: ReturnType<typeof voicegatewaySDK.createApiClient>;
}

function gatewaySnapshot(): GatewaySnapshot {
  const url = new URL(gatewayBaseURL ?? window.location.origin + "/");
  const serviceProvider = serviceAuthorizationProvider;
  const bearerProvider = gatewayBearerTokenProvider;
  // Keep host identity fixed for this session's signaling, retries and cleanup.
  const headers = new Headers(gatewayHeadersProvider?.());
  return {
    url,
    version: untrack(gatewayVersion),
    serviceProvider,
    bearerProvider,
    preparation: sessionPreparation,
    api: voicegatewaySDK.createApiClient((path, init) => gatewayFetch(url.href, bearerProvider, headers, path, init)),
  };
}

/**
 * Voice-local tool declarations, kept outside the service MCP tool set.
 * Keep this list and its dispatcher in sync with android/gomode/src/main/java/com/fghbuild/gomode/voice/VoiceSession.kt.
 */
function normalizeToolParameters(parameters: unknown): Record<string, unknown> {
  if (
    parameters !== null &&
    typeof parameters === "object" &&
    !Array.isArray(parameters) &&
    Object.keys(parameters).length > 0
  ) {
    return parameters as Record<string, unknown>;
  }
  return { type: "object", properties: {} };
}

export function voiceToolDeclarations(
  mcpTools: McpToolDescriptor[],
  frontendTools: readonly FrontendToolDeclaration[],
): NonNullable<SessionSetup["tools"]> {
  for (const [source, tools] of [
    ["MCP", mcpTools],
    ["Frontend", frontendTools],
  ] as const) {
    for (const tool of tools) {
      if (tool.name === HANG_UP_TOOL_NAME || tool.name === MUTE_TOOL_NAME) {
        throw new Error(`${source} tool "${tool.name}" conflicts with the reserved voice command.`);
      }
    }
  }
  for (const tool of frontendTools) {
    if (mcpTools.some((mcp) => mcp.name === tool.name)) {
      throw new Error(`MCP tool "${tool.name}" conflicts with a frontend voice tool.`);
    }
  }
  // Only an MCP tool that declares itself read-only is declared readOnly and async: the
  // gateway may cancel it, and the model may call it again. Every other tool is sync.
  return [
    ...frontendTools.map((tool) => ({
      name: tool.name,
      description: tool.description,
      parameters: normalizeToolParameters(tool.parameters),
    })),
    {
      name: HANG_UP_TOOL_NAME,
      description:
        "End the current voice conversation immediately when the user asks to hang up, end the call, or stop voice mode.",
      parameters: { type: "object", properties: {} },
    },
    {
      name: MUTE_TOOL_NAME,
      description:
        "Mute the microphone during your reply and ignore the user's next spoken turn. Call it when asked to mute, then answer the rest of the request in your current reply.",
      parameters: { type: "object", properties: {}, additionalProperties: false },
    },
    ...mcpTools.map((tool) => ({
      name: tool.name,
      description: tool.description,
      parameters: normalizeToolParameters(tool.inputSchema),
      ...(tool.annotations?.readOnlyHint === true ? { readOnly: true, async: true } : {}),
    })),
  ];
}

// State types

export type TranscriptSpeaker = "user" | "assistant";

/** What a transcript entry carries: a statement or provider reasoning. */
export type TranscriptKind = "transcript" | "reasoning";

export interface TranscriptEntry {
  kind: TranscriptKind;
  speaker: TranscriptSpeaker;
  text: string;
  final: boolean;
  responseID?: string;
  responseUsage?: TokenUsage;
}

export type SpeechSelection = Required<SpeechConfig>;

export type MicrophoneMode = "listening" | "muteOnce" | "muted";

const VOICE_MESSAGE_DELIVERY_ERROR = "Couldn't send a voice message. Reconnect voice.";
const VOICE_TOOL_RESULT_DELIVERY_ERROR =
  "Couldn't deliver the action's result. Reconnect voice. The action may have completed; check before repeating it.";

export function microphoneMuted(state: Pick<VoiceState, "microphoneMode">): boolean {
  return state.microphoneMode !== "listening";
}

/** One admitted tool invocation; sequence distinguishes repeated names in a conversation. */
export interface ToolInvocation {
  sequence: number;
  name: string;
}

export type VoiceSetupMode = "all-in-one" | "parts";

export type ValidatedVoiceChoice = VoiceChoice & { transports: VoiceTransport[] };

export interface VoiceState extends AudioRouteState {
  setupMode: VoiceSetupMode;
  usage: VoiceUsage | null;
  choices: ValidatedVoiceChoice[];
  speechModels: { input: RecognitionModel[]; output: SynthesisModel[] };
  speechModelIDs: Record<"input" | "output", string | null>;
  /** Effective gateway choice per family, null when the gateway offers none. */
  choiceIDs: Record<VoiceTransport, string | null>;
  /** The gateway's advertised default choice per family. */
  defaultChoiceIDs: Record<VoiceTransport, string | null>;
  choicesStatus: "idle" | "loading" | "ready" | "error";
  voiceName: string | null;
  voiceStatus: "idle" | "ready" | "error";
  connectStatus: string | null;
  connectPhase: "setup" | "waiting" | "signaling" | "reconnecting" | null;
  connected: boolean;
  /**
   * A conversation runs: from its first session.ready until it is disconnected or fails, staying
   * true while automatic recovery replaces the session.
   */
  conversationActive: boolean;
  listening: boolean;
  speaking: boolean;
  microphoneMode: MicrophoneMode;
  activeTool: string | null;
  /** Latest 32 admitted tool names, in invocation order across reconnects. */
  toolHistory: ToolInvocation[];
  /** Gateway work before assistant output; idle when the gateway does not report any. */
  turnState: TurnState;
  transcript: TranscriptEntry[];
  /** Provisional server recognition; excluded from history and recovery. */
  transcriptDraft: { id: string; text: string } | null;
  /**
   * Speech output is off: speechOutput is "client", and the session plays no speech, thinking music,
   * or chimes. Like the other speech stages, it is fixed while a session runs.
   */
  speechOff: boolean;
  /** Shows provider reasoning in the transcript. Off by default. */
  showReasoning: boolean;
  /** Shows reported token counts in the voice overlay. Off by default. */
  showUsageStats: boolean;
  micLevel: number;
  /** Browser permission, null when the browser cannot report it yet. */
  microphoneAccess: PermissionState | null;
  microphoneAccessPending: boolean;
  /** Available audio input devices (microphones). */
  /** Available audio output devices (speakers, headsets). */
  /** Currently selected input device ID, empty string for system default. */
  /** Currently selected output device ID, empty string for system default. */
  /** Saved BCP 47 speech language, independent of the browser locale. */
  languageTag: string;
  /** Saved browser synthesis voice URI; empty string uses the browser default. */
  browserVoiceURI: string;
  /** Saved browser speaking speed as a multiple of the voice's normal rate. */
  browserSpeechRate: number;
}

export const BROWSER_SPEECH_RATES: readonly number[] = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2];

function validateBrowserSpeechRate(rate: number): number {
  if (!BROWSER_SPEECH_RATES.includes(rate)) throw new Error("Choose an available speaking speed");
  return rate;
}

const DEFAULT_VOICE_LANGUAGE = "en-US";

/** Validate a BCP 47 language tag and preserve its regional variant. */
export function normalizeVoiceLanguage(tag: string): string {
  const normalized = Intl.getCanonicalLocales(tag.trim())[0];
  if (!normalized || normalized === "und" || normalized.startsWith("und-")) {
    throw new Error("Specify a language tag, such as en-US");
  }
  return normalized;
}

function savedSpeechLocation(stage: "Input" | "Output"): SpeechLocation {
  try {
    const saved = localStorage.getItem(`gomode.voice${stage}`);
    if (saved === "client" || saved === "gateway") return saved;
    return localStorage.getItem("gomode.voiceMode") === "browser" ? "client" : "gateway";
  } catch (error) {
    console.warn("Could not load speech preference; using gateway", error);
    return "gateway";
  }
}

function savedVoiceLanguage(): string {
  try {
    const saved = localStorage.getItem("gomode.voiceLanguage");
    return saved === null ? DEFAULT_VOICE_LANGUAGE : normalizeVoiceLanguage(saved);
  } catch (err) {
    console.warn("Could not load voice language; using en-US", err);
    return DEFAULT_VOICE_LANGUAGE;
  }
}

function savedBrowserVoiceURI(): string {
  try {
    return localStorage.getItem("gomode.browserVoiceURI") ?? "";
  } catch (error) {
    console.warn("Could not load browser speaking voice; using browser default", error);
    return "";
  }
}

function savedBrowserSpeechRate(): number {
  try {
    const saved = localStorage.getItem("gomode.browserSpeechRate");
    return saved === null ? 1 : validateBrowserSpeechRate(Number(saved));
  } catch (error) {
    console.warn("Could not load browser speaking speed; using normal speed", error);
    return 1;
  }
}

function savedReasoning(): boolean {
  try {
    return localStorage.getItem("gomode.voiceReasoning") === "on";
  } catch (error) {
    console.warn("Could not load the reasoning display preference; hiding reasoning", error);
    return false;
  }
}

function savedUsageStats(): boolean {
  try {
    return localStorage.getItem("gomode.voiceUsageStats") === "on";
  } catch (error) {
    console.warn("Could not load the usage display preference; hiding usage stats", error);
    return false;
  }
}

function choiceStorageKey(origin: string, transport: VoiceTransport): string {
  return `gomode.voiceChoice.${origin}.${transport}`;
}

function savedVoiceChoice(origin: string, transport: VoiceTransport): string | null {
  const setup = savedSetup(origin);
  if (setup !== null)
    return setup.mode === "all-in-one" && transport === "webrtc" ? setup.nativeChoiceID : setup.partsChoiceID;
  return (
    localStorage.getItem(`gomode.voiceModel.${origin}`) ?? localStorage.getItem(choiceStorageKey(origin, transport))
  );
}

const VOICE_TRANSPORTS: readonly VoiceTransport[] = ["text", "webrtc"];
/** The remote ends of a webrtc media peer that this client supports. */
const PEER_REMOTES: readonly PeerRemote[] = [PeerRemoteGateway, PeerRemoteProvider];

/**
 * Who speaks replies in the parts setup: a speech location, or "off", which plays no sound at all.
 * Off asks the gateway for client output, so it synthesizes nothing, and the client then speaks
 * nothing and plays no thinking music or chimes; replies show only in the transcript. It is a client
 * preference: the wire carries "client".
 */
export type SpeechOutputSelection = SpeechLocation | "off";

function outputLocation(output: SpeechOutputSelection): SpeechLocation {
  return output === "off" ? "client" : output;
}

// A single saved selection owns both the active setup and the remembered parts.
// The active model is derived from mode; it is never persisted a second time.
interface VoiceSetupPreference {
  mode: VoiceSetupMode;
  nativeChoiceID: string | null;
  partsChoiceID: string | null;
  partsInput: SpeechLocation;
  partsOutput: SpeechOutputSelection;
  recognitionModelID: string | null;
  synthesisModelID: string | null;
}

function setupStorageKey(origin: string): string {
  return `gomode.voiceSetup.${origin}`;
}

function savedSetup(origin: string): VoiceSetupPreference | null {
  const raw = localStorage.getItem(setupStorageKey(origin));
  if (raw === null) return null;
  try {
    const value: unknown = JSON.parse(raw);
    if (value === null || typeof value !== "object") throw new Error("Invalid saved voice setup");
    const v = value as Record<string, unknown>;
    if (
      (v.mode !== "all-in-one" && v.mode !== "parts") ||
      (v.partsInput !== "gateway" && v.partsInput !== "client") ||
      (v.partsOutput !== "gateway" && v.partsOutput !== "client" && v.partsOutput !== "off") ||
      [v.nativeChoiceID, v.partsChoiceID, v.recognitionModelID, v.synthesisModelID].some(
        (id) => id !== null && (typeof id !== "string" || id === ""),
      )
    )
      throw new Error("Invalid saved voice setup");
    return v as unknown as VoiceSetupPreference;
  } catch (error) {
    console.warn("Could not load the voice setup; using available models", error);
    return null;
  }
}

function nativeVoiceChoice(choice: ValidatedVoiceChoice): boolean {
  return choice.composable !== true && !choice.transports.includes("text");
}

function setupChoices(choices: ValidatedVoiceChoice[], mode: VoiceSetupMode): ValidatedVoiceChoice[] {
  const composable = choices.some((choice) => choice.composable === true);
  return choices.filter((choice) =>
    mode === "all-in-one"
      ? nativeVoiceChoice(choice)
      : choice.composable === true || (!composable && choice.transports.includes("text")),
  );
}

function transportFor(speech: SpeechSelection): VoiceTransport {
  return speech.input === "client" && speech.output === "client" ? "text" : "webrtc";
}

function choiceSupportsSpeech(choice: ValidatedVoiceChoice, speech: SpeechSelection): boolean {
  const modes =
    choice.speechModes ??
    choice.transports.map((transport) =>
      transport === "text" ? { input: "client", output: "client" } : { input: "gateway", output: "gateway" },
    );
  return modes.some((mode) => mode.input === speech.input && mode.output === speech.output);
}

function compatibleChoices(
  choices: ValidatedVoiceChoice[],
  transport: VoiceTransport,
  speech: SpeechSelection | null,
): ValidatedVoiceChoice[] {
  return choices.filter(
    (choice) =>
      (!choices.some((candidate) => candidate.composable === true) ||
        choice.composable === true ||
        !choice.transports.includes("text")) &&
      choice.transports.includes(transport) &&
      (speech === null || choiceSupportsSpeech(choice, speech)),
  );
}

export type SpeechStage = "input" | "output";

function speechModelStorageKey(origin: string, stage: SpeechStage): string {
  return `gomode.voiceSpeechModel.${origin}.${stage}`;
}

// A recovering session keeps the selections it started with or fails with these.
const SESSION_CHOICE_UNAVAILABLE = "Session voice choice is unavailable. Start a new voice session.";
const SESSION_MODEL_UNAVAILABLE = "Session speech model is unavailable. Start a new voice session.";
const SESSION_VOICE_UNAVAILABLE = "Session speaking voice is unavailable. Start a new voice session.";

/** A session setup failure that a settings field owns, reported there instead of as a connection failure. */
class SettingsFailure extends Error {
  constructor(
    readonly key: VoiceSettingsIssueKey,
    message: string,
  ) {
    super(message);
  }
}

const CHOICES_ISSUE_KEYS = ["choices", "choices.input", "choices.output"] as const;

// A saved model the gateway no longer lists falls back to its first model.
function resolveSpeechModel(modelIDs: string[], selected: string | null, stage: SpeechStage): string {
  const id = modelIDs.find((candidate) => candidate === selected) ?? modelIDs[0];
  if (id === undefined)
    throw new Error(
      `The gateway has no ${stage === "input" ? "recognition" : "speech"} models. Choose browser ${stage === "input" ? "recognition" : "speech output"} or a native audio model.`,
    );
  return id;
}

function validSpeechModels(models: RecognitionModel[] | undefined): boolean {
  return (
    models === undefined ||
    (Array.isArray(models) &&
      models.every(
        (model) =>
          model !== null &&
          typeof model === "object" &&
          typeof model.id === "string" &&
          model.id.trim() !== "" &&
          typeof model.label === "string" &&
          model.label.trim() !== "",
      ) &&
      new Set(models.map((model) => model.id)).size === models.length)
  );
}

// The ISO 639 base language of a BCP 47 tag, or null for an invalid tag. Intl canonicalizes
// deprecated codes such as "in", so a catalog code and a session tag compare alike.
function baseLanguage(tag: string): string | null {
  try {
    return new Intl.Locale(tag).language;
  } catch {
    return null;
  }
}

// Defaults are either one language-free voice or at most one voice per language.
function validVoices(voices: Voice[] | null | undefined): boolean {
  if (voices == null) return true;
  if (!Array.isArray(voices)) return false;
  const defaults = new Set<string>();
  for (const voice of voices) {
    if (
      voice === null ||
      typeof voice !== "object" ||
      typeof voice.name !== "string" ||
      voice.name.trim() === "" ||
      (voice.language !== undefined && (typeof voice.language !== "string" || baseLanguage(voice.language) === null)) ||
      (voice.default !== undefined && typeof voice.default !== "boolean")
    )
      return false;
    if (voice.default) {
      const language = voice.language ? baseLanguage(voice.language) : "";
      if (language === null || defaults.has(language)) return false;
      defaults.add(language);
    }
  }
  return (
    (!defaults.has("") || defaults.size === 1) && new Set(voices.map((voice) => voice.name)).size === voices.length
  );
}

// A voice with a language speaks only that one, so a session offers it only in that language.
function sessionVoices(voices: Voice[] | null | undefined, languageTag: string): Voice[] {
  const language = baseLanguage(languageTag);
  return (voices ?? []).filter((voice) => !voice.language || baseLanguage(voice.language) === language);
}

/** The speaking voices gateway speech offers and the storage key of the saved one. */
interface SpeakingVoices {
  key: string;
  names: string[];
  /** The voice the gateway speaks with when the session names none, or "" when the provider picks. */
  defaultName: string;
}

function speakingVoices(key: string, voices: Voice[]): SpeakingVoices {
  return {
    key,
    names: voices.map((voice) => voice.name),
    defaultName: voices.find((voice) => voice.default)?.name ?? "",
  };
}

// A composable choice speaks through its synthesis model and saves the voice per model; other
// choices offer their own voices, saved per choice.
function gatewaySpeakingVoices(
  origin: string,
  choice: VoiceChoice,
  synthesisModels: SynthesisModel[],
  synthesisModelID: string | null,
  output: SpeechLocation,
  languageTag: string,
): SpeakingVoices | null {
  if (output !== "gateway") return null;
  if (!choice.composable) {
    return speakingVoices(
      `gomode.speakingVoice.${JSON.stringify([origin, choice.id])}`,
      sessionVoices(choice.voices, languageTag),
    );
  }
  const model = synthesisModels.find((model) => model.id === synthesisModelID);
  if (!model) return null;
  return speakingVoices(
    `gomode.synthesisVoice.${JSON.stringify([origin, model.id])}`,
    sessionVoices(model.voices, languageTag),
  );
}

// A saved voice the gateway no longer offers falls back to the default.
function savedSpeakingVoice(voices: SpeakingVoices | null): string {
  if (voices === null) return "";
  const name = localStorage.getItem(voices.key) ?? "";
  return voices.names.includes(name) ? name : "";
}

type ValidatedVoiceChoices = Omit<VoiceChoicesResp, "choices" | "defaults"> & {
  choices: ValidatedVoiceChoice[];
  defaults: NonNullable<VoiceChoicesResp["defaults"]>;
};

// A newer gateway may advertise transports or webrtc media this client lacks: drop them, their
// defaults, and choices left without a transport.
function knownTransports(value: VoiceChoicesResp): VoiceChoicesResp {
  if (!Array.isArray(value.choices) || !Array.isArray(value.defaults)) return value;
  // Choices whose webrtc transport names media this client does not support.
  const unknownMedia = new Set<string>();
  const choices = value.choices.flatMap((choice) => {
    if (choice === null || typeof choice !== "object" || !Array.isArray(choice.transports)) return [choice];
    const supportedMedia = choice.media === undefined || PEER_REMOTES.includes(choice.media);
    if (!supportedMedia) unknownMedia.add(choice.id);
    const transports = choice.transports.filter(
      (transport) => VOICE_TRANSPORTS.includes(transport) && (transport !== "webrtc" || supportedMedia),
    );
    if (transports.length === 0) return choice.transports.length === 0 ? [choice] : [];
    return [{ ...choice, transports }];
  });
  const defaults = value.defaults.filter(
    (fallback) =>
      fallback === null ||
      typeof fallback !== "object" ||
      (VOICE_TRANSPORTS.includes(fallback.transport) &&
        !(fallback.transport === "webrtc" && unknownMedia.has(fallback.id))),
  );
  return { ...value, choices, defaults };
}

function validateVoiceChoices(response: VoiceChoicesResp): ValidatedVoiceChoices {
  const value = knownTransports(response);
  if (
    !Array.isArray(value.choices) ||
    !Array.isArray(value.defaults) ||
    !validSpeechModels(value.recognitionModels) ||
    !validSpeechModels(value.synthesisModels) ||
    // Recognition models carry no voices.
    (value.synthesisModels ?? []).some((model) => !validVoices(model.voices)) ||
    value.choices.some(
      (choice) =>
        choice === null ||
        typeof choice !== "object" ||
        (choice.composable !== undefined && typeof choice.composable !== "boolean") ||
        typeof choice.id !== "string" ||
        choice.id === "" ||
        typeof choice.label !== "string" ||
        choice.label === "" ||
        !Array.isArray(choice.transports) ||
        choice.transports.length === 0 ||
        !validVoices(choice.voices) ||
        (choice.speechModes !== undefined &&
          (!Array.isArray(choice.speechModes) ||
            choice.speechModes.length === 0 ||
            choice.speechModes.some(
              (mode) =>
                mode === null ||
                typeof mode !== "object" ||
                !["client", "gateway"].includes(mode.input ?? "") ||
                !["client", "gateway"].includes(mode.output ?? ""),
            ))),
    ) ||
    new Set(value.choices.map((choice) => choice.id)).size !== value.choices.length ||
    new Set(value.defaults.map((fallback) => fallback.transport)).size !== value.defaults.length
  )
    throw new Error("The voice gateway returned invalid choices");
  const validated = value as ValidatedVoiceChoices;
  if (
    validated.defaults.some(
      (fallback) =>
        typeof fallback.id !== "string" ||
        fallback.id === "" ||
        !validated.choices.some(
          (choice) => choice.id === fallback.id && choice.transports.includes(fallback.transport),
        ),
    )
  )
    throw new Error("The voice gateway returned invalid choices");
  return validated;
}

function defaultChoiceID(metadata: ValidatedVoiceChoices, transport: VoiceTransport): string | null {
  return metadata.defaults.find((fallback) => fallback.transport === transport)?.id ?? null;
}

// resolveVoiceChoice keeps a saved choice that serves this family, and otherwise
// falls back to the family default: the saved choice serves only the other
// family, or the gateway no longer offers it.
function resolveVoiceChoice(
  metadata: ValidatedVoiceChoices,
  transport: VoiceTransport,
  selected: string | null,
  speech: SpeechSelection | null,
): ValidatedVoiceChoice | null {
  const compatible = compatibleChoices(metadata.choices, transport, speech);
  const fallback = defaultChoiceID(metadata, transport);
  return (
    compatible.find((choice) => choice.id === selected) ??
    compatible.find((choice) => choice.id === fallback) ??
    compatible[0] ??
    null
  );
}

// VoiceSession

function newConversationID(): string {
  // getRandomValues also works in HTTP-hosted native shells.
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) => byte.toString(16).padStart(2, "0")).join("");
}

// One transport attempt owns resources until replacement, disconnect, or failure.
class VoiceConnection {
  ignoreNextRecognizedUtterance = false;
  readonly lifetime = new AbortController();
  /** Aborts each gateway tool call in flight, by call ID, when tool.cancel names it. */
  readonly toolCalls = new Map<string, AbortController>();
  /** The media peer connection of the current peer.plan, null before the first plan and for text. */
  pc: RTCPeerConnection | null = null;
  planID: string | null = null;
  /** Sends peer.playback while the current plan's remote is the provider. */
  playbackTimer: ReturnType<typeof setInterval> | null = null;
  /** Whether peer.output muted the current plan's remote audio. */
  outputMuted = false;
  /** The current plan's open relayed data channels that the client created, by label. */
  readonly relayChannels = new Map<string, RTCDataChannel>();
  /** The gateway's peer.data for labels without an open channel, in order, until one opens. */
  heldPeerData: PeerData[] = [];
  /** Falls back to a new session when a failed peer connection gets no new plan. */
  peerRecoveryTimer: ReturnType<typeof setTimeout> | null = null;
  /** Commits the first microphone route once a peer connection sends it. */
  inputInstalled: (() => void) | null = null;
  channel: ControlChannel | null = null;
  speech: BrowserSpeech | null = null;
  readonly speechBuffer = new BrowserSpeechBuffer();
  microphone: MediaStream | null = null;
  outgoing: ReturnType<MicrophoneInput["connect"]> | null = null;
  speaker: HTMLAudioElement | null = null;
  offerSDP = "";
  answerSDP = "";
  setupTimer: ReturnType<typeof setTimeout> | null = null;
  reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  stopObservingNetwork: (() => void) | null = null;
  recovering = false;

  constructor(readonly gateway: GatewaySnapshot) {}

  clearSetupTimer(): void {
    if (this.setupTimer !== null) clearTimeout(this.setupTimer);
    this.setupTimer = null;
  }

  setSetupTimer(callback: () => void): void {
    this.clearSetupTimer();
    if (!this.lifetime.signal.aborted) this.setupTimer = setTimeout(callback, SETUP_TIMEOUT_MS);
  }

  stopPlaybackReports(): void {
    if (this.playbackTimer !== null) clearInterval(this.playbackTimer);
    this.playbackTimer = null;
  }

  /** Stops the media, tools and timers. The control channel and the peer connection stay open. */
  private release(): void {
    this.lifetime.abort();
    this.stopPlaybackReports();
    this.stopObservingNetwork?.();
    this.stopObservingNetwork = null;
    this.clearSetupTimer();
    if (this.reconnectTimer !== null) clearTimeout(this.reconnectTimer);
    if (this.peerRecoveryTimer !== null) clearTimeout(this.peerRecoveryTimer);
    this.peerRecoveryTimer = null;
    this.speaker?.pause();
    if (this.speaker !== null) this.speaker.srcObject = null;
    this.speechBuffer.clear();
    this.speech?.close();
    this.outgoing?.close();
    this.microphone?.getTracks().forEach((track) => track.stop());
    this.speech = null;
    this.speaker = null;
    this.outgoing = null;
    this.microphone = null;
    this.reconnectTimer = null;
    this.inputInstalled = null;
  }

  /**
   * Ends the session. Returns whether the connection still carries its last messages; dispose() then
   * follows the end of the channel. Media and tools stop at once either way.
   */
  end(): boolean {
    // Ask first: closing the channel tells the gateway to drop the session.
    const ending = this.channel?.end() === true;
    if (ending) this.release();
    else this.dispose();
    return ending;
  }

  dispose(): void {
    this.release();
    this.channel?.close();
    this.pc?.close();
    this.channel = null;
    this.pc = null;
    this.offerSDP = "";
    this.answerSDP = "";
    this.planID = null;
    this.relayChannels.clear();
    this.heldPeerData = [];
  }
}

/** Encodes bytes as standard base64, in chunks that stay within the engine's argument limit. */
function base64(bytes: Uint8Array): string {
  let binary = "";
  for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
  return btoa(binary);
}

export class VoiceSession {
  private readonly _microphoneInput = new MicrophoneInput();
  readonly state: VoiceState;
  /** Public store updater (also the seam tests use to arrange session state). */
  readonly setState: (fn: (s: VoiceState) => VoiceState) => void;

  private _connection: VoiceConnection | null = null;
  /** The last connection of an ended conversation, while the gateway reports its final usage. */
  private _ending: VoiceConnection | null = null;
  // User-gesture audio activation also exists while no transport is connected.
  private _audioAccess = new AbortController();
  private _choicesVersion = -1;
  private _choicesRequest: { version: number; promise: Promise<void> } | null = null;
  private _choicesAttempt = 0;
  private _sessionGateway: GatewaySnapshot | null = null;
  private _sessionChoiceID: string | null = null;
  private _sessionComposable = false;
  private _sessionSpeechModelIDs: Record<SpeechStage, string | null> = { input: null, output: null };
  private _sessionVoiceName: string | null = null;
  // Set once a connection resolves the session selection; recovery then requires it unchanged.
  private _sessionPinned = false;
  private readonly _conversationID: () => string;
  private readonly _setConversationID: (value: string) => string;

  /** Identity shared by setup, tools, and resource subscriptions in this conversation. */
  get conversationID(): string {
    return this._conversationID();
  }
  private _frontendTools: FrontendVoiceToolsSnapshot | null = null;
  private _browserTurnIdle = false;
  private _browserUserSpeechActive = false;
  // The cancelled generation can still report idle after its interruption.
  // Admit output again only when the next submitted user turn starts thinking.
  private _browserCancellation: "none" | "pending" | "acknowledged" = "none";
  private readonly _microphoneMeter = new MicrophoneLevel(
    (level) =>
      this._update((s) => {
        s.micLevel = level;
      }),
    (error) => {
      if (error === null) this.issues.resolve("micLevel");
      else
        this.issues.raise("micLevel", error, {
          label: "enableMicrophoneMeter",
          run: () => this.enableMicrophoneMeter(),
        });
    },
  );
  /** The <audio> element playing remote RTP audio, stored so we can call setSinkId(). */
  /** True while the model is speaking — injected text is buffered and flushed after the turn ends. */
  private _speakerActive = false;
  /** Ends a browser-speech session that stays idle without listening; see _browserListeningStalled. */
  private _listeningWatchdog: ReturnType<typeof setTimeout> | null = null;
  /** Text notifications buffered while the model is speaking; flushed on turn end. */
  private _pendingAlerts: string[] = [];
  /** Latest undelivered text per service resource URI. */
  private readonly _pendingServiceContext = new Map<string, string>();
  /** Text per service resource URI that the current gateway session has, from its setup and later updates. */
  private _deliveredServiceContext = new Map<string, string>();
  private _reconnectEnabled = false;
  /** Replacements started in the current recovery; see RECOVERY_WINDOW_MS. */
  private _reconnectAttempts = 0;
  /** When the current recovery's connection loss happened, or null outside recovery. */
  private _recoveryStartedAt: number | null = null;
  /** When the current session became ready, or null before then. */
  private _readyAt: number | null = null;
  private _recoveryContext = "";
  private readonly _audioRoutes: AudioRoutes;
  private _callMetadata: MediaMetadata | null = null;
  private readonly _chime: VoiceChimePlayer;
  private readonly _modeChime: VoiceModeChime;
  private readonly _thinkingEarcon: ThinkingEarcon;

  /** Problems this session reports; its sources raise and resolve them. */
  readonly issues: VoiceIssues;

  constructor(issues: VoiceIssues, chime?: VoiceChimePlayer, thinkingEarcon?: ThinkingEarcon) {
    this.issues = issues;
    let setup: VoiceSetupPreference | null = null;
    try {
      setup = savedSetup(gatewaySnapshot().url.origin);
    } catch (error) {
      console.warn("Could not load the voice setup", error);
    }
    const [conversationID, setConversationID] = createSignal(newConversationID());
    this._conversationID = conversationID;
    this._setConversationID = setConversationID;
    const [state, setState] = createStore<VoiceState>({
      setupMode: setup?.mode ?? "parts",
      speechInput: setup?.mode === "all-in-one" ? "gateway" : (setup?.partsInput ?? savedSpeechLocation("Input")),
      speechOutput:
        setup?.mode === "all-in-one" ? "gateway" : outputLocation(setup?.partsOutput ?? savedSpeechLocation("Output")),
      speechOff: setup?.mode === "parts" && setup.partsOutput === "off",
      choices: [],
      defaultChoiceIDs: { text: null, webrtc: null },
      speechModels: { input: [], output: [] },
      speechModelIDs: { input: setup?.recognitionModelID ?? null, output: setup?.synthesisModelID ?? null },
      choiceIDs: {
        text: setup?.partsChoiceID ?? null,
        webrtc: setup?.mode === "all-in-one" ? setup.nativeChoiceID : (setup?.partsChoiceID ?? null),
      },
      choicesStatus: "idle",
      voiceName: null,
      voiceStatus: "idle",
      connectStatus: null,
      connectPhase: null,
      connected: false,
      conversationActive: false,
      listening: false,
      speaking: false,
      microphoneMode: "listening",
      activeTool: null,
      toolHistory: [],
      turnState: TurnStateIdle,
      transcript: [],
      usage: null,
      transcriptDraft: null,
      showReasoning: savedReasoning(),
      showUsageStats: savedUsageStats(),
      micLevel: 0,
      audioInputs: [],
      microphoneAccess: null,
      microphoneAccessPending: false,
      audioSwitching: null,
      audioOutputs: [],
      selectedInputId: "",
      selectedOutputId: "",
      languageTag: savedVoiceLanguage(),
      browserVoiceURI: savedBrowserVoiceURI(),
      browserSpeechRate: savedBrowserSpeechRate(),
    });
    this.state = state;
    this._audioRoutes = new AudioRoutes({
      state,
      update: (change) => this._update(change),
      issues,
      connection: () => (this._connection?.recovering ? null : this._connection),
      input: this._microphoneInput,
      microphoneActive: () => this._microphoneActive(),
      microphoneMuted: () => microphoneMuted(this.state),
      monitorMicrophone: (stream) => this._monitorMicrophone(stream),
      microphoneDenied: () => this._microphoneDenied(),
    });
    this.setState = setState;
    this._chime = chime ?? new WebAudioVoiceChime();
    this._modeChime = new VoiceModeChime(this._chime, () => this._chimesAudible());
    this._thinkingEarcon = thinkingEarcon ?? new WebAudioThinkingEarcon();
  }

  // -----------------------------------------------------------------------
  // Public API
  // -----------------------------------------------------------------------

  /** Reactive gateway identity for settings; configuring a host does not start network requests. */
  readonly gatewayIdentity = gatewayVersion;

  get speech(): SpeechSelection {
    return { input: this.state.speechInput, output: this.state.speechOutput };
  }

  get transport(): VoiceTransport {
    return transportFor(this.speech);
  }

  get compatibleChoices(): ValidatedVoiceChoice[] {
    return compatibleChoices(setupChoices(this.state.choices, this.state.setupMode), this.transport, this.speech);
  }

  get composableChoice(): boolean {
    return this.state.choices.find((choice) => choice.id === this.state.choiceIDs[this.transport])?.composable === true;
  }

  /** Available native models or independently selectable language models. */
  choicesForSetup(mode: VoiceSetupMode): ValidatedVoiceChoice[] {
    return setupChoices(this.state.choices, mode);
  }

  private _setupPreference(): VoiceSetupPreference {
    const origin = gatewaySnapshot().url.origin;
    const saved = savedSetup(origin);
    if (this._choicesVersion !== untrack(gatewayVersion))
      return (
        saved ?? {
          mode: "parts",
          nativeChoiceID: null,
          partsChoiceID:
            localStorage.getItem(`gomode.voiceModel.${origin}`) ??
            localStorage.getItem(choiceStorageKey(origin, "text")),
          partsInput: savedSpeechLocation("Input"),
          partsOutput: savedSpeechLocation("Output"),
          recognitionModelID: localStorage.getItem(speechModelStorageKey(origin, "input")),
          synthesisModelID: localStorage.getItem(speechModelStorageKey(origin, "output")),
        }
      );
    const preference: VoiceSetupPreference = saved ?? {
      mode: this.state.setupMode,
      nativeChoiceID:
        this.state.setupMode === "all-in-one"
          ? this.state.choiceIDs.webrtc
          : (this.choicesForSetup("all-in-one")[0]?.id ?? null),
      partsChoiceID:
        this.state.setupMode === "all-in-one" ? this.state.choiceIDs.text : this.state.choiceIDs[this.transport],
      partsInput: savedSpeechLocation("Input"),
      partsOutput: savedSpeechLocation("Output"),
      recognitionModelID: this.state.speechModelIDs.input,
      synthesisModelID: this.state.speechModelIDs.output,
    };
    preference.mode = this.state.setupMode;
    if (preference.mode === "all-in-one") preference.nativeChoiceID = this.state.choiceIDs.webrtc;
    else {
      preference.partsChoiceID = this.state.choiceIDs[this.transport];
      preference.partsInput = this.state.speechInput;
      preference.partsOutput = this.state.speechOff ? "off" : this.state.speechOutput;
      preference.recognitionModelID = this.state.speechModelIDs.input;
      preference.synthesisModelID = this.state.speechModelIDs.output;
    }
    return preference;
  }

  // Compute every effective field before saving or publishing any of them. One
  // storage operation keeps mode switches atomic, including a throwing storage API.
  private _applySetup(preference: VoiceSetupPreference, persist: boolean): void {
    const speech =
      preference.mode === "all-in-one"
        ? { input: "gateway" as const, output: "gateway" as const }
        : { input: preference.partsInput, output: outputLocation(preference.partsOutput) };
    const transport = transportFor(speech);
    const idKey = preference.mode === "all-in-one" ? "nativeChoiceID" : "partsChoiceID";
    const choices = setupChoices(this.state.choices, preference.mode);
    let id = preference[idKey];
    let failure: string | null = null;
    let failureStage: SpeechStage | null = null;
    const compatible = compatibleChoices(choices, transport, speech);
    const ready = this.state.choicesStatus === "ready";
    // A choice this setup does not list, including one the gateway withdrew, falls back to the
    // advertised default, then to the first compatible choice.
    if (ready && !choices.some((choice) => choice.id === id)) id = null;
    if (id === null)
      id =
        (compatible.find((choice) => choice.id === this.state.defaultChoiceIDs[transport]) ?? compatible[0])?.id ??
        null;
    const choice = choices.find((choice) => choice.id === id);
    if (ready) {
      if (choice && !compatible.some((candidate) => candidate.id === id))
        failure = "This model does not support the selected recognition and speech output.";
      else if (id === null) failure = "The voice gateway has no model for this setup. Choose another setup.";
    }
    preference[idKey] = id;
    const models = { input: preference.recognitionModelID, output: preference.synthesisModelID };
    if (choice?.composable) {
      for (const stage of ["input", "output"] as const) {
        if (speech[stage] !== "gateway") continue;
        try {
          models[stage] = resolveSpeechModel(
            this.state.speechModels[stage].map((model) => model.id),
            models[stage],
            stage,
          );
        } catch (error) {
          if (failure === null) {
            failure = error instanceof Error ? error.message : String(error);
            failureStage = stage;
          }
        }
      }
      preference.recognitionModelID = models.input;
      preference.synthesisModelID = models.output;
    }
    const origin = gatewaySnapshot().url.origin;
    let name: string | null = null;
    let voiceFailure: string | null = null;
    let voiceStatus: VoiceState["voiceStatus"] = "ready";
    try {
      name = choice
        ? savedSpeakingVoice(
            gatewaySpeakingVoices(
              origin,
              choice,
              this.state.speechModels.output,
              models.output,
              speech.output,
              this.state.languageTag,
            ),
          )
        : null;
    } catch (error) {
      // Storage reads can fail; the speaking voice picker reports it and offers a retry.
      if (persist) throw error;
      voiceFailure = error instanceof Error ? error.message : String(error);
      voiceStatus = "error";
    }
    if (persist) localStorage.setItem(setupStorageKey(origin), JSON.stringify(preference));
    batch(() => {
      this._reportChoices(failure, failureStage);
      this._reportVoiceName(voiceFailure);
    });
    this.setState((s) => ({
      ...s,
      setupMode: preference.mode,
      speechInput: speech.input,
      speechOutput: speech.output,
      speechOff: preference.mode === "parts" && preference.partsOutput === "off",
      choiceIDs: {
        text: preference.partsChoiceID,
        webrtc: preference.mode === "all-in-one" ? preference.nativeChoiceID : preference.partsChoiceID,
      },
      speechModelIDs: models,
      voiceName: name,
      voiceStatus,
    }));
    this._audioRoutes.releaseUnownedIssues();
  }

  /** Switch the effective setup while remembering the other setup's selections. */
  selectSetupMode(mode: VoiceSetupMode): void {
    if (this.state.connected || this.state.connectStatus !== null)
      throw new Error("End the session before changing voice setup");
    if (mode !== "all-in-one" && mode !== "parts") throw new Error("Invalid voice setup");
    if (this._choicesVersion !== untrack(gatewayVersion) || this.state.choicesStatus !== "ready")
      throw new Error("Load voice choices before selecting a setup");
    const choices = setupChoices(this.state.choices, mode);
    if (choices.length === 0) throw new Error("This voice setup is unavailable. Choose another setup.");
    const next = this._setupPreference();
    next.mode = mode;
    this._applySetup(next, true);
  }

  /** Select a browser stage, one configured gateway model, or no speech output as one saved change. */
  selectSpeechStage(stage: SpeechStage, location: SpeechOutputSelection, modelID: string | null): void {
    if (this.state.connected || this.state.connectStatus !== null)
      throw new Error("End the session before changing speech settings");
    if (location !== "client" && location !== "gateway" && (location !== "off" || stage !== "output"))
      throw new Error("Invalid speech location");
    if (location === "client" && !(stage === "input" ? browserRecognitionAvailable() : browserSynthesisAvailable()))
      throw new Error(
        `Browser ${stage === "input" ? "recognition" : "speech output"} is unavailable. Use a configured model.`,
      );
    if (modelID !== null && !this.state.speechModels[stage].some((model) => model.id === modelID))
      throw new Error("Choose an available speech model");
    const next = this._setupPreference();
    next.mode = "parts";
    if (stage === "input") {
      next.partsInput = outputLocation(location);
      if (modelID !== null) next.recognitionModelID = modelID;
    } else {
      next.partsOutput = location;
      if (modelID !== null) next.synthesisModelID = modelID;
    }
    this._applySetup(next, true);
  }

  /** Save one gateway speech stage independently of the selected language model. */
  selectSpeechModel(stage: SpeechStage, id: string): void {
    if (
      this._choicesVersion !== untrack(gatewayVersion) ||
      this.state.choicesStatus !== "ready" ||
      !this.composableChoice ||
      this.speech[stage] !== "gateway"
    )
      throw new Error("Load an available gateway speech stage before selecting its model");
    this.selectSpeechStage(stage, "gateway", id);
  }

  get speakingVoices(): string[] {
    return this._speakingVoices()?.names ?? [];
  }

  /** The voice the gateway speaks with when none is chosen, or "" when the provider picks it. */
  get defaultSpeakingVoice(): string {
    return this._speakingVoices()?.defaultName ?? "";
  }

  // The speaking voices of the selected setup, or null without gateway speech.
  private _speakingVoices(): SpeakingVoices | null {
    const choice = this.state.choices.find((choice) => choice.id === this.state.choiceIDs.webrtc);
    if (!choice) return null;
    return gatewaySpeakingVoices(
      gatewaySnapshot().url.origin,
      choice,
      this.state.speechModels.output,
      this.state.speechModelIDs.output,
      this.state.speechOutput,
      this.state.languageTag,
    );
  }

  /** Save a supported speaking voice for this gateway and backend choice. */
  selectSpeakingVoice(name: string): void {
    if (this.state.connected || this.state.connectStatus !== null)
      throw new Error("End the session before changing speaking voice");
    if (
      this._choicesVersion !== untrack(gatewayVersion) ||
      this.state.choicesStatus !== "ready" ||
      this.state.voiceStatus !== "ready" ||
      (name !== "" && !this.speakingVoices.includes(name))
    )
      throw new Error("Choose an available speaking voice");
    const voices = this._speakingVoices();
    if (voices === null) throw new Error("Choose a voice model first");
    localStorage.setItem(voices.key, name);
    this._update((s) => {
      s.voiceName = name;
    });
    this._reportVoiceName(null);
  }

  /** Discover settings choices on demand, keeping obsolete responses out of the current gateway. */
  async loadVoiceChoices(): Promise<void> {
    const snapshot = gatewaySnapshot();
    if (this.state.connected || this.state.connectStatus !== null) return;
    if (this._choicesRequest?.version === snapshot.version) {
      await this._choicesRequest.promise;
      if (snapshot.version === untrack(gatewayVersion) && this.state.choicesStatus === "idle")
        return this.loadVoiceChoices();
      return;
    }
    const attempt = ++this._choicesAttempt;
    const promise = this._loadVoiceChoices(snapshot, attempt);
    this._choicesRequest = { version: snapshot.version, promise };
    await promise;
    if (this._choicesRequest?.promise === promise) this._choicesRequest = null;
  }

  private async _loadVoiceChoices(snapshot: GatewaySnapshot, attempt: number): Promise<void> {
    try {
      this._update((s) => {
        s.choicesStatus = "loading";
        s.voiceStatus = "idle";
      });
      this._reportChoices(null, null);
      this._reportVoiceName(null);
      const setup = savedSetup(snapshot.url.origin);
      const speechModelIDs = {
        input: setup?.recognitionModelID ?? localStorage.getItem(speechModelStorageKey(snapshot.url.origin, "input")),
        output: setup?.synthesisModelID ?? localStorage.getItem(speechModelStorageKey(snapshot.url.origin, "output")),
      };
      if (this._choicesVersion !== snapshot.version) {
        const choiceIDs = {
          text: savedVoiceChoice(snapshot.url.origin, "text"),
          webrtc: savedVoiceChoice(snapshot.url.origin, "webrtc"),
        };
        const setup = savedSetup(snapshot.url.origin);
        this._choicesVersion = snapshot.version;
        this._update((s) => {
          s.setupMode = setup?.mode ?? "parts";
          s.speechInput =
            setup?.mode === "all-in-one" ? "gateway" : (setup?.partsInput ?? savedSpeechLocation("Input"));
          s.speechOutput =
            setup?.mode === "all-in-one"
              ? "gateway"
              : outputLocation(setup?.partsOutput ?? savedSpeechLocation("Output"));
          s.speechOff = setup?.mode === "parts" && setup.partsOutput === "off";
          s.choices = [];
          s.defaultChoiceIDs = { text: null, webrtc: null };
          s.speechModels = { input: [], output: [] };
          s.speechModelIDs = speechModelIDs;
          s.choiceIDs = choiceIDs;
        });
        this._audioRoutes.releaseUnownedIssues();
      }
      const metadata = validateVoiceChoices(await snapshot.api.voiceChoices());
      if (snapshot.version !== untrack(gatewayVersion) || attempt !== this._choicesAttempt) return;
      if (this.state.connected || this.state.connectStatus !== null) {
        // Session admission owns selection until it succeeds or is released.
        // Idle lets inactive settings retry the discarded request exactly once.
        this._update((s) => {
          s.choicesStatus = "idle";
        });
        return;
      }
      this._update((s) => {
        s.choices = metadata.choices;
        s.defaultChoiceIDs = { text: defaultChoiceID(metadata, "text"), webrtc: defaultChoiceID(metadata, "webrtc") };
        s.speechModels = { input: metadata.recognitionModels ?? [], output: metadata.synthesisModels ?? [] };
        s.speechModelIDs = speechModelIDs;
        s.choicesStatus = "ready";
      });
      this._resolveFamilies(snapshot.url.origin, metadata);
    } catch (error) {
      if (snapshot.version !== untrack(gatewayVersion) || attempt !== this._choicesAttempt) return;
      this._update((s) => {
        s.choicesStatus = "error";
      });
      this._reportChoices(error instanceof Error ? error.message : String(error), null);
    }
  }

  /** Restore the saved setup; withdrawn selections show their fallbacks until the next edit saves them. */
  private _resolveFamilies(origin: string, metadata: ValidatedVoiceChoices): void {
    let preference = savedSetup(origin);
    if (preference === null) {
      const selected = this.state.choiceIDs[this.transport] ?? savedVoiceChoice(origin, this.transport);
      const initial =
        metadata.choices.find((choice) => choice.id === selected) ??
        metadata.choices.find((choice) => choice.id === defaultChoiceID(metadata, this.transport));
      const mode: VoiceSetupMode =
        initial && nativeVoiceChoice(initial)
          ? "all-in-one"
          : setupChoices(metadata.choices, "parts").length > 0
            ? "parts"
            : "all-in-one";
      preference = {
        mode,
        nativeChoiceID:
          initial && nativeVoiceChoice(initial)
            ? initial.id
            : (setupChoices(metadata.choices, "all-in-one")[0]?.id ?? null),
        partsChoiceID:
          initial && !nativeVoiceChoice(initial)
            ? initial.id
            : mode === "parts"
              ? selected
              : localStorage.getItem(choiceStorageKey(origin, "text")),
        partsInput: this.state.speechInput,
        partsOutput: this.state.speechOff ? "off" : this.state.speechOutput,
        recognitionModelID: this.state.speechModelIDs.input,
        synthesisModelID: this.state.speechModelIDs.output,
      };
      if (preference.partsChoiceID === null) {
        const parts = setupChoices(metadata.choices, "parts");
        preference.partsChoiceID =
          parts.find((choice) => choice.id === defaultChoiceID(metadata, "text"))?.id ?? parts[0]?.id ?? null;
      }
      // Fixed presets are omitted when named language models are available.
      const partsChoiceID = preference.partsChoiceID;
      if (
        partsChoiceID !== null &&
        metadata.choices.some((choice) => choice.id === partsChoiceID) &&
        !setupChoices(metadata.choices, "parts").some((choice) => choice.id === partsChoiceID)
      )
        preference.partsChoiceID = null;
    }
    this._applySetup(preference, false);
  }

  /** Persist a model only after validating it against the current setup. */
  selectChoice(choiceID: string): void {
    if (this.state.connected || this.state.connectStatus !== null)
      throw new Error("End the session before changing voice choice");
    if (this._choicesVersion !== untrack(gatewayVersion) || this.state.choicesStatus !== "ready")
      throw new Error("Load voice choices before selecting one");
    const choice = setupChoices(this.state.choices, this.state.setupMode).find(
      (candidate) => candidate.id === choiceID,
    );
    if (!choice) throw new Error("Choose an available voice choice");
    const next = this._setupPreference();
    next.mode = nativeVoiceChoice(choice) ? "all-in-one" : "parts";
    if (next.mode === "all-in-one") next.nativeChoiceID = choiceID;
    else next.partsChoiceID = choiceID;
    this._applySetup(next, true);
  }

  // Resolves the session's choice.
  private async _resolveSessionChoice(attempt: VoiceConnection): Promise<{ choiceID: string } | null> {
    const snapshot = attempt.gateway;
    const metadata = validateVoiceChoices(await snapshot.api.voiceChoices());
    if (!this._ownsConnection(attempt)) return null;
    if (snapshot.version === untrack(gatewayVersion)) {
      // A connect-time refresh owns publication over an older settings request.
      this._choicesAttempt++;
      this._choicesVersion = snapshot.version;
      const transport = this.transport;
      this._update((s) => {
        s.choices = metadata.choices;
        s.defaultChoiceIDs = { text: defaultChoiceID(metadata, "text"), webrtc: defaultChoiceID(metadata, "webrtc") };
        s.speechModels = { input: metadata.recognitionModels ?? [], output: metadata.synthesisModels ?? [] };
        s.choiceIDs = { ...s.choiceIDs, [transport]: this._sessionChoiceID };
        s.speechModelIDs = { ...this._sessionSpeechModelIDs };
        s.choicesStatus = "ready";
      });
      this._reportChoices(null, null);
    }
    // A new session falls back from withdrawn selections; a recovering session keeps its own or fails.
    const pinned = this._sessionPinned;
    let choice: ValidatedVoiceChoice | null;
    try {
      const stored = savedSetup(snapshot.url.origin);
      const selected = metadata.choices.find(
        (choice) => choice.id === (this._sessionChoiceID ?? defaultChoiceID(metadata, this.transport)),
      );
      if (!pinned && stored === null && selected && nativeVoiceChoice(selected) && this.transport === "webrtc")
        this._update((s) => {
          s.setupMode = "all-in-one";
          s.speechInput = "gateway";
          s.speechOutput = "gateway";
        });
      const choices = setupChoices(metadata.choices, this.state.setupMode);
      if (pinned) {
        choice =
          compatibleChoices(choices, this.transport, this.speech).find(
            (choice) => choice.id === this._sessionChoiceID,
          ) ?? null;
        if (choice === null) throw new Error(SESSION_CHOICE_UNAVAILABLE);
      } else {
        choice = resolveVoiceChoice({ ...metadata, choices }, this.transport, this._sessionChoiceID, this.speech);
        if (choice === null)
          throw new Error("The voice gateway has no model for the selected recognition and speech output");
      }
      this._sessionChoiceID = choice.id;
      this._sessionComposable = choice.composable === true;
      for (const stage of ["input", "output"] as const) {
        if (!this._sessionComposable || this.speech[stage] !== "gateway") continue;
        const models = stage === "input" ? (metadata.recognitionModels ?? []) : (metadata.synthesisModels ?? []);
        const id = this._sessionSpeechModelIDs[stage];
        if (pinned && !models.some((model) => model.id === id)) throw new Error(SESSION_MODEL_UNAVAILABLE);
        this._sessionSpeechModelIDs[stage] = resolveSpeechModel(
          models.map((model) => model.id),
          id,
          stage,
        );
      }
    } catch (error) {
      if (snapshot.version !== untrack(gatewayVersion)) throw error;
      throw new SettingsFailure("choices", error instanceof Error ? error.message : String(error));
    }
    const choiceID = choice.id;
    const output = this.state.speechOutput;
    const voices = gatewaySpeakingVoices(
      snapshot.url.origin,
      choice,
      metadata.synthesisModels ?? [],
      this._sessionSpeechModelIDs.output,
      output,
      this.state.languageTag,
    );
    const offered = voices?.names ?? [];
    if (pinned && output === "gateway" && this._sessionVoiceName && !offered.includes(this._sessionVoiceName))
      throw new Error(SESSION_VOICE_UNAVAILABLE);
    // A saved voice the choice no longer offers falls back to the provider default.
    let name: string;
    try {
      name =
        output !== "gateway"
          ? ""
          : this._sessionVoiceName !== null &&
              (this._sessionVoiceName === "" || offered.includes(this._sessionVoiceName))
            ? this._sessionVoiceName
            : savedSpeakingVoice(voices);
    } catch (error) {
      if (snapshot.version !== untrack(gatewayVersion)) throw error;
      this._update((s) => {
        s.voiceName = null;
        s.voiceStatus = "error";
      });
      throw new SettingsFailure("voiceName", error instanceof Error ? error.message : String(error));
    }
    this._sessionVoiceName = name;
    this._sessionPinned = true;
    if (snapshot.version === untrack(gatewayVersion))
      this._update((s) => {
        s.choiceIDs = { ...s.choiceIDs, [this.transport]: choiceID };
        for (const stage of ["input", "output"] as const) {
          if (this._sessionSpeechModelIDs[stage] !== null) s.speechModelIDs[stage] = this._sessionSpeechModelIDs[stage];
        }
        s.voiceName = name;
        s.voiceStatus = "ready";
      });
    if (snapshot.version === untrack(gatewayVersion)) this._reportVoiceName(null);
    return { choiceID };
  }

  /** Save recognition ownership for the next session. */
  selectSpeechInput(location: SpeechLocation): void {
    this._selectSpeech("Input", location);
  }

  /** Save synthesis ownership for the next session. */
  selectSpeechOutput(location: SpeechOutputSelection): void {
    this._selectSpeech("Output", location);
  }

  private _selectSpeech(stage: "Input" | "Output", location: SpeechOutputSelection): void {
    this.selectSpeechStage(stage === "Input" ? "input" : "output", location, null);
  }

  /** Save the browser's speaking voice independently of gateway voices. */
  selectBrowserVoice(uri: string): void {
    if (this.state.connected || this.state.connectStatus !== null)
      throw new Error("End the session before changing speaking voice");
    if (
      uri !== "" &&
      !window.speechSynthesis
        .getVoices()
        .some((voice) => voice.voiceURI === uri && browserVoiceMatchesLanguage(voice, this.state.languageTag))
    )
      throw new Error("Choose an available speaking voice");
    localStorage.setItem("gomode.browserVoiceURI", uri);
    this.setState((s) => ({ ...s, browserVoiceURI: uri }));
  }

  /** Save browser synthesis speed for the next session. */
  selectBrowserSpeechRate(rate: number): void {
    if (this.state.connected || this.state.connectStatus !== null)
      throw new Error("End the session before changing speaking speed");
    validateBrowserSpeechRate(rate);
    localStorage.setItem("gomode.browserSpeechRate", String(rate));
    this.setState((s) => ({ ...s, browserSpeechRate: rate }));
  }

  /** Save the language for the next session. An active session keeps its language. */
  selectLanguage(tag: string): void {
    if (this.state.connected || this.state.connectStatus !== null)
      throw new Error("End the session before changing language");
    const normalized = normalizeVoiceLanguage(tag);
    localStorage.setItem("gomode.voiceLanguage", normalized);
    this.setState((s) => ({ ...s, languageTag: normalized }));
    // Gateway voices that each speak one language follow it.
    if (this._choicesVersion === untrack(gatewayVersion) && this.state.choicesStatus === "ready")
      this._applySetup(this._setupPreference(), false);
  }

  /** Control reasoning display immediately and request provider reasoning on the next connection. */
  setShowReasoning(show: boolean): void {
    localStorage.setItem("gomode.voiceReasoning", show ? "on" : "off");
    this.setState((s) => ({ ...s, showReasoning: show }));
  }

  /** Save whether the overlay displays reported usage, independently of collection. */
  setShowUsageStats(show: boolean): void {
    localStorage.setItem("gomode.voiceUsageStats", show ? "on" : "off");
    this.setState((s) => ({ ...s, showUsageStats: show }));
  }

  /** Enumerate audio devices and apply the route owner's arrival policy. */
  enumerateDevices(): Promise<void> {
    return this._audioRoutes.enumerateDevices();
  }

  /** Select an input immediately or queue it behind the current replacement. */
  selectInputDevice(deviceId: string): Promise<void> {
    return this._audioRoutes.selectInputDevice(deviceId);
  }

  // The microphone sends nothing before session.ready, so the model hears no speech it cannot answer.
  private _microphoneActive(): boolean {
    return (
      this.state.connected &&
      this._connection?.recovering !== true &&
      !microphoneMuted(this.state) &&
      (this.state.speechInput === "gateway" || this.state.listening)
    );
  }

  private _monitorMicrophone(stream: MediaStream): void {
    this._microphoneMeter.start(
      stream,
      () => (this._connection?.microphone ?? null) === stream && this._microphoneActive(),
    );
  }

  /** Resume analysis from a user activation if browser audio policy paused it. */
  enableMicrophoneMeter(): Promise<void> {
    const signal = this._audioAccess.signal;
    const activation = this._microphoneMeter.prepare();
    const processing =
      this.state.speechInput === "gateway"
        ? this._microphoneInput.prepare().then(
            () => {
              if (!signal.aborted) this.issues.resolve("microphoneProcessing");
            },
            (error: unknown) => {
              if (!signal.aborted)
                this.issues.raise(
                  "microphoneProcessing",
                  `Could not activate microphone processing: ${String(error)}`,
                  null,
                );
            },
          )
        : Promise.resolve();
    const microphone = this._connection?.microphone;
    if (microphone) this._monitorMicrophone(microphone);
    return Promise.all([activation, processing]).then(() => undefined);
  }

  /** Select an output immediately or queue it behind the current replacement. */
  selectOutputDevice(deviceId: string): Promise<void> {
    return this._audioRoutes.selectOutputDevice(deviceId);
  }

  private _restoreColdSetup(snapshot: GatewaySnapshot): VoiceSetupPreference | null {
    if (this._choicesVersion === snapshot.version && this.state.choicesStatus === "ready") return null;
    const setup = savedSetup(snapshot.url.origin);
    this.setState((s) => ({
      ...s,
      setupMode: setup?.mode ?? "parts",
      speechInput: setup?.mode === "all-in-one" ? "gateway" : (setup?.partsInput ?? savedSpeechLocation("Input")),
      speechOutput:
        setup?.mode === "all-in-one" ? "gateway" : outputLocation(setup?.partsOutput ?? savedSpeechLocation("Output")),
      speechOff: setup?.mode === "parts" && setup.partsOutput === "off",
      choiceIDs: {
        text: setup?.partsChoiceID ?? null,
        webrtc: setup?.mode === "all-in-one" ? setup.nativeChoiceID : (setup?.partsChoiceID ?? null),
      },
    }));
    this._audioRoutes.releaseUnownedIssues();
    return setup;
  }

  /** Unlock chime playback while a browser user-activation event is still active. */
  prepareAudio(): void {
    if (!this.state.connected && this.state.connectStatus === null) {
      try {
        this._restoreColdSetup(gatewaySnapshot());
      } catch (error) {
        this._setError(error instanceof Error ? error.message : String(error));
        return;
      }
    }
    if (
      (this.state.speechInput === "client" && !browserRecognitionAvailable()) ||
      (this.state.speechOutput === "client" && !this.state.speechOff && !browserSynthesisAvailable())
    )
      return;
    void this.enableMicrophoneMeter();
    if (this.state.speechOff) return;
    if (this.state.speechOutput === "client" && browserSpeechAvoidsChimes()) {
      window.speechSynthesis.resume();
      return;
    }
    this._chime.prepare();
    if (this.state.speechOutput === "client") this._thinkingEarcon.prepare();
  }

  /** Observe permission changes without prompting. The overlay owns this subscription. */
  observeMicrophoneAccess(): () => void {
    let disposed = false;
    let permission: PermissionStatus | null = null;
    const update = () => {
      if (disposed || permission === null) return;
      const access = permission.state;
      if (
        access === "denied" &&
        this.state.microphoneAccess !== "denied" &&
        (this._connection !== null || this.state.connectStatus !== null)
      ) {
        this.disconnect();
      }
      this._update((s) => {
        s.microphoneAccess = access;
      });
    };
    if (navigator.permissions) {
      void navigator.permissions
        .query({ name: "microphone" })
        .then((status) => {
          if (disposed) return;
          permission = status;
          permission.addEventListener("change", update);
          update();
        })
        .catch((error: unknown) => {
          // Some browsers expose Permissions but do not implement microphone queries.
          if (!(error instanceof TypeError)) console.warn("Could not read microphone permission", error);
        });
    }
    window.addEventListener("focus", update);
    return () => {
      disposed = true;
      permission?.removeEventListener("change", update);
      window.removeEventListener("focus", update);
    };
  }

  /** A user gesture can request access without starting voice or retaining a microphone stream. */
  async requestMicrophoneAccess(): Promise<void> {
    if (this.state.microphoneAccessPending) return;
    const signal = this._audioAccess.signal;
    this._update((s) => {
      s.microphoneAccessPending = true;
    });
    try {
      if (!navigator.mediaDevices?.getUserMedia)
        throw new Error("Microphone access requires HTTPS and a supported browser.");
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      stream.getTracks().forEach((track) => track.stop());
      if (signal.aborted) return;
      this._update((s) => {
        s.microphoneAccess = "granted";
      });
      this.issues.resolve("microphone");
      await this.enumerateDevices();
    } catch (error) {
      if (signal.aborted) return;
      if (error instanceof DOMException && error.name === "NotAllowedError") this._microphoneDenied();
      else this.issues.raise("microphone", `Could not enable microphone: ${String(error)}`, null);
    } finally {
      this._update((s) => {
        s.microphoneAccessPending = false;
      });
    }
  }

  private _microphoneDenied(): void {
    this.disconnect();
    this._update((s) => {
      s.microphoneAccess = "denied";
    });
    // The denied microphone control owns this failure and its recovery.
    this.issues.resolve("connection", "microphone", "microphoneProcessing");
  }

  /** Retry playback directly from a user gesture after browser autoplay restrictions. */
  async resumeAudio(): Promise<void> {
    const connection = this._connection;
    if (connection === null || !this._ownsConnection(connection)) return;
    const audio = connection.speaker;
    if (audio === null) return;
    try {
      await audio.play();
      if (this._ownsConnection(connection) && connection.speaker === audio) this.issues.resolve("playback");
    } catch (error) {
      if (this._ownsConnection(connection) && connection.speaker === audio)
        this.issues.raise("playback", `Sound could not start: ${String(error)}`, {
          label: "enableSound",
          run: () => this.resumeAudio(),
        });
    }
  }

  /** Start a new voice session via WebRTC data channel through the host backend. */
  async connect(): Promise<void> {
    this._sessionGateway?.preparation?.retireSession(this.conversationID);
    this._frontendTools = captureFrontendVoiceTools();
    this._setConversationID(newConversationID());
    this._sessionGateway = gatewaySnapshot();
    this._sessionVoiceName = null;
    this._sessionPinned = false;
    try {
      const catalogReady =
        this._choicesVersion === this._sessionGateway.version && this.state.choicesStatus === "ready";
      const setup = this._restoreColdSetup(this._sessionGateway);
      this.prepareAudio();
      this._modeChime.started();
      for (const stage of ["input", "output"] as const) {
        this._sessionSpeechModelIDs[stage] = catalogReady
          ? this.state.speechModelIDs[stage]
          : ((stage === "input" ? setup?.recognitionModelID : setup?.synthesisModelID) ??
            localStorage.getItem(speechModelStorageKey(this._sessionGateway.url.origin, stage)));
      }
      this._sessionChoiceID = catalogReady
        ? this.state.choiceIDs[this.transport]
        : savedVoiceChoice(this._sessionGateway.url.origin, this.transport);
      if (catalogReady) {
        const choice = this.state.choices.find((choice) => choice.id === this._sessionChoiceID);
        const voices =
          choice &&
          gatewaySpeakingVoices(
            this._sessionGateway.url.origin,
            choice,
            this.state.speechModels.output,
            this.state.speechModelIDs.output,
            this.state.speechOutput,
            this.state.languageTag,
          );
        if (choice && (this.state.speechOutput !== "gateway" || voices?.names.length))
          this._sessionVoiceName = savedSpeakingVoice(voices ?? null);
      }
    } catch (error) {
      this._update((s) => {
        s.voiceName = null;
        s.voiceStatus = "error";
      });
      this._failSession("voiceName", error instanceof Error ? error.message : String(error));
      return;
    }
    this._reconnectEnabled = true;
    await this._connect(false);
  }

  private async _prepareHostSession(attempt: VoiceConnection): Promise<boolean> {
    const snapshot = attempt.gateway;
    const signal = attempt.lifetime.signal;
    if (signal.aborted || !this._ownsConnection(attempt)) return false;
    try {
      await snapshot.preparation?.prepareSession(this.conversationID, signal);
    } catch (error) {
      if (signal.aborted || !this._ownsConnection(attempt)) return false;
      if (error instanceof DOMException && error.name === "AbortError") {
        this.disconnect();
        return false;
      }
      // Selected-item context is advisory; an ordinary publication failure must
      // not prevent the otherwise independent voice transport from starting.
      // Publication diagnostics and recovery belong to the preparation owner.
    }
    return !signal.aborted && this._ownsConnection(attempt);
  }

  private async _connect(preserveTranscript: boolean): Promise<void> {
    if (this.transport === "text") {
      await this._connectBrowser(preserveTranscript);
      return;
    }
    if (
      (this.state.speechInput === "client" && !browserRecognitionAvailable()) ||
      (this.state.speechOutput === "client" && !this.state.speechOff && !browserSynthesisAvailable())
    ) {
      this._setError("Browser recognition or speech output is unavailable. Use the gateway.");
      return;
    }
    if (!this._sessionGateway) {
      this._setError("Voice gateway session is unavailable");
      return;
    }
    const attempt = new VoiceConnection(this._sessionGateway);
    this._replaceConnection(attempt, true);
    if (this._connection !== attempt) return;
    if (!preserveTranscript) {
      this._update((s) => {
        s.usage = null;
      });
      this._reconnectAttempts = 0;
      this._recoveryStartedAt = null;
      this._readyAt = null;
      this._recoveryContext = "";
      this._pendingAlerts = [];
      this._pendingServiceContext.clear();
      this._clearTranscript();
    }
    this._setStatus("setup", "Setting up WebRTC…");

    try {
      if (!(await this._prepareHostSession(attempt))) return;
      const resolved = await this._resolveSessionChoice(attempt);
      if (resolved === null || this._connection !== attempt) return;
      const { choiceID } = resolved;
      const [systemInstruction, mcpTools, serviceContext] = await Promise.all([
        mcpClient.serverInstructions({ sessionID: this.conversationID }),
        mcpClient.listTools({ sessionID: this.conversationID }),
        // Initial service context is advisory. A resource failure must not make
        // the independent voice transport unavailable.
        readInitialModelContext({ sessionID: this.conversationID }),
      ]);
      if (!this._ownsConnection(attempt)) return;
      // This client owns the bounded session baseline and refreshes it on every
      // reconnect; ConversationContext.ts owns the context contract.

      if (this.state.speechInput === "gateway") {
        await this._microphoneInput.prepare();
        this.issues.resolve("microphoneProcessing");
      }
      if (!this._ownsConnection(attempt)) return;
      // Browser AEC precedes outgoing attenuation and Opus encoding.
      const inputId = this.state.selectedInputId;
      const micConstraints: MediaStreamConstraints = {
        audio: this.state.speechInput === "gateway" && inputId ? { deviceId: { exact: inputId } } : true,
        video: false,
      };
      // Initial acquisition owns input routing too: devicechange must queue any
      // arrival until the first stream has been installed on a PeerConnection.
      const inputInstalled = this._audioRoutes.beginCapture();
      if (!navigator.mediaDevices?.getUserMedia)
        throw new Error("Microphone access requires HTTPS and a supported browser.");
      const micStream = await navigator.mediaDevices.getUserMedia(micConstraints);
      if (!this._ownsConnection(attempt)) {
        micStream.getTracks().forEach((track) => track.stop());
        return;
      }
      attempt.microphone = micStream;
      this._update((s) => {
        s.microphoneAccess = "granted";
      });
      // The microphone stays off until session.ready; see _microphoneActive.
      micStream.getAudioTracks().forEach((track) => {
        track.enabled = this._microphoneActive();
      });
      if (this.state.speechInput === "gateway") {
        attempt.outgoing = this._microphoneInput.connect(micStream);
        for (const track of attempt.outgoing.stream.getAudioTracks()) track.enabled = this._microphoneActive();
      }
      attempt.inputInstalled = () => inputInstalled(inputId);
      await this.enumerateDevices();
      if (!this._ownsConnection(attempt)) return;
      const activeMicStream = attempt.microphone;
      if (activeMicStream === null) return;
      this._monitorMicrophone(activeMicStream);

      // The gateway answers session.setup with peer.plan; _applyPeerPlan
      // negotiates media on the control WebSocket.
      this._setStatus("signaling", "Signaling…");
      const channel = this._openControl(attempt, "webrtc", choiceID, () =>
        this._sendSetup(mcpTools, systemInstruction, serviceContext),
      );
      this._createBrowserSpeech(attempt, channel);
      await channel.start();
      if (!this._ownsConnection(attempt)) return;
      attempt.setSetupTimer(() => {
        if (this._ownsChannel(attempt, channel) && !this.state.connected) this._setConnectionTimeoutError(attempt);
      });
      this._update((s) => {
        s.listening = true;
      });
    } catch (e: unknown) {
      if (this._ownsConnection(attempt)) {
        if (e instanceof DOMException && e.name === "NotAllowedError") this._microphoneDenied();
        else if (e instanceof NetworkRequestError && (preserveTranscript || !navigator.onLine))
          this._scheduleReconnect(attempt, "Network connection failed", 1000);
        else if (e instanceof SettingsFailure) this._failSession(e.key, e.message);
        else this._setError(e instanceof Error ? e.message : "WebRTC connection failed");
      }
    }
  }

  private async _connectBrowser(preserveTranscript: boolean): Promise<void> {
    if (!this._sessionGateway) {
      this._setError("Voice gateway session is unavailable");
      return;
    }
    const attempt = new VoiceConnection(this._sessionGateway);
    this._replaceConnection(attempt, true);
    if (this._connection !== attempt) return;
    this._reconnectEnabled = true;
    this._speakerActive = false;
    if (!preserveTranscript) {
      this._pendingAlerts = [];
      this._pendingServiceContext.clear();
      this._reconnectAttempts = 0;
      this._recoveryStartedAt = null;
      this._readyAt = null;
      this._recoveryContext = "";
      this._clearTranscript();
      this._update((s) => {
        s.usage = null;
      });
    }
    this._update((s) => {
      s.connected = false;
      s.speaking = false;
      s.activeTool = null;
      s.turnState = TurnStateIdle;
    });
    this._setStatus("setup", "Setting up browser speech…");
    if (!browserRecognitionAvailable() || !browserSynthesisAvailable()) {
      this._setError("Browser recognition or speech output is unavailable. Use the gateway.");
      return;
    }
    try {
      if (!(await this._prepareHostSession(attempt))) return;
      const resolved = await this._resolveSessionChoice(attempt);
      if (resolved === null || this._connection !== attempt) return;
      const { choiceID } = resolved;
      const [systemInstruction, tools, serviceContext] = await Promise.all([
        mcpClient.serverInstructions({ sessionID: this.conversationID }),
        mcpClient.listTools({ sessionID: this.conversationID }),
        readInitialModelContext({ sessionID: this.conversationID }),
      ]);
      if (!this._ownsConnection(attempt)) return;
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
      if (!this._ownsConnection(attempt)) {
        stream.getTracks().forEach((track) => track.stop());
        return;
      }
      attempt.microphone = stream;
      stream.getAudioTracks().forEach((track) => {
        track.enabled = this._microphoneActive();
      });
      this._update((s) => {
        s.microphoneAccess = "granted";
      });
      this._monitorMicrophone(stream);
      const channel = this._openControl(attempt, "text", choiceID, () =>
        this._sendSetup(tools, systemInstruction, serviceContext),
      );
      this._createBrowserSpeech(attempt, channel);
      await channel.start();
      if (!this._ownsConnection(attempt)) return;
      attempt.setSetupTimer(() => {
        if (this._ownsChannel(attempt, channel) && !this.state.connected) this._setError("Voice connection timed out.");
      });
    } catch (error) {
      if (this._ownsConnection(attempt)) {
        if (error instanceof DOMException && error.name === "NotAllowedError") this._microphoneDenied();
        else if (error instanceof NetworkRequestError && (preserveTranscript || !navigator.onLine))
          this._scheduleReconnect(attempt, "Network connection failed", 1000);
        else if (error instanceof SettingsFailure) this._failSession(error.key, error.message);
        else this._setError(error instanceof Error ? error.message : "Text voice connection failed");
      }
    }
  }

  /**
   * Creates the session's control WebSocket channel; start() opens it. Each connection, the first
   * and each that resumes the session, takes a new single-use ticket.
   */
  private _openControl(
    attempt: VoiceConnection,
    transport: VoiceTransport,
    choiceID: string,
    sendSetup: () => void,
  ): ControlChannel {
    const snapshot = attempt.gateway;
    const dial = async (): Promise<WebSocket> => {
      const service = snapshot.serviceProvider === null ? null : await snapshot.serviceProvider();
      const response = await snapshot.api.voiceSessionTicket(
        service === null ? { choiceID, transport } : { choiceID, transport, service },
      );
      // A session that ended during the ticket request opens no WebSocket.
      attempt.lifetime.signal.throwIfAborted();
      const url = new URL("api/voicegateway/v3/voice/session/browser", snapshot.url);
      url.protocol = url.protocol === "https:" ? "wss:" : "ws:";
      return new WebSocket(url, ["gomode.session.v3", `gomode.ticket.${response.ticket}`]);
    };
    const channel: ControlChannel = new ControlChannel(dial, {
      open: () => {
        if (!this._ownsChannel(attempt, channel)) return;
        this._setStatus("waiting", "Waiting for server…");
        sendSetup();
      },
      message: (text) => {
        if (attempt === this._ending) {
          this._handleLastMessage(text, attempt);
          return;
        }
        void this._handleMessage(text, attempt, channel).catch((error: unknown) => {
          if (this._ownsChannel(attempt, channel))
            this._setError(error instanceof Error ? error.message : "Voice message failed");
        });
      },
      resuming: () => {
        if (this._ownsChannel(attempt, channel)) this._setStatus("reconnecting", "Network connection lost; resuming…");
      },
      resumed: () => {
        if (!this._ownsChannel(attempt, channel) || !this.state.connected) return;
        this._update((s) => {
          s.connectStatus = null;
          s.connectPhase = null;
        });
      },
      ended: (end, code) => {
        if (attempt === this._ending) {
          this._ending = null;
          attempt.dispose();
          return;
        }
        if (!this._ownsChannel(attempt, channel)) return;
        if (end === "closed") this.disconnect();
        // A policy or protocol rejection (1008, 1002) is terminal; network and server failures retry.
        else if (RETRYABLE_CLOSE_CODES.includes(code) && (this.state.connected || this._reconnectAttempts > 0))
          this._scheduleReconnect(attempt, "Network connection lost", 1000);
        else this._setError(code === 1006 ? "Voice gateway unreachable." : `Voice connection closed (${code})`);
      },
    });
    attempt.channel = channel;
    return channel;
  }

  /**
   * Builds the peer connection that a peer.plan describes and offers it once ICE gathering
   * completes. A later plan replaces the peer connection.
   */
  private async _applyPeerPlan(attempt: VoiceConnection, channel: ControlChannel, plan: PeerPlan): Promise<void> {
    if (!PEER_REMOTES.includes(plan.remote)) throw new Error(`Unsupported voice media plan: ${String(plan.remote)}`);
    const provider = plan.remote === PeerRemoteProvider;
    attempt.stopPlaybackReports();
    attempt.outputMuted = false;
    attempt.pc?.close();
    attempt.relayChannels.clear();
    attempt.speaker?.pause();
    if (attempt.speaker !== null) attempt.speaker.srcObject = null;
    attempt.speaker = null;
    // The servers' TURN credentials are secret: they go to the peer connection only. A relay-only
    // peer bundles audio and data on one transport: otherwise each allocates its own relay, and
    // the offer may leave before the second one is allocated.
    const pc = new RTCPeerConnection({
      iceServers: plan.iceServers ?? [],
      ...(plan.relayOnly === true ? { iceTransportPolicy: "relay", bundlePolicy: "max-bundle" } : {}),
    });
    attempt.pc = pc;
    attempt.planID = plan.id;
    attempt.offerSDP = "";
    attempt.answerSDP = "";
    const outgoing = attempt.outgoing;
    if (outgoing !== null) {
      for (const track of outgoing.stream.getAudioTracks()) pc.addTrack(track, outgoing.stream);
    } else {
      pc.addTransceiver("audio", { direction: "recvonly" });
    }
    // The remote end owns the channels the plan does not relay; the client only negotiates them.
    const relayed = new Set((plan.dataChannels ?? []).filter((spec) => spec.relay === true).map((spec) => spec.label));
    for (const channelSpec of plan.dataChannels ?? []) {
      // A negotiated channel opens with the connection, without a message from the remote end.
      const dc = pc.createDataChannel(channelSpec.label, {
        negotiated: channelSpec.negotiatedID !== undefined,
        id: channelSpec.negotiatedID,
        ordered: channelSpec.unordered !== true,
        maxRetransmits: channelSpec.maxRetransmits,
      });
      if (!relayed.has(dc.label)) continue;
      this._relayFrom(attempt, channel, pc, dc);
      dc.onopen = () => {
        if (!this._ownsChannel(attempt, channel) || attempt.pc !== pc) return;
        attempt.relayChannels.set(dc.label, dc);
        const held = attempt.heldPeerData;
        attempt.heldPeerData = held.filter((msg) => msg.label !== dc.label);
        for (const msg of held) if (msg.label === dc.label) dc.send(msg.data);
      };
    }
    // The remote end may open its own channel with a relayed label, as Gemini does for its events.
    pc.ondatachannel = (evt) => {
      if (relayed.has(evt.channel.label)) this._relayFrom(attempt, channel, pc, evt.channel);
    };
    const inputInstalled = attempt.inputInstalled;
    attempt.inputInstalled = null;
    if (inputInstalled !== null) {
      inputInstalled();
      // Enumeration during capture defers to it; recover a device lost before installation.
      void this.enumerateDevices();
    }
    pc.ontrack = (evt) => {
      if (!this._ownsConnection(attempt) || attempt.pc !== pc || this.state.speechOutput !== "gateway") return;
      const audio = new Audio();
      attempt.speaker = audio;
      audio.srcObject = evt.streams[0] ?? new MediaStream([evt.track]);
      audio.muted = attempt.outputMuted;
      this._audioRoutes.speakerAttached();
      void this.resumeAudio();
    };
    pc.oniceconnectionstatechange = () => {
      if (!this._ownsConnection(attempt) || attempt.pc !== pc) return;
      const state = pc.iceConnectionState;
      if (state === "connected" || state === "completed") {
        if (attempt.peerRecoveryTimer !== null) clearTimeout(attempt.peerRecoveryTimer);
        attempt.peerRecoveryTimer = null;
        if (attempt.reconnectTimer !== null) clearTimeout(attempt.reconnectTimer);
        attempt.reconnectTimer = null;
      } else if (state === "failed" || state === "disconnected") {
        if (!this.state.connected) {
          // Before session.ready no conversation is at stake, and the setup timer would end the
          // session first: start over at once. A failed peer never recovers, so the reconnect owns
          // the attempt and its backoff may outlast the setup timer.
          if (state === "failed") attempt.clearSetupTimer();
          this._scheduleReconnect(attempt, `WebRTC ICE ${state}`, state === "failed" ? 0 : ICE_DISCONNECTED_GRACE_MS);
        } else if (attempt.peerRecoveryTimer === null) {
          // The gateway sends a new plan when its end of the peer fails; without one, start over. The
          // gateway does not see a provider remote's connection and sends no plan when it fails, so only
          // a disconnected peer gets time to recover.
          const wait = !provider ? PEER_RECOVERY_MS : state === "failed" ? 0 : ICE_DISCONNECTED_GRACE_MS;
          attempt.peerRecoveryTimer = setTimeout(() => {
            attempt.peerRecoveryTimer = null;
            if (this._ownsConnection(attempt) && attempt.pc === pc)
              this._scheduleReconnect(attempt, `WebRTC ICE ${pc.iceConnectionState}`, 0);
          }, wait);
        }
      }
    };
    const offerSDP = await completeLocalOffer(pc, await pc.createOffer());
    if (!this._ownsChannel(attempt, channel) || attempt.pc !== pc) return;
    attempt.offerSDP = offerSDP;
    const offer: PeerOffer = { kind: MessageKindPeerOffer, planID: plan.id, sdp: offerSDP };
    this._sendOn(channel, JSON.stringify(offer), VOICE_MESSAGE_DELIVERY_ERROR);
    if (provider) this._reportPlayback(attempt, channel, pc, plan.id);
  }

  /** Sends each message dc receives to the gateway as peer.data while pc stays the current peer. */
  private _relayFrom(
    attempt: VoiceConnection,
    channel: ControlChannel,
    pc: RTCPeerConnection,
    dc: RTCDataChannel,
  ): void {
    dc.binaryType = "arraybuffer";
    dc.onmessage = (evt: MessageEvent<string | ArrayBuffer>) => {
      const ending = attempt === this._ending;
      if ((!ending && !this._ownsChannel(attempt, channel)) || attempt.pc !== pc) return;
      const msg: PeerData =
        typeof evt.data === "string"
          ? { kind: MessageKindPeerData, label: dc.label, data: evt.data }
          : { kind: MessageKindPeerData, label: dc.label, data: base64(new Uint8Array(evt.data)), binary: true };
      if (ending) channel.send(JSON.stringify(msg));
      else this._sendOn(channel, JSON.stringify(msg), VOICE_MESSAGE_DELIVERY_ERROR);
    };
  }

  /** Writes the gateway's peer.data on its relayed channel, or holds it until that channel opens. */
  private _writePeerData(attempt: VoiceConnection, msg: PeerData): void {
    const dc = attempt.relayChannels.get(msg.label);
    if (dc !== undefined && dc.readyState === "open") dc.send(msg.data);
    else attempt.heldPeerData.push(msg);
  }

  /**
   * Sends peer.playback every PLAYBACK_REPORT_MS while pc stays the current peer: the gateway does
   * not see the provider's audio and derives speech events from these reports.
   */
  private _reportPlayback(
    attempt: VoiceConnection,
    channel: ControlChannel,
    pc: RTCPeerConnection,
    planID: string,
  ): void {
    let pending = false;
    attempt.playbackTimer = setInterval(() => {
      // A slow getStats() skips ticks rather than stacking reports.
      if (pending) return;
      pending = true;
      void this._sendPlayback(attempt, channel, pc, planID).finally(() => {
        pending = false;
      });
    }, PLAYBACK_REPORT_MS);
  }

  private async _sendPlayback(
    attempt: VoiceConnection,
    channel: ControlChannel,
    pc: RTCPeerConnection,
    planID: string,
  ): Promise<void> {
    const receiver = pc.getReceivers().find((candidate) => candidate.track.kind === "audio");
    if (receiver === undefined) return;
    let stats: RTCStatsReport;
    try {
      stats = await receiver.getStats();
    } catch (error) {
      // Closing the peer connection rejects a pending getStats().
      if (this._ownsChannel(attempt, channel) && attempt.pc === pc)
        console.warn("Could not read playback stats", error);
      return;
    }
    if (!this._ownsChannel(attempt, channel) || attempt.pc !== pc) return;
    let inbound: RTCInboundRtpStreamStats | null = null;
    stats.forEach((entry: RTCStats) => {
      const candidate = entry as RTCInboundRtpStreamStats;
      if (candidate.type === "inbound-rtp" && candidate.kind === "audio") inbound = candidate;
    });
    if (inbound === null) return;
    const counters: RTCInboundRtpStreamStats = inbound;
    const speaker = attempt.speaker;
    const report: PeerPlayback = {
      kind: MessageKindPeerPlayback,
      planID,
      jitterBufferEmittedCount: counters.jitterBufferEmittedCount ?? 0,
      removedSamplesForAcceleration: counters.removedSamplesForAcceleration ?? 0,
      insertedSamplesForDeceleration: counters.insertedSamplesForDeceleration ?? 0,
      concealedSamples: counters.concealedSamples ?? 0,
      totalSamplesReceived: counters.totalSamplesReceived ?? 0,
      totalAudioEnergy: counters.totalAudioEnergy ?? 0,
      totalSamplesDuration: counters.totalSamplesDuration ?? 0,
      audible: speaker !== null && !speaker.muted && !speaker.paused,
    };
    channel.sendUnsequenced(JSON.stringify(report));
  }

  /** Mutes or unmutes the current plan's remote audio, as peer.output asks. */
  private _applyPeerOutput(attempt: VoiceConnection, output: PeerOutput): void {
    if (output.planID !== attempt.planID) return;
    attempt.outputMuted = output.muted;
    if (attempt.speaker !== null) attempt.speaker.muted = output.muted;
  }

  private async _acceptPeerAnswer(attempt: VoiceConnection, answer: PeerAnswer): Promise<void> {
    const pc = attempt.pc;
    // An answer to a replaced plan has no peer connection left.
    if (pc === null || answer.planID !== attempt.planID) return;
    attempt.answerSDP = answer.sdp;
    await pc.setRemoteDescription({ type: "answer", sdp: answer.sdp });
  }

  private _createBrowserSpeech(attempt: VoiceConnection, channel: ControlChannel): void {
    // With speech off, browser speech exists only to recognize.
    if (this.state.speechInput !== "client" && (this.state.speechOutput !== "client" || this.state.speechOff)) return;
    const speech = new BrowserSpeech(this.state.languageTag, this.state.browserVoiceURI, this.state.browserSpeechRate, {
      nextSpeech: () => attempt.speechBuffer.next(),
      listening: (value) => {
        if (this._ownsChannel(attempt, channel))
          this._update((s) => {
            s.listening = value;
          });
        if (!value)
          queueMicrotask(() => {
            if (!this._ownsChannel(attempt, channel) || this.state.listening) return;
            this._browserUserSpeechActive = false;
            this._flushPendingNotifications(true);
          });
      },
      speaking: (value) => {
        if (!this._ownsChannel(attempt, channel)) return;
        this._update((s) => {
          s.speaking = value;
        });
        if (microphoneMuted(this.state)) speech.stopListening();
        else this._startBrowserListening();
        if (!value) this._drainBrowserTurn();
      },
      interim: (text) => {
        if (!this._ownsChannel(attempt, channel)) return;
        if (text !== "") this._browserUserSpeechActive = true;
        if (attempt.ignoreNextRecognizedUtterance) return;
        if (text !== "" && this._speakerActive) this._interruptBrowserTurn();
        this._browserUserText(text, false);
      },
      final: (text) => {
        if (!this._ownsChannel(attempt, channel)) return;
        this._browserUserSpeechActive = false;
        if (attempt.ignoreNextRecognizedUtterance) {
          attempt.ignoreNextRecognizedUtterance = false;
          this._flushPendingNotifications(true);
          this._startBrowserListening();
          return;
        }
        this._flushPendingNotifications(false);
        this._browserTurnIdle = false;
        this._speakerActive = true;
        this._browserUserText(text, true);
        this._send(JSON.stringify(gatewayUserMessage(text)));
      },
      error: (message, permissionDenied) => {
        if (!this._ownsChannel(attempt, channel)) return;
        if (permissionDenied) this._microphoneDenied();
        else this._setError(message);
      },
    });
    attempt.speech = speech;
  }

  private _browserUserText(text: string, final: boolean): void {
    this._update((s) => {
      // Tool diagnostics can arrive while recognition is still revising a draft.
      const draft = s.transcript.findIndex((entry) => entry.speaker === "user" && !entry.final);
      if (text === "") {
        if (draft !== -1) s.transcript = s.transcript.filter((_, index) => index !== draft);
        return;
      }
      const entry: TranscriptEntry = { kind: "transcript", speaker: "user", text, final };
      s.transcript =
        draft === -1
          ? [...s.transcript, entry]
          : s.transcript.map((current, index) => (index === draft ? entry : current));
    });
  }

  private _interruptBrowserTurn(): void {
    if (this._browserCancellation !== "none") return;
    this._browserCancellation = "pending";
    this._browserTurnIdle = true;
    this._speakerActive = false;
    this._connection?.speechBuffer.clear();
    this._connection?.speech?.stopSpeaking();
    const speaker = this._connection?.speaker;
    if (speaker) speaker.muted = true;
    this._update((s) => {
      s.speaking = false;
      s.activeTool = null;
      s.turnState = TurnStateIdle;
      s.transcript = s.transcript.map((entry) => ({ ...entry, final: true }));
    });
    this._send(JSON.stringify({ kind: MessageKindTurnCancel }));
  }

  private _startBrowserListening(): void {
    if (
      this.state.speechInput === "client" &&
      this.state.connected &&
      !microphoneMuted(this.state) &&
      (this.state.speaking || this._browserTurnIdle)
    ) {
      this._thinkingEarcon.setThinking(false);
      this._connection?.speech?.listen();
    }
  }

  private _finishBrowserTurn(): void {
    // Generation owns transcript boundaries, independently of queued playback.
    this._update((s) => {
      s.transcript = s.transcript.map((entry) => ({ ...entry, final: true }));
    });
    this._browserTurnIdle = true;
    if (!this.state.speechOff) {
      this._connection?.speechBuffer.finish();
      this._connection?.speech?.speak();
    }
    this._drainBrowserTurn();
  }

  private _drainBrowserTurn(): void {
    if (!this.state.connected || !this._browserTurnIdle || this.state.speaking) return;
    this._speakerActive = false;
    this._update((s) => {
      if (s.microphoneMode === "muteOnce") s.microphoneMode = "listening";
    });
    this._flushPendingNotifications(true);
    this._startBrowserListening();
  }

  disconnect(): void {
    batch(() => {
      this._sessionGateway?.preparation?.retireSession(this.conversationID);
      this._leaveVoiceMode();
      this._reconnectEnabled = false;
      this._closeConnection();
      // Preserve transcript for review; mark all entries final.
      this._update((s) => {
        s.connected = false;
        s.listening = false;
        s.speaking = false;
        s.microphoneMode = "listening";
        s.connectStatus = null;
        s.connectPhase = null;
        s.activeTool = null;
        s.turnState = TurnStateIdle;
        s.micLevel = 0;
        s.transcript = s.transcript.map((e) => ({ ...e, final: true }));
        s.transcriptDraft = null;
      });
      this._releaseSessionIssues();
    });
  }

  /** Routes and gateway warnings belong to the session that ends. */
  private _releaseSessionIssues(): void {
    this.issues.resolve("audioDevices", "audioInput", "audioOutput", "gateway");
  }

  setMicrophoneMode(mode: MicrophoneMode): void {
    this._update((s) => {
      s.microphoneMode = mode;
    });
    const speech = this._connection?.speech;
    if (speech) {
      if (microphoneMuted(this.state)) speech.stopListening();
      else this._startBrowserListening();
    }
  }

  /**
   * Record the latest text of changed service resources, by URI. The session sends what the gateway session does
   * not already have once the model can take it, so a resource that changes twice during a turn arrives once.
   */
  setServiceContext(changes: ReadonlyMap<string, string>): void {
    for (const [uri, text] of changes) this._pendingServiceContext.set(uri, text);
    this._flushPendingNotifications(true);
  }

  /** Send an actionable service alert; the model responds to it once its turn ends. */
  announce(text: string): void {
    if (this._pendingAlerts.length >= 64) {
      this._setError("Too many pending service alerts. Reconnect voice.");
      return;
    }
    this._pendingAlerts.push(text);
    this._flushPendingNotifications(true);
  }

  /**
   * Whether context updates wait. Before session.ready the gateway admits only a few messages, and
   * the ready handler flushes what waited.
   */
  private _contextUpdateBlocked(): boolean {
    return (
      !this.state.connected ||
      this._connection?.recovering === true ||
      (this._connection !== null && this._connection.channel === null) ||
      this._browserUserSpeechActive ||
      this._speakerActive ||
      this.state.turnState !== TurnStateIdle ||
      this.state.activeTool !== null
    );
  }

  private _sendContextUpdate(text: string, generate: boolean): void {
    if (generate) {
      this._speakerActive = true;
      if (this.state.speechInput === "client" || this.state.speechOutput === "client") this._browserTurnIdle = false;
    }
    this._send(JSON.stringify(gatewayContextUpdate(text, generate)));
  }

  private _flushPendingNotifications(allowResponse: boolean): void {
    if (this._contextUpdateBlocked()) return;
    const changed = [...this._pendingServiceContext].filter(
      ([uri, text]) => this._deliveredServiceContext.get(uri) !== text,
    );
    this._pendingServiceContext.clear();
    for (const [uri, text] of changed) this._deliveredServiceContext.set(uri, text);
    const context = modelContextText(changed.map(([, text]) => text)) || null;
    if (this._pendingAlerts.length === 0 && context === null) return;
    // Alerts past the limit wait for the next flush, once this update's turn ends. The first
    // alert always goes so each flush makes progress.
    const parts = context === null ? [] : [context];
    let length = context?.length ?? 0;
    let taken = 0;
    for (const alert of this._pendingAlerts) {
      const next = alert.length + (parts.length === 0 ? 0 : 2);
      if (taken > 0 && length + next > MODEL_CONTEXT_LIMIT) break;
      parts.push(alert);
      length += next;
      taken++;
    }
    this._pendingAlerts = this._pendingAlerts.slice(taken);
    this._sendContextUpdate(parts.join("\n\n"), allowResponse && taken > 0);
  }

  clearTranscript(): void {
    this._clearTranscript();
  }

  // -----------------------------------------------------------------------
  // Private helpers
  // -----------------------------------------------------------------------

  /** Send a message on the control WebSocket. */
  private _send(msg: string): void {
    const channel = this._connection?.channel ?? null;
    if (channel !== null) this._sendOn(channel, msg, VOICE_MESSAGE_DELIVERY_ERROR);
  }

  private _sendOn(channel: ControlChannel, msg: string, failureMessage: string): void {
    if (channel !== this._connection?.channel) return;
    if (!channel.send(msg)) this._setError(failureMessage);
  }

  /** Install the successor before closing resources or publishing cleanup state. */
  private _replaceConnection(next: VoiceConnection | null, keepMeterContext: boolean): void {
    batch(() => {
      this._audioAccess.abort();
      this._audioAccess = new AbortController();
      const previous = this._connection;
      this._connection = next;
      this._audioRoutes.reset();
      if (next !== null) {
        // The last usage of an ended conversation must not reach the next one.
        this._ending?.dispose();
        this._ending = null;
        previous?.dispose();
      } else if (previous?.end() === true) this._ending = previous;
      if (this._connection !== next) return;
      if (next !== null) {
        next.stopObservingNetwork = observeNetworkChanges(() => {
          // A ready session moves to a new control WebSocket and keeps its conversation; the gateway
          // replans media that the change broke.
          if (next.channel?.reconnect() === true) return;
          this._scheduleReconnect(next, navigator.onLine ? "Network changed" : "Waiting for network", 0);
        });
      }
      this._thinkingEarcon.setThinking(false);
      this._browserTurnIdle = false;
      this._browserUserSpeechActive = false;
      this._browserCancellation = "none";
      this._microphoneInput.setSpeaking(false);
      if (!keepMeterContext) this._microphoneInput.close();
      this._microphoneMeter.stop(keepMeterContext);
      this._speakerActive = false;
      if (next === null) {
        this._pendingAlerts = [];
        this._pendingServiceContext.clear();
      }
      this.issues.resolve("playback");
    });
  }

  private _setStatus(phase: Exclude<VoiceState["connectPhase"], null>, status: string): void {
    this._update((s) => {
      s.connectStatus = status;
      s.connectPhase = phase;
    });
  }

  private _scheduleReconnect(connection: VoiceConnection, reason: string, delay: number): void {
    if (connection !== this._connection) return;
    if (!this._reconnectEnabled) return;
    const now = Date.now();
    if (this._readyAt !== null && now - this._readyAt >= RECOVERY_STABLE_MS) {
      this._reconnectAttempts = 0;
      this._recoveryStartedAt = null;
    }
    this._readyAt = null;
    this._recoveryStartedAt ??= now;
    if (now - this._recoveryStartedAt >= RECOVERY_WINDOW_MS) {
      this._setError(`Voice connection lost; stopped reconnecting after ${RECOVERY_WINDOW_MS / 60_000} minutes`);
      return;
    }
    if (this._reconnectAttempts > 0)
      delay = Math.max(
        delay,
        Math.min(RECOVERY_BASE_MS * RECOVERY_FACTOR ** (this._reconnectAttempts - 1), RECOVERY_MAX_DELAY_MS),
      );
    if (connection.reconnectTimer !== null) {
      if (delay !== 0) return;
      clearTimeout(connection.reconnectTimer);
    }
    if (delay === 0 || connection.pc === null) this._pauseForRecovery(connection);
    if (connection !== this._connection) return;
    this._setStatus("reconnecting", `${reason}; reconnecting…`);
    if (connection !== this._connection) return;
    connection.reconnectTimer = setTimeout(() => {
      if (connection !== this._connection) return;
      connection.reconnectTimer = null;
      if (!this._reconnectEnabled) return;
      this._pauseForRecovery(connection);
      if (connection !== this._connection) return;
      if (!navigator.onLine) {
        this._reconnectAttempts = 0;
        this._recoveryStartedAt = null;
        this._setStatus("reconnecting", "Waiting for network…");
        return;
      }
      this._reconnectAttempts++;
      this._speakerActive = false;
      this._update((s) => {
        s.speaking = false;
        s.activeTool = null;
        s.turnState = TurnStateIdle;
        s.transcriptDraft = null;
      });
      if (connection !== this._connection) return;
      this._recoveryContext = buildRecoveryContext(this.state.transcript);
      void this._connect(true);
    }, delay);
  }

  private _pauseForRecovery(connection: VoiceConnection): void {
    connection.recovering = true;
    connection.lifetime.abort();
    this._audioRoutes.reset();
    connection.clearSetupTimer();
    connection.speech?.stopListening();
    connection.speech?.stopSpeaking();
    connection.speaker?.pause();
    connection.microphone?.getAudioTracks().forEach((track) => {
      track.enabled = false;
    });
    connection.outgoing?.stream.getAudioTracks().forEach((track) => {
      track.enabled = false;
    });
    this._update((s) => {
      s.connected = false;
      s.listening = false;
      s.speaking = false;
      s.activeTool = null;
      s.turnState = TurnStateIdle;
      s.transcriptDraft = null;
    });
  }

  // Media that did not connect reports the peer connection's state and the candidates each side
  // offered.
  private _setConnectionTimeoutError(attempt: VoiceConnection): void {
    const pc = attempt.pc;
    if (pc === null) {
      this._setError("Connection timed out — server did not respond");
      return;
    }
    console.warn("Voice media did not connect", {
      iceConnectionState: pc.iceConnectionState,
      iceGatheringState: pc.iceGatheringState,
      connectionState: pc.connectionState,
      signalingState: pc.signalingState,
      clientOfferCandidates: summarizeSDPCandidates(attempt.offerSDP),
      gatewayAnswerCandidates: summarizeSDPCandidates(attempt.answerSDP),
    });
    this._setError(
      attempt.answerSDP === ""
        ? "Connection timed out — server did not answer the media offer"
        : `Connection timed out — media did not connect (ICE ${pc.iceConnectionState}; gateway candidates: ${summarizeSDPCandidates(attempt.answerSDP)})`,
    );
  }

  /** Report the setup's choice failure, null when it resolves; stage names the speech field that owns it. */
  private _reportChoices(message: string | null, stage: SpeechStage | null): void {
    const key = stage === null ? "choices" : (`choices.${stage}` as const);
    batch(() => {
      this.issues.resolve(...CHOICES_ISSUE_KEYS.filter((other) => message === null || other !== key));
      if (message !== null) this.issues.raise(key, message, null);
    });
  }

  private _reportVoiceName(message: string | null): void {
    if (message === null) this.issues.resolve("voiceName");
    else this.issues.raise("voiceName", message, null);
  }

  private _setError(message: string): void {
    this._failSession("connection", message);
  }

  /** End the session, reporting why under key; a settings field reports its own failure. */
  private _failSession(key: VoiceIssueKey, message: string): void {
    batch(() => {
      this._sessionGateway?.preparation?.retireSession(this.conversationID);
      this._reconnectEnabled = false;
      this._releaseSessionIssues();
      this.issues.raise(key, message, null);
      this._leaveVoiceMode();
      this._closeConnection();
      this._update((s) => {
        s.connectStatus = null;
        s.connectPhase = null;
        s.connected = false;
        s.listening = false;
        s.speaking = false;
        s.turnState = TurnStateIdle;
        s.activeTool = null;
      });
    });
  }

  private _leaveVoiceMode(): void {
    this._modeChime.ending();
    if (this._callMetadata !== null) {
      if (navigator.mediaSession.metadata === this._callMetadata) {
        navigator.mediaSession.metadata = null;
        navigator.mediaSession.playbackState = "none";
      }
      this._callMetadata = null;
    }
    if (!this.state.conversationActive) return;
    this._update((s) => {
      s.conversationActive = false;
    });
  }

  // Speech off plays nothing, and iOS recognition can stall after UI audio, so browser speech skips chimes there.
  private _chimesAudible(): boolean {
    return !this.state.speechOff && (this.state.speechOutput !== "client" || !browserSpeechAvoidsChimes());
  }

  // Ends the connection. The gateway session may outlive it shortly; see _ending.
  private _closeConnection(): void {
    this._replaceConnection(null, false);
    this._modeChime.ended();
  }

  private async _publishCallMetadata(attempt: VoiceConnection): Promise<void> {
    if (!("mediaSession" in navigator) || typeof MediaMetadata === "undefined") return;
    try {
      // The caller is the host service, even when it uses an external voice gateway.
      const settings = await createGoModeClient().getSettings();
      if (!this._ownsConnection(attempt) || !this.state.conversationActive) return;
      if (typeof settings.service !== "string" || settings.service.trim() === "") {
        throw new Error("Go Mode service name is missing");
      }
      this._callMetadata = new MediaMetadata({ title: settings.service });
      navigator.mediaSession.metadata = this._callMetadata;
      navigator.mediaSession.playbackState = "playing";
    } catch (error) {
      console.warn("Could not publish voice caller name", error);
    }
  }

  private _clearTranscript(): void {
    this._update((s) => {
      s.transcript = [];
      s.toolHistory = [];
      s.transcriptDraft = null;
    });
  }

  private _update(fn: (s: VoiceState) => void): void {
    const wasActive = untrack(() => this._microphoneActive());
    this.setState(produce(fn));
    untrack(() => {
      const active = this._microphoneActive();
      this._microphoneInput.setSpeaking(this.state.speaking);
      if (active !== wasActive) {
        this._connection?.microphone?.getAudioTracks().forEach((track) => {
          track.enabled = active;
        });
        this._connection?.outgoing?.stream.getAudioTracks().forEach((track) => {
          track.enabled = active;
        });
      }
      if (!active && this.state.micLevel !== 0)
        this.setState(
          produce((s) => {
            s.micLevel = 0;
          }),
        );
      const state = this.state;
      this._thinkingEarcon.setThinking(
        state.speechOutput === "client" &&
          !state.speechOff &&
          !browserSpeechAvoidsChimes() &&
          (this._connection?.speech ?? null) !== null &&
          state.connected &&
          state.turnState === TurnStateThinking &&
          !state.listening &&
          !state.speaking &&
          !microphoneMuted(state),
      );
      if (!this._browserListeningStalled()) {
        if (this._listeningWatchdog !== null) clearTimeout(this._listeningWatchdog);
        this._listeningWatchdog = null;
      } else
        this._listeningWatchdog ??= setTimeout(() => {
          this._listeningWatchdog = null;
          if (this._browserListeningStalled())
            this._setError("Browser speech stopped listening. Retry or use gateway recognition.");
        }, BROWSER_LISTENING_STALL_MS);
    });
  }

  /**
   * Whether an unmuted, idle browser-speech session is neither listening nor
   * speaking. Recognition restarts and gateway turn starts take well under
   * BROWSER_LISTENING_STALL_MS; text sessions run on the local stack, which
   * reports thinking as soon as a turn starts. Lasting, it means no code path
   * will start recognition, which would otherwise leave the call silent.
   */
  private _browserListeningStalled(): boolean {
    const state = this.state;
    return (
      this.transport === "text" &&
      state.connected &&
      this._connection?.recovering !== true &&
      !microphoneMuted(state) &&
      state.turnState === TurnStateIdle &&
      state.activeTool === null &&
      !state.listening &&
      !state.speaking
    );
  }

  // -----------------------------------------------------------------------
  // Gateway setup message
  // -----------------------------------------------------------------------

  private _sendSetup(
    tools: McpToolDescriptor[],
    systemInstruction: string,
    serviceContext: ReadonlyMap<string, string>,
  ): void {
    this._deliveredServiceContext = new Map(serviceContext);
    const setup = gatewaySessionSetup(
      voiceToolDeclarations(tools, this._frontendTools?.declarations ?? []),
      systemInstruction,
      modelContextText(serviceContext.values()),
      this.state.languageTag,
      this._sessionVoiceName ?? "",
      this.state.showReasoning,
      this.conversationID,
    );
    setup.speech = this.speech;
    if (this._sessionComposable && this.state.speechInput === "gateway" && this._sessionSpeechModelIDs.input !== null)
      setup.recognitionModelID = this._sessionSpeechModelIDs.input;
    if (this._sessionComposable && this.state.speechOutput === "gateway" && this._sessionSpeechModelIDs.output !== null)
      setup.synthesisModelID = this._sessionSpeechModelIDs.output;
    this._send(JSON.stringify(setup));
  }

  // -----------------------------------------------------------------------
  // Message handling
  // -----------------------------------------------------------------------

  private _ownsConnection(attempt: VoiceConnection): boolean {
    return attempt === this._connection && !attempt.recovering;
  }

  private _ownsChannel(attempt: VoiceConnection, channel: ControlChannel): boolean {
    return this._ownsConnection(attempt) && channel === attempt.channel;
  }

  private _applyUsage(report: SessionUsage): void {
    this._update((s) => {
      s.usage = mergeVoiceUsage(s.usage, report);
      if (report.responseID && report.responseUsage) {
        s.transcript = s.transcript.map((entry) =>
          entry.speaker === "assistant" && entry.kind === "transcript" && entry.responseID === report.responseID
            ? { ...entry, responseUsage: report.responseUsage }
            : entry,
        );
      }
    });
  }

  /** Handles a message of an ended session: its final usage, which may need the relayed channels. */
  private _handleLastMessage(text: string, attempt: VoiceConnection): void {
    let env: MessageEnvelope;
    try {
      env = JSON.parse(text) as MessageEnvelope;
    } catch {
      return;
    }
    if (env.kind === MessageKindSessionUsage) this._applyUsage(JSON.parse(text) as SessionUsage);
    else if (env.kind === MessageKindPeerData) this._writePeerData(attempt, JSON.parse(text) as PeerData);
  }

  private async _handleMessage(text: string, attempt: VoiceConnection, channel: ControlChannel): Promise<void> {
    if (!this._ownsChannel(attempt, channel)) return;
    let env: MessageEnvelope;
    try {
      env = JSON.parse(text) as MessageEnvelope;
    } catch {
      return;
    }
    if (env.kind === MessageKindPeerPlan) {
      if (this.transport !== "webrtc") throw new Error("The voice gateway sent a media plan to a text session");
      await this._applyPeerPlan(attempt, channel, JSON.parse(text) as PeerPlan);
      return;
    }
    if (env.kind === MessageKindPeerAnswer) {
      await this._acceptPeerAnswer(attempt, JSON.parse(text) as PeerAnswer);
      return;
    }
    if (env.kind === MessageKindPeerOutput) {
      this._applyPeerOutput(attempt, JSON.parse(text) as PeerOutput);
      return;
    }
    if (env.kind === MessageKindPeerData) {
      this._writePeerData(attempt, JSON.parse(text) as PeerData);
      return;
    }
    if (env.kind === MessageKindSessionUsage) {
      this._applyUsage(JSON.parse(text) as SessionUsage);
      return;
    }

    if (env.kind === MessageKindToolCancel) {
      // The gateway drops any result for the call, so the aborted call sends none.
      attempt.toolCalls.get((JSON.parse(text) as ToolCancel).id)?.abort();
      return;
    }

    if (this.state.speechInput === "client" && this._browserCancellation !== "none") {
      if (env.kind === MessageKindInterrupted) {
        this._browserCancellation = "acknowledged";
        this._drainBrowserTurn();
        return;
      }
      if (
        env.kind === MessageKindTurnStatus &&
        this._browserCancellation === "acknowledged" &&
        !this._browserTurnIdle &&
        (JSON.parse(text) as TurnStatus).state === TurnStateThinking
      )
        this._browserCancellation = "none";
      else if (
        env.kind === MessageKindAssistantTextDelta ||
        env.kind === MessageKindReasoningDelta ||
        env.kind === MessageKindTranscriptDelta ||
        env.kind === MessageKindTurnStatus ||
        env.kind === MessageKindSpeechStarted ||
        env.kind === MessageKindSpeechEnded
      )
        return;
      // Dispatched tool calls belong to the session and still need a result.
    }

    if (env.kind === MessageKindSessionStatus && !this.state.connected) {
      const msg = JSON.parse(text) as SessionStatus;
      if (typeof msg.message !== "string") return;
      this._update((s) => {
        s.connectStatus = msg.message;
      });
      attempt.setSetupTimer(() => {
        if (this._ownsChannel(attempt, channel) && !this.state.connected) this._setError("Voice connection timed out.");
      });
      return;
    }

    if (env.kind === MessageKindSessionReady) {
      attempt.clearSetupTimer();
      this._readyAt = Date.now();
      this._update((s) => {
        s.connectStatus = null;
        s.connectPhase = null;
        s.connected = true;
      });
      this.issues.resolve("connection", "gateway");
      if (!this.state.conversationActive) {
        this._update((s) => {
          s.conversationActive = true;
        });
      }
      this._modeChime.connected();
      if (this._callMetadata === null) void this._publishCallMetadata(attempt);
      if (this._recoveryContext !== "") {
        this._send(JSON.stringify(gatewayContextUpdate(this._recoveryContext)));
        this._recoveryContext = "";
      }
      this._flushPendingNotifications(true);
      // The gateway reports idle only when a turn ends, so browser recognition
      // starts here unless the flush asked the model to respond.
      if (this.state.speechInput === "client" && !this._speakerActive) {
        this._browserTurnIdle = true;
        this._drainBrowserTurn();
      }
      // Audio capture is handled via WebRTC RTP tracks; no separate audio setup needed.
      return;
    }

    if (env.kind === MessageKindTranscriptDraft) {
      const draft = JSON.parse(text) as TranscriptDraft;
      if (
        this.state.speechInput !== "gateway" ||
        typeof draft.id !== "string" ||
        !draft.id ||
        typeof draft.text !== "string" ||
        draft.text.length > 65536
      )
        return;
      this._update((s) => {
        if (draft.text) s.transcriptDraft = { id: draft.id, text: draft.text };
        else if (s.transcriptDraft?.id === draft.id) s.transcriptDraft = null;
      });
      return;
    }

    if (env.kind === MessageKindTranscriptDelta) {
      const delta = JSON.parse(text) as TranscriptDelta;
      // Browser recognition already owns the user's interim and final text.
      if (this.state.speechInput !== "client" || delta.speaker !== "user") this._handleTranscriptDelta(delta);
      return;
    }

    if (env.kind === MessageKindAssistantTextDelta && this.state.speechOutput === "client") {
      const delta = JSON.parse(text) as AssistantTextDelta;
      this._browserTurnIdle = false;
      this._speakerActive = true;
      this._update((s) => {
        s.transcript = appendChunk(s.transcript, "assistant", delta.text, "transcript", delta.responseID, s.usage);
      });
      if (!this.state.speechOff) {
        attempt.speechBuffer.append(delta.text);
        attempt.speech?.speak();
      }
      return;
    }

    if (env.kind === MessageKindReasoningDelta) {
      // Reasoning is display-only: it is never spoken or replayed as context.
      if (!this.state.showReasoning) return;
      const delta = JSON.parse(text) as ReasoningDelta;
      if (!delta.text) return;
      this._update((s) => {
        s.transcript = appendChunk(s.transcript, "assistant", delta.text, "reasoning", delta.responseID, s.usage);
      });
      return;
    }

    if (env.kind === MessageKindSpeechStarted) {
      this._speakerActive = true;
      this._update((s) => {
        s.speaking = true;
      });
      if (microphoneMuted(this.state)) attempt.speech?.stopListening();
      else this._startBrowserListening();
      return;
    }

    if (env.kind === MessageKindSpeechEnded) {
      this._speakerActive = false;
      this._flushPendingNotifications(true);
      this._update((s) => {
        s.speaking = false;
        if (s.microphoneMode === "muteOnce") s.microphoneMode = "listening";
        s.transcript = s.transcript.map((e) => ({ ...e, final: true }));
      });
      this._startBrowserListening();
      return;
    }

    if (env.kind === MessageKindInterrupted) {
      if (this.state.speechOutput === "client") {
        this._browserTurnIdle = true;
        attempt.speechBuffer.clear();
        attempt.speech?.stopSpeaking();
        this._update((s) => {
          s.speaking = false;
          s.activeTool = null;
          s.turnState = TurnStateIdle;
        });
        this._finishBrowserTurn();
        return;
      }
      this._speakerActive = false;
      this._update((s) => {
        s.speaking = false;
        if (s.microphoneMode === "muteOnce") s.microphoneMode = "listening";
        s.activeTool = null;
        s.turnState = TurnStateIdle;
      });
      this._flushPendingNotifications(true);
      return;
    }

    if (env.kind === MessageKindTurnStatus) {
      const msg = JSON.parse(text) as TurnStatus;
      this._update((s) => {
        s.turnState = msg.state;
      });
      if (this.state.speechInput === "client" || this.state.speechOutput === "client") {
        if (msg.state === TurnStateIdle) {
          if (this.state.speechOutput === "client") this._finishBrowserTurn();
          else {
            this._browserTurnIdle = true;
            this._drainBrowserTurn();
          }
        } else {
          this._browserTurnIdle = false;
          this._speakerActive = true;
          if (attempt.speaker !== null) attempt.speaker.muted = false;
          if (!this.state.speaking) attempt.speech?.stopListening();
        }
      } else if (msg.state === TurnStateIdle) {
        if (!this.state.speaking) {
          this._speakerActive = false;
          this._update((s) => {
            if (s.microphoneMode === "muteOnce") s.microphoneMode = "listening";
          });
        }
        this._flushPendingNotifications(true);
      }
      return;
    }

    if (env.kind === MessageKindToolCall) {
      await this._handleToolCall(JSON.parse(text) as ToolCall, attempt, channel);
      return;
    }

    if (env.kind === MessageKindError) {
      const msg = JSON.parse(text) as GatewayError;
      if (msg.recoverable) {
        // Keep the connection and outstanding tool deliveries alive; the latest warning replaces the previous one.
        this.issues.raise("gateway", msg.message, null);
        return;
      }
      this._setError(msg.message);
    }
  }

  private _handleTranscriptDelta(msg: TranscriptDelta): void {
    if (msg.speaker !== "user" && msg.speaker !== "assistant") return;
    this._update((s) => {
      if (msg.speaker === "user" && msg.draft_id) {
        if (s.transcriptDraft?.id === msg.draft_id) s.transcriptDraft = null;
        if (msg.text)
          s.transcript = [...s.transcript, { kind: "transcript", speaker: "user", text: msg.text, final: true }];
        return;
      }
      if (!msg.text) return;
      s.transcript = appendChunk(s.transcript, msg.speaker, msg.text ?? "", "transcript", msg.responseID, s.usage);
    });
  }

  private async _handleToolCall(msg: ToolCall, attempt: VoiceConnection, channel: ControlChannel): Promise<void> {
    if (!this._ownsChannel(attempt, channel)) return;
    if (!msg.id || !msg.name) return;
    const sessionID = this.conversationID;
    this._update((s) => {
      const sequence = (s.toolHistory.at(-1)?.sequence ?? 0) + 1;
      s.toolHistory = [...s.toolHistory.slice(-31), { sequence, name: msg.name }];
    });
    // Store observers can retire or replace this conversation synchronously.
    if (!this._ownsChannel(attempt, channel)) return;
    if (msg.name === HANG_UP_TOOL_NAME) {
      this.disconnect();
      return;
    }

    // tool.cancel aborts the call: frontend tools see the signal, and an MCP call closes its HTTP
    // response stream, which MCP's Streamable HTTP transport defines as cancellation.
    const cancellation = new AbortController();
    attempt.toolCalls.set(msg.id, cancellation);
    try {
      this._update((s) => {
        s.activeTool = msg.name;
      });
      if (!this._ownsChannel(attempt, channel)) return;
      const frontend = this._frontendTools?.declarations.some((tool) => tool.name === msg.name)
        ? this._frontendTools
        : null;
      const rawArgs: unknown = msg.args;
      if (rawArgs != null && (typeof rawArgs !== "object" || Array.isArray(rawArgs)))
        throw new Error("Voice tool arguments must be an object");
      const toolArgs = (rawArgs ?? {}) as Record<string, unknown>;
      if (msg.name === MUTE_TOOL_NAME) {
        if (Object.keys(toolArgs).length !== 0) throw new Error("mute takes no arguments");
        const clientRecognition = this.state.speechInput === "client";
        attempt.ignoreNextRecognizedUtterance = clientRecognition;
        this.setMicrophoneMode("muteOnce");
        if (!this._ownsChannel(attempt, channel)) return;
        this._update((s) => {
          s.activeTool = null;
        });
        if (this._ownsChannel(attempt, channel)) {
          const result = gatewayToolResult(msg.id, msg.name, {});
          if (!clientRecognition) result.ignoreNextMicrophoneTurn = true;
          this._sendToolResult(channel, result);
        }
        return;
      }
      const result = frontend
        ? {
            structuredContent: await frontend.execute(
              msg.name,
              toolArgs,
              sessionID,
              AbortSignal.any([attempt.lifetime.signal, cancellation.signal]),
            ),
            isError: false,
          }
        : await mcpClient.callTool(
            msg.name,
            toolArgs,
            { locale: this.state.languageTag, sessionID },
            cancellation.signal,
          );
      if (!this._ownsChannel(attempt, channel)) return;
      if (frontend && result.structuredContent["error"] !== undefined) result.isError = true;
      this._update((s) => {
        s.activeTool = null;
      });
      if (!this._ownsChannel(attempt, channel) || cancellation.signal.aborted) return;

      // Surface tool errors in the transcript.
      if (result.isError) {
        const errMsg =
          typeof result.structuredContent["error"] === "string" ? result.structuredContent["error"] : "Tool error";
        this._update((s) => {
          s.transcript = [
            ...s.transcript,
            {
              kind: "transcript",
              speaker: "assistant",
              text: `[${msg.name}] ${errMsg}`,
              final: true,
            },
          ];
        });
      }

      if (!this._ownsChannel(attempt, channel)) return;
      this._sendToolResult(channel, gatewayToolResult(msg.id, msg.name, result.structuredContent));
    } catch (e: unknown) {
      if (!this._ownsChannel(attempt, channel)) return;
      this._update((s) => {
        s.activeTool = null;
      });
      if (!this._ownsChannel(attempt, channel) || cancellation.signal.aborted) return;
      const errMsg = e instanceof Error ? e.message : "Unknown error";
      this._update((s) => {
        s.transcript = [
          ...s.transcript,
          {
            kind: "transcript",
            speaker: "assistant",
            text: `[${msg.name}] ${errMsg}`,
            final: true,
          },
        ];
      });
      if (!this._ownsChannel(attempt, channel)) return;
      this._sendToolResult(channel, gatewayToolResult(msg.id, msg.name, { error: errMsg }));
    } finally {
      if (attempt.toolCalls.get(msg.id) === cancellation) attempt.toolCalls.delete(msg.id);
    }
  }

  private _sendToolResult(channel: ControlChannel, result: ToolResult): void {
    this._sendOn(channel, JSON.stringify(result), VOICE_TOOL_RESULT_DELIVERY_ERROR);
  }
}

function completeLocalOffer(pc: RTCPeerConnection, offer: RTCSessionDescriptionInit): Promise<string> {
  return pc.setLocalDescription(offer).then(async () => {
    await waitForUsableICECandidate(pc);
    const sdp = pc.localDescription?.sdp;
    if (!sdp) {
      throw new Error("WebRTC local offer SDP unavailable after ICE gathering");
    }
    return sdp;
  });
}

// waitForUsableICECandidate does not wait for every configured STUN server.
// A slow or unreachable STUN request must not delay LAN or Tailscale signaling.
function waitForUsableICECandidate(pc: RTCPeerConnection): Promise<void> {
  return new Promise((resolve, reject) => {
    let hostCandidateGrace: number | null = null;
    const timeout = window.setTimeout(() => {
      cleanup();
      reject(new Error("Timed out waiting for a usable WebRTC ICE candidate"));
    }, ICE_GATHERING_TIMEOUT_MS);
    const cleanup = () => {
      window.clearTimeout(timeout);
      if (hostCandidateGrace !== null) window.clearTimeout(hostCandidateGrace);
      pc.removeEventListener("icecandidate", onICECandidate);
      pc.removeEventListener("icegatheringstatechange", onGatheringStateChange);
      pc.removeEventListener("connectionstatechange", onConnectionStateChange);
    };
    const resolveIfUsable = (): boolean => {
      if (!localDescriptionHasUsableICECandidate(pc)) return false;
      cleanup();
      resolve();
      return true;
    };
    const onICECandidate = (event: Event) => {
      const candidate = (event as Event & { candidate: RTCIceCandidate | null }).candidate;
      if (candidate === null || !isUsableICECandidate(candidate.candidate)) return;
      if (iceCandidateType(candidate.candidate) === "srflx") {
        cleanup();
        resolve();
        return;
      }
      if (hostCandidateGrace !== null) return;
      hostCandidateGrace = window.setTimeout(resolveIfUsable, ICE_HOST_CANDIDATE_GRACE_MS);
    };
    const onGatheringStateChange = () => {
      if (resolveIfUsable() || pc.iceGatheringState !== "complete") return;
      cleanup();
      reject(new Error("WebRTC ICE gathering completed without a usable candidate"));
    };
    const onConnectionStateChange = () => {
      if (pc.connectionState !== "closed" && pc.connectionState !== "failed") return;
      cleanup();
      reject(new Error(`WebRTC connection ${pc.connectionState} before ICE candidate gathering completed`));
    };
    pc.addEventListener("icecandidate", onICECandidate);
    pc.addEventListener("icegatheringstatechange", onGatheringStateChange);
    pc.addEventListener("connectionstatechange", onConnectionStateChange);
    if (pc.iceGatheringState === "complete" || localDescriptionHasReflexiveICECandidate(pc)) {
      resolveIfUsable();
    } else if (localDescriptionHasUsableICECandidate(pc)) {
      hostCandidateGrace = window.setTimeout(resolveIfUsable, ICE_HOST_CANDIDATE_GRACE_MS);
    }
  });
}

function localDescriptionHasUsableICECandidate(pc: RTCPeerConnection): boolean {
  return pc.localDescription?.sdp.split("\n").some(isUsableICECandidate) ?? false;
}

function localDescriptionHasReflexiveICECandidate(pc: RTCPeerConnection): boolean {
  return (
    pc.localDescription?.sdp.split("\n").some((candidate) => {
      return isUsableICECandidate(candidate) && iceCandidateType(candidate) === "srflx";
    }) ?? false
  );
}

function isUsableICECandidate(candidate: string): boolean {
  const fields = candidate.trim().split(/\s+/);
  return fields.length >= 8 && fields[2] === "udp" && isUsableIPv4(fields[4]);
}

function iceCandidateType(candidate: string): string | undefined {
  return candidate.trim().split(/\s+/)[7];
}

function isUsableIPv4(address: string | undefined): boolean {
  if (address === undefined || address.startsWith("169.254.")) return false;
  const octets = address.split(".");
  return octets.length === 4 && octets.every((octet) => /^\d{1,3}$/.test(octet) && Number(octet) <= 255);
}

export function summarizeSDPCandidates(sdp: string): string {
  const candidates: string[] = [];
  for (const line of sdp.split("\n")) {
    const body = line.trim();
    if (!body.startsWith("a=candidate:")) continue;
    const fields = body.split(/\s+/);
    if (fields.length < 8) continue;
    candidates.push(`${fields[4]}:${fields[5]} ${fields[7]}`);
  }
  return candidates.length === 0 ? "none" : candidates.join(", ");
}

/** Replay the newest finalized transcript lines that fit, oldest first, as `speaker: text`. */
export function buildRecoveryContext(transcript: TranscriptEntry[]): string {
  const lines: string[] = [];
  let remaining = MAX_RECOVERY_CONTEXT_CHARS;
  for (const entry of [...transcript].reverse()) {
    const text = entry.kind === "transcript" && entry.final ? entry.text.trim() : "";
    if (!text) continue;
    const line = `${entry.speaker}: ${text}`;
    if (line.length + 1 > remaining) break;
    lines.unshift(line);
    remaining -= line.length + 1;
  }
  return lines.join("\n");
}

function gatewayContextUpdate(text: string, generate?: boolean): ContextUpdate {
  return {
    kind: MessageKindContextUpdate,
    context: { text },
    ...(generate ? { generate: true } : {}),
  };
}

function gatewayUserMessage(text: string): UserMessage {
  return {
    kind: MessageKindUserMessage,
    text,
  };
}

function gatewaySessionSetup(
  tools: SessionSetup["tools"],
  systemInstruction: string,
  serviceContext: string,
  languageTag: string,
  voiceName: string,
  includeReasoning: boolean,
  conversationID: string,
): SessionSetup {
  return {
    kind: MessageKindSessionSetup,
    conversationID,
    ...(includeReasoning ? { includeReasoning: true } : {}),
    voice: {
      ...(voiceName === "" ? {} : { name: voiceName }),
      language: languageTag,
    },
    tools,
    context: {
      systemInstruction,
      text: serviceContext,
    },
  };
}

function gatewayToolResult(id: string, name: string, result: Record<string, unknown>): ToolResult {
  return {
    kind: MessageKindToolResult,
    id,
    name,
    result,
  };
}

// Transcript helpers

function appendChunk(
  transcript: TranscriptEntry[],
  speaker: TranscriptSpeaker,
  text: string,
  kind: TranscriptKind,
  responseID: string | undefined,
  usage: VoiceUsage | null,
): TranscriptEntry[] {
  const id = speaker === "assistant" ? responseID : undefined;
  const index = id
    ? transcript.findIndex((entry) => entry.speaker === speaker && entry.kind === kind && entry.responseID === id)
    : transcript.length - 1;
  const previous = transcript[index];
  const counts = kind === "transcript" && id ? usage?.responses?.get(id) : undefined;
  if (
    previous &&
    previous.speaker === speaker &&
    previous.kind === kind &&
    previous.responseID === id &&
    (id || !previous.final)
  ) {
    return transcript.map((entry, i) =>
      i === index ? { ...entry, text: entry.text + text, ...(counts ? { responseUsage: counts } : {}) } : entry,
    );
  }
  return [...transcript, { kind, speaker, text, final: false, responseID: id, responseUsage: counts }];
}

// Singleton — lives at module level so the WebRTC connection survives component remounts.
export const voiceSession = new VoiceSession(voiceIssues);

// Disconnect on actual page unload (browser close/refresh).
if (typeof window !== "undefined") {
  window.addEventListener("beforeunload", () => {
    voiceSession.disconnect();
  });
}
