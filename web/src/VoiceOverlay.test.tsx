// Tests browser voice controls, activity status, and connection recovery.

import { afterEach, beforeEach, describe, it } from "node:test";
import { expect, vi } from "../tests/expect";
import { fireEvent, render, screen, waitFor, within } from "@solidjs/testing-library";
import userEvent from "@testing-library/user-event";
import { batch, createSignal } from "solid-js";
import { allDisabled, checkedValue, chip, chips } from "../tests/chips";
import { deferred } from "../tests/deferred";
import { installBrowserSpeech } from "../tests/browser-speech";

import { TurnStateIdle, TurnStateThinking, TurnStateTranscribing } from "../../sdk/voicegateway/ts/v3/types.gen";
import VoiceOverlay from "./VoiceOverlay";
import VoiceSettings from "./VoiceSettings";
import { defaultVoiceMessages, type VoiceMessages, type VoiceProblemKey } from "./VoiceMessages";
import { voiceMessages as frenchVoiceMessages } from "./voiceMessages/fr";
import { RemoteError } from "./Errors";
import { voiceProblem } from "./VoiceIssues";
import { notifications } from "./notifications";
import { voiceSession } from "./VoiceSession";

const problem = (action: VoiceProblemKey) => voiceProblem(action, null);
const m = defaultVoiceMessages;
const microphoneName = (state: string, next: string) =>
  `${m.microphoneMode}: ${state}. ${m.microphoneNextState}: ${next}`;

const connectMock = vi.spyOn(voiceSession, "connect").mockResolvedValue(undefined as never);
const disconnectMock = vi.spyOn(voiceSession, "disconnect");
const enumerateDevicesMock = vi.spyOn(voiceSession, "enumerateDevices").mockResolvedValue();
const prepareAudioMock = vi.spyOn(voiceSession, "prepareAudio").mockImplementation(() => {});
const setVoiceActiveMock = vi.spyOn(notifications, "setVoiceActive");

vi.spyOn(voiceSession, "loadVoiceChoices").mockResolvedValue();

let restoreBrowserSpeech: () => void;
beforeEach(() => {
  restoreBrowserSpeech = installBrowserSpeech("Chrome desktop");
  Object.defineProperty(navigator, "mediaDevices", {
    configurable: true,
    value: { getUserMedia: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn() },
  });
  vi.clearAllMocks();
  localStorage.clear();
  voiceSession.issues.resolve(...voiceSession.issues.list().map((issue) => issue.key));
  voiceSession.setState((s) => ({
    ...s,
    connected: false,
    showUsageStats: false,
    connectStatus: null,
    microphoneAccess: null,
    microphoneAccessPending: false,
    listening: false,
    speaking: false,
    microphoneMode: "listening",
    activeTool: null,
    toolHistory: [],
    turnState: TurnStateIdle,
    transcript: [],
    usage: null,
    transcriptDraft: null,
    languageTag: "en-US",
    speechInput: "gateway",
    speechOutput: "gateway",
    setupMode: "parts",
    choices: [
      {
        id: "chat",
        label: "Chat",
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
    speechModels: {
      input: [{ id: "whisper", label: "Whisper" }],
      output: [{ id: "kokoro", label: "Kokoro" }],
    },
    speechModelIDs: { input: "whisper", output: "kokoro" },
    choiceIDs: { text: "chat", webrtc: "chat" },
    choicesStatus: "ready",
    voiceName: null,
    voiceStatus: "idle",
    audioInputs: [],
    audioOutputs: [],
    selectedInputId: "",
    selectedOutputId: "",
    audioSwitching: null,
  }));
});

afterEach(() => {
  vi.useRealTimers();
  restoreBrowserSpeech();
});

describe("VoiceOverlay status", () => {
  it("follows growing drafts and resumes only when the reader returns to the tail", async () => {
    voiceSession.setState((state) => ({
      ...state,
      connected: true,
      transcript: Array.from({ length: 20 }, (_, index) => ({
        kind: "transcript",
        speaker: "assistant",
        text: `Earlier turn ${index}`,
        final: true,
      })),
      transcriptDraft: { id: "a", text: "Opening words" },
    }));
    render(() => <VoiceOverlay />);
    const list = screen.getByRole("region", { name: m.transcript });
    let height = 1200;
    Object.defineProperties(list, { scrollHeight: { get: () => height }, clientHeight: { value: 200 } });
    voiceSession.setState((state) => ({ ...state, transcriptDraft: { id: "a", text: "A growing hypothesis" } }));
    await Promise.resolve();
    expect(list.scrollTop).toBe(1200);
    list.scrollTop = 30;
    fireEvent.scroll(list);
    height = 1600;
    voiceSession.setState((state) => ({
      ...state,
      transcriptDraft: { id: "a", text: "The latest hypothesis revises earlier words" },
    }));
    await Promise.resolve();
    expect(list.scrollTop).toBe(30);
    list.scrollTop = 1400;
    fireEvent.scroll(list);
    height = 1800;
    voiceSession.setState((state) => ({ ...state, transcriptDraft: { id: "a", text: "Final words at the tail" } }));
    await Promise.resolve();
    expect(list.scrollTop).toBe(1800);
  });

  it("renders a quiet replaceable draft separately from committed history", () => {
    voiceSession.setState((s) => ({ ...s, connected: true, transcriptDraft: { id: "a", text: "I love pears" } }));
    render(() => <VoiceOverlay />);
    const draft = screen.getByTestId("voice-transcript-draft");
    expect(draft).toHaveTextContent("I love pears");
    expect(draft).toHaveAttribute("aria-live", "off");
    voiceSession.setState((s) => ({ ...s, transcriptDraft: { id: "a", text: "I love bananas" } }));
    expect(draft).toHaveTextContent("I love bananas");
    voiceSession.setState((s) => ({
      ...s,
      transcriptDraft: null,
      transcript: [{ kind: "transcript", speaker: "user", text: "I love bananas.", final: true }],
    }));
    expect(screen.queryByTestId("voice-transcript-draft")).toBeNull();
    expect(screen.getByText("I love bananas.")).toBeVisible();
  });

  it("performs a problem's recovery and returns focus to the connect control once it resolves", async () => {
    const run = vi.fn(async () => voiceSession.issues.resolve("micLevel"));
    voiceSession.setState((s) => ({ ...s, connected: true }));
    voiceSession.issues.raise("micLevel", problem("micLevelPaused"), { label: "enableMicrophoneMeter", run });
    render(() => <VoiceOverlay />);
    await userEvent.setup().click(screen.getByRole("button", { name: m.enableMicrophoneMeter }));
    expect(run).toHaveBeenCalledOnce();
    expect(screen.queryByRole("alert")).toBeNull();
    expect(screen.getByRole("button", { name: m.endSession })).toHaveFocus();
  });

  it("keeps the recovery button when its problem persists", async () => {
    const run = vi.fn(async () => {});
    voiceSession.setState((s) => ({ ...s, connected: true }));
    voiceSession.issues.raise("playback", voiceProblem("playbackFailed", new DOMException("", "NotAllowedError")), {
      label: "enableSound",
      run,
    });
    render(() => <VoiceOverlay />);
    const enable = screen.getByRole("button", { name: m.enableSound });
    await userEvent.setup().click(enable);
    expect(run).toHaveBeenCalledOnce();
    expect(screen.getByRole("button", { name: m.enableSound })).toHaveFocus();
  });

  it("lists several problems oldest first, newest few only, with a remote's text collapsed and bounded", async () => {
    const remote = `Provider rejected the request: ${"quota exceeded ".repeat(200)}`;
    voiceSession.issues.raise("audioDevices", problem("audioDevicesFailed"), null);
    voiceSession.issues.raise("connection", problem("gatewayUnreachable"), null);
    voiceSession.issues.raise("gateway", voiceProblem("gatewayReported", new RemoteError(remote)), null);
    render(() => <VoiceOverlay />);
    const items = () => within(screen.getByRole("alert")).getAllByRole("listitem");
    const sentence = (item: HTMLElement) => item.firstElementChild?.textContent;
    expect(items().map(sentence)).toEqual([m.audioDevicesFailed, m.gatewayUnreachable, m.gatewayReported]);
    const detail = within(items()[2]!).getByText(m.errorDetails);
    expect(detail.closest("details")?.open).toBe(false);
    await userEvent.setup().click(detail);
    const shown = items()[2]!.querySelector("pre")!.textContent!;
    expect(shown.startsWith("Provider rejected the request: quota exceeded")).toBe(true);
    expect(shown.endsWith("…")).toBe(true);
    expect(shown.length).toBeLessThan(remote.length);

    // Raising a listed key replaces its bullet in place; a fourth problem pushes out the oldest.
    voiceSession.issues.raise("connection", problem("connectionTimedOut"), null);
    expect(items().map(sentence)[1]).toBe(m.connectionTimedOut);
    expect(items()).toHaveLength(3);
    voiceSession.issues.raise("playback", problem("playbackFailed"), null);
    expect(items().map(sentence)).toEqual([m.connectionTimedOut, m.gatewayReported, m.playbackFailed]);

    // A source that resolves removes only its bullet; one remaining problem drops the list.
    voiceSession.issues.resolve("audioDevices", "gateway", "playback");
    expect(within(screen.getByRole("alert")).queryByRole("list")).toBeNull();
    expect(screen.getByRole("alert")).toHaveTextContent(m.connectionTimedOut);
  });

  it("dismisses every listed problem with one X and focuses the connect control", async () => {
    voiceSession.issues.raise("connection", problem("connectionTimedOut"), null);
    voiceSession.issues.raise("playback", problem("playbackFailed"), { label: "enableSound", run: async () => {} });
    render(() => <VoiceOverlay />);
    const user = userEvent.setup();
    const connect = screen.getByRole("button", { name: m.connect });
    screen.getByRole("button", { name: m.dismissErrors }).focus();
    await user.keyboard("{Enter}");
    expect(screen.queryByRole("alert")).toBeNull();
    expect(voiceSession.issues.list()).toEqual([]);
    expect(connect).toHaveFocus();
    expect(connectMock).not.toHaveBeenCalled();
    expect(disconnectMock).not.toHaveBeenCalled();
    expect(screen.queryByText(/Previous errors/)).toBeNull();

    // A condition that still holds returns when its source meets it again.
    voiceSession.issues.raise("connection", problem("connectionTimedOut"), null);
    expect(screen.getByRole("alert")).toHaveTextContent(m.connectionTimedOut);
  });

  it("retains keyboard focus after an access request is denied and prevents duplicate requests", async () => {
    let finish = () => {};
    const request = vi.spyOn(voiceSession, "requestMicrophoneAccess").mockImplementation(() => {
      voiceSession.setState((state) => ({ ...state, microphoneAccessPending: true }));
      return new Promise<void>((resolve) => {
        finish = () => {
          voiceSession.setState((state) => ({ ...state, microphoneAccessPending: false }));
          resolve();
        };
      });
    });
    try {
      voiceSession.setState((state) => ({ ...state, microphoneAccess: "denied" }));
      render(() => <VoiceOverlay />);
      const user = userEvent.setup();
      const enable = screen.getByRole("button", { name: m.enableMicrophone });
      enable.focus();
      await user.keyboard("{Enter}");
      expect(enable).toHaveFocus();
      expect(enable).toHaveAttribute("aria-disabled", "true");
      await user.keyboard("{Enter}");
      expect(request).toHaveBeenCalledOnce();
      expect(screen.queryByRole("button", { name: m.connect })).toBeNull();
      finish();
      await waitFor(() => expect(enable).toHaveAttribute("aria-disabled", "false"));
      expect(enable).toHaveFocus();
    } finally {
      finish();
      request.mockRestore();
    }
  });

  it("keeps controls usable while microphone access is denied and offers recovery", async () => {
    const request = vi.spyOn(voiceSession, "requestMicrophoneAccess").mockImplementation(async () => {
      voiceSession.setState((state) => ({ ...state, microphoneAccess: "granted" }));
    });
    voiceSession.setState((state) => ({ ...state, microphoneAccess: "denied" }));
    render(() => <VoiceOverlay />);
    const microphone = screen.getByRole("button", { name: m.enableMicrophone });
    expect(microphone.querySelector('[data-icon="micAlert"]')).not.toBeNull();
    expect(microphone).toHaveAccessibleDescription(m.microphoneAccessOff);
    expect(microphone).toHaveAccessibleName(m.enableMicrophone);
    expect(microphone).toHaveTextContent("");
    expect(screen.getByRole("button", { name: m.voiceSettings })).toBeEnabled();
    expect(screen.getByRole("combobox", { name: m.microphone })).toBeEnabled();
    await userEvent.setup().click(screen.getByRole("button", { name: m.enableMicrophone }));
    expect(request).toHaveBeenCalledOnce();
    expect(connectMock).not.toHaveBeenCalled();
    expect(screen.queryByRole("button", { name: m.enableMicrophone })).toBeNull();
    expect(screen.getByRole("button", { name: m.connect })).toHaveFocus();
    request.mockRestore();
  });

  it("uses the microphone warning for missing browser APIs and reveals guidance on click", async () => {
    Object.defineProperty(navigator, "mediaDevices", { configurable: true, value: undefined });
    const request = vi.spyOn(voiceSession, "requestMicrophoneAccess").mockResolvedValue();
    try {
      render(() => <VoiceOverlay />);
      const microphone = screen.getByRole("button", { name: m.enableMicrophone });
      expect(microphone.querySelector('[data-icon="micAlert"]')).not.toBeNull();
      expect(microphone).toHaveAccessibleDescription(m.microphoneUnavailable);
      await userEvent.setup().click(microphone);
      expect(screen.getByRole("status")).toHaveTextContent(m.microphoneUnavailable);
      expect(request).not.toHaveBeenCalled();
      expect(connectMock).not.toHaveBeenCalled();
      expect(microphone).toHaveFocus();
    } finally {
      request.mockRestore();
    }
  });

  it("hides the transcript without clearing it and restores new text from an icon", async () => {
    voiceSession.setState((state) => ({
      ...state,
      connected: true,
      transcript: [{ kind: "transcript", speaker: "assistant", text: "Review the launch brief.", final: true }],
    }));
    render(() => <VoiceOverlay />);
    const user = userEvent.setup();
    const hide = screen.getByRole("button", { name: m.hideTranscript });
    expect(screen.getByRole("status", { name: m.voiceActivity })).toContainElement(hide);
    expect(screen.getByRole("group", { name: m.voiceControls })).not.toContainElement(hide);
    expect(screen.getByRole("region", { name: m.transcript })).not.toContainElement(hide);
    expect(hide.querySelector('[data-icon="close"]')).not.toBeNull();
    await user.click(hide);
    expect(screen.queryByText("Review the launch brief.")).toBeNull();
    const show = within(screen.getByRole("group", { name: m.voiceControls })).getByRole("button", {
      name: m.showTranscript,
    });
    expect(show).toHaveFocus();
    expect(show.textContent).toBe("");
    expect(show.querySelector('[data-icon="subtitles"]')).not.toBeNull();
    voiceSession.setState((state) => ({
      ...state,
      transcript: [
        ...state.transcript,
        { kind: "transcript", speaker: "user", text: "Find the latest revision", final: false },
      ],
    }));
    expect(screen.queryByText("Find the latest revision")).toBeNull();
    await user.click(show);
    expect(screen.getByText("Review the launch brief.")).toBeInTheDocument();
    expect(screen.getByText("Find the latest revision")).toBeInTheDocument();
    expect(screen.getByRole("region", { name: m.transcript })).toHaveFocus();
  });

  it("collapses ended sessions, retains their history, and expands the next session", async () => {
    voiceSession.setState((state) => ({
      ...state,
      connected: true,
      transcript: [{ kind: "transcript", speaker: "assistant", text: "Session reply", final: true }],
      toolHistory: [{ sequence: 1, name: "review_brief" }],
      showUsageStats: true,
    }));
    render(() => <VoiceOverlay />);
    const user = userEvent.setup();
    expect(screen.getByRole("region", { name: m.transcript })).toBeVisible();
    // Automatic transport recovery remains part of the same session.
    voiceSession.setState((state) => ({
      ...state,
      connected: false,
      connectStatus: { key: "reconnecting", detail: null },
    }));
    expect(screen.getByRole("region", { name: m.transcript })).toBeVisible();
    voiceSession.setState((state) => ({ ...state, connected: true, connectStatus: null }));
    await user.click(screen.getByRole("button", { name: m.endSession }));
    expect(screen.queryByRole("region", { name: m.transcript })).toBeNull();
    expect(voiceSession.state.transcript).toHaveLength(1);
    expect(screen.queryByRole("status", { name: m.voiceActivity })).toBeNull();
    expect(screen.queryByRole("region", { name: m.usage })).toBeNull();
    expect(screen.queryByRole("region", { name: m.toolHistory })).toBeNull();
    const show = screen.getByRole("button", { name: m.showTranscript });
    expect(show.nextElementSibling).toBe(screen.getByRole("button", { name: m.connect }));
    await user.click(screen.getByRole("button", { name: m.showTranscript }));
    expect(screen.getByText("Session reply")).toBeVisible();
    expect(screen.getByRole("region", { name: m.toolHistory })).toHaveTextContent("review_brief");
    await user.click(screen.getByRole("button", { name: m.hideTranscript }));
    voiceSession.setState((state) => ({ ...state, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    expect(screen.getByRole("region", { name: m.transcript })).toBeVisible();
    screen.getByRole("region", { name: m.transcript }).focus();
    batch(() => {
      voiceSession.setState((state) => ({ ...state, connectStatus: null }));
      voiceSession.issues.raise("connection", problem("connectionLost"), null);
    });
    expect(screen.queryByRole("region", { name: m.transcript })).toBeNull();
    await waitFor(() => expect(screen.getByRole("button", { name: m.showTranscript })).toHaveFocus());
  });

  it("labels reasoning separately from assistant statements", () => {
    voiceSession.setState((state) => ({
      ...state,
      connected: true,
      transcript: [
        { kind: "reasoning", speaker: "assistant", text: "Weigh both dates.", final: true },
        { kind: "transcript", speaker: "assistant", text: "The first date is earlier.", final: true },
      ],
    }));
    render(() => <VoiceOverlay />);
    const reasoning = screen.getByText("Weigh both dates.");
    const statement = screen.getByText("The first date is earlier.");
    expect(reasoning.textContent).toBe(`${m.reasoning} Weigh both dates.`);
    expect(statement.textContent).toBe(`${m.assistant} The first date is earlier.`);
  });

  it("restores the transcript from the toolbar when no audio picker is available", async () => {
    voiceSession.setState((state) => ({
      ...state,
      connected: true,
      speechInput: "client",
      speechOutput: "client",
      transcript: [{ kind: "transcript", speaker: "assistant", text: "Ready to help.", final: true }],
    }));
    render(() => <VoiceOverlay />);
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: m.hideTranscript }));
    const show = within(screen.getByRole("group", { name: m.voiceControls })).getByRole("button", {
      name: m.showTranscript,
    });
    expect(show).toHaveFocus();
    await user.click(show);
    expect(screen.getByText("Ready to help.")).toBeInTheDocument();
    expect(screen.getByRole("region", { name: m.transcript })).toHaveFocus();
  });

  it("exposes host-owned server switching without resetting the voice conversation", async () => {
    const [next, setNext] = createSignal("Project Atlas");
    const [available, setAvailable] = createSignal(true);
    const select = vi.fn(() => setNext("Field Notes"));
    voiceSession.setState((state) => ({
      ...state,
      connected: true,
      transcript: [{ kind: "transcript", speaker: "user", text: "Find the launch brief", final: true }],
    }));
    render(() => <VoiceOverlay nextServer={available() ? { name: next(), onSelect: select } : undefined} />);
    const controls = screen.getByRole("group", { name: m.voiceControls });
    const button = within(controls).getByRole("button", { name: `${m.nextServer}: Project Atlas` });
    expect(button.querySelector("[data-icon]")?.getAttribute("data-icon")).toBe("swapHoriz");
    await userEvent.setup().click(button);
    expect(select).toHaveBeenCalledOnce();
    expect(within(controls).getByRole("button", { name: `${m.nextServer}: Field Notes` })).toBe(button);
    expect(voiceSession.state.connected).toBe(true);
    expect(screen.getByText("Find the launch brief")).toBeInTheDocument();
    expect(disconnectMock).not.toHaveBeenCalled();
    setAvailable(false);
    expect(within(controls).queryByRole("button", { name: /Next server/ })).toBeNull();
  });

  it("scrolls focused controls into view when the single-row toolbar overflows", async () => {
    voiceSession.setState((state) => ({ ...state, connected: true }));
    render(() => <VoiceOverlay nextServer={{ name: "Project Atlas", onSelect: () => {} }} />);
    const controls = screen.getByRole("group", { name: m.voiceControls });
    Object.defineProperties(controls, {
      clientWidth: { value: 152 },
      scrollWidth: { value: 196 },
    });
    const end = within(controls).getByRole("button", { name: m.endSession });
    const input = within(controls).getByRole("combobox", { name: m.microphone });
    const scroll = vi.spyOn(end, "scrollIntoView");
    const inputScroll = vi.spyOn(input, "scrollIntoView");
    const user = userEvent.setup();
    for (let index = 0; index < 3; index++) await user.tab();
    expect(input).toHaveFocus();
    expect(inputScroll).toHaveBeenCalledWith({ block: "nearest", inline: "nearest" });
    await user.tab();
    expect(screen.getByRole("button", { name: m.speaker })).toHaveFocus();
    await user.tab();
    await user.tab();
    expect(end).toHaveFocus();
    expect(scroll).toHaveBeenCalledWith({ block: "nearest", inline: "nearest" });
    inputScroll.mockRestore();
    scroll.mockRestore();
  });

  it("shows label-based device icons while preserving native selectors and names", async () => {
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: vi.fn() });
    const select = vi.spyOn(voiceSession, "selectOutputDevice").mockImplementation(async (id) => {
      voiceSession.setState((s) => ({ ...s, selectedOutputId: id }));
    });
    try {
      voiceSession.setState((s) => ({
        ...s,
        connected: true,
        audioInputs: [{ deviceId: "usb-mic", kind: "audioinput", label: "USB headset microphone" }],
        selectedInputId: "usb-mic",
        audioOutputs: [
          { deviceId: "bt", kind: "audiooutput", label: "AirPods Pro" },
          { deviceId: "speakers", kind: "audiooutput", label: "Built-in speakers" },
          { deviceId: "headset", kind: "audiooutput", label: "Wired headphones" },
          { deviceId: "usb", kind: "audiooutput", label: "USB audio" },
          { deviceId: "phone", kind: "audiooutput", label: "Handset" },
          { deviceId: "unknown", kind: "audiooutput", label: "BTS Studio 3000" },
        ],
      }));
      render(() => <VoiceOverlay />);
      const input = screen.getByRole("combobox", { name: m.microphone });
      expect(input.parentElement?.querySelector("[data-icon]")?.getAttribute("data-icon")).toBe("headphones");
      const output = screen.getByRole("combobox", { name: m.speaker });
      const user = userEvent.setup();
      for (const [id, name, icon] of [
        ["bt", "AirPods Pro", "bluetooth"],
        ["speakers", "Built-in speakers", "speaker"],
        ["headset", "Wired headphones", "headphones"],
        ["usb", "USB audio", "usb"],
        ["phone", "Handset", "phoneInTalk"],
        ["unknown", "BTS Studio 3000", "volumeUp"],
      ] as const) {
        await user.selectOptions(output, id);
        expect(output).toHaveValue(id);
        expect(screen.getByRole("option", { name })).toBeInTheDocument();
        expect(output.parentElement?.querySelector("[data-icon]")?.getAttribute("data-icon")).toBe(icon);
      }
      voiceSession.setState((s) => ({ ...s, audioOutputs: [], selectedInputId: "missing" }));
      expect(output.parentElement?.querySelector("[data-icon]")?.getAttribute("data-icon")).toBe("volumeUp");
      expect(input.parentElement?.querySelector("[data-icon]")?.getAttribute("data-icon")).toBe("mic");
      voiceSession.setState((s) => ({
        ...s,
        audioOutputs: [{ deviceId: "default", kind: "audiooutput", label: "Default - Bluetooth headset" }],
        selectedOutputId: "",
      }));
      expect(output.parentElement?.querySelector("[data-icon]")?.getAttribute("data-icon")).toBe("bluetooth");
    } finally {
      select.mockRestore();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  it("keeps the normal start control available with an abnormal disconnect error", async () => {
    voiceSession.issues.raise("connection", problem("gatewayUnreachable"), null);
    render(() => <VoiceOverlay />);
    expect(screen.getByRole("alert")).toHaveTextContent(m.gatewayUnreachable);
    await userEvent.setup().click(screen.getByRole("button", { name: m.connect }));
    expect(connectMock).toHaveBeenCalledOnce();
  });

  it("keeps settings and audio selectors mounted across idle, connecting, active, and failure", async () => {
    render(() => <VoiceOverlay nextServer={{ name: "Project Atlas", onSelect: () => {} }} />);
    const settings = screen.getByRole("button", { name: m.voiceSettings });
    const next = screen.getByRole("button", { name: `${m.nextServer}: Project Atlas` });
    const input = screen.getByRole("combobox", { name: m.microphone });
    const select = vi.spyOn(voiceSession, "selectInputDevice").mockResolvedValue();
    await userEvent.setup().selectOptions(input, "");
    expect(select).toHaveBeenCalledWith("");
    expect(enumerateDevicesMock).toHaveBeenCalledOnce();
    for (const state of [
      { connectStatus: { key: "settingUpWebRTC" as const, detail: null }, connected: false },
      { connectStatus: null, connected: true },
      { connectStatus: null, connected: false },
    ]) {
      if (!state.connected && state.connectStatus === null)
        voiceSession.issues.raise("connection", problem("browserSynthesisFailed"), null);
      voiceSession.setState((s) => ({ ...s, ...state }));
      expect(screen.getByRole("button", { name: m.voiceSettings })).toBe(settings);
      expect(screen.getByRole("button", { name: `${m.nextServer}: Project Atlas` })).toBe(next);
      expect(screen.getByRole("combobox", { name: m.microphone })).toBe(input);
    }
    select.mockRestore();
  });

  it("shows a settings field problem in the list while settings are closed and at its control while open", async () => {
    const error = m.sessionChoiceUnavailable;
    voiceSession.issues.raise("choices", problem("sessionChoiceUnavailable"), null);
    render(() => <VoiceOverlay />);
    const shown = () => screen.getAllByText(error).filter((el) => !el.closest("[hidden]"));
    expect(shown()).toHaveLength(1);
    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    expect(shown()).toHaveLength(1);
    expect(within(screen.getByRole("region", { name: m.voiceSettings })).getByText(error)).toBeVisible();

    // With settings open, the X clears only the listed problems.
    voiceSession.issues.raise("connection", problem("gatewayUnreachable"), null);
    expect(screen.getByRole("button", { name: m.dismissErrors })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: m.dismissErrors }));
    expect(voiceSession.issues.list().map((issue) => issue.key)).toEqual(["choices"]);
    expect(shown()).toHaveLength(1);
  });

  it("lists a failed settings save once settings close, and returns it to its control when they reopen", async () => {
    const error = `${m.reasoningSaveFailed} ${m.errorStorage}`;
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      await user.click(screen.getByRole("switch", { name: m.showReasoning }));
    } finally {
      save.mockRestore();
    }
    const shown = () => screen.queryAllByText(error).filter((el) => !el.closest("[hidden]"));
    const dismiss = () => screen.queryByRole("button", { name: m.dismissErrors });
    expect(shown()).toHaveLength(1);
    expect(dismiss()).toBeNull();
    await user.click(screen.getByRole("button", { name: m.closeVoiceSettings }));
    expect(shown()).toHaveLength(1);
    expect(dismiss()).toBeInTheDocument();
    expect(voiceSession.issues.problem("save.showReasoning")).toMatchObject({
      action: "reasoningSaveFailed",
      cause: { cause: "storage" },
    });
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    expect(shown()).toHaveLength(1);
    expect(screen.getByRole("switch", { name: m.showReasoning })).toHaveAccessibleDescription(error);
    expect(dismiss()).toBeNull();
    await user.click(screen.getByRole("button", { name: m.closeVoiceSettings }));
    await user.click(dismiss()!);
    expect(shown()).toHaveLength(0);
    expect(screen.getByRole("button", { name: m.connect })).toHaveFocus();
  });

  it("restores both dropdowns to the confirmed route after a failed switch", async () => {
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: vi.fn() });
    const input = vi.spyOn(voiceSession, "selectInputDevice").mockImplementation(async () => {
      voiceSession.issues.raise("audioInput", problem("microphoneSwitchFailed"), null);
    });
    const output = vi.spyOn(voiceSession, "selectOutputDevice").mockImplementation(async () => {
      voiceSession.issues.raise("audioOutput", problem("speakerSwitchFailed"), null);
    });
    try {
      voiceSession.setState((s) => ({
        ...s,
        connected: true,
        audioInputs: [{ deviceId: "usb", kind: "audioinput", label: "USB headset" }],
        audioOutputs: [{ deviceId: "bt", kind: "audiooutput", label: "Bluetooth headphones" }],
      }));
      render(() => <VoiceOverlay />);
      const user = userEvent.setup();
      await user.selectOptions(screen.getByRole("combobox", { name: m.microphone }), "usb");
      expect(screen.getByRole("combobox", { name: m.microphone })).toHaveValue("");
      await user.selectOptions(screen.getByRole("combobox", { name: m.speaker }), "bt");
      expect(screen.getByRole("combobox", { name: m.speaker })).toHaveValue("");
      expect(screen.getByRole("alert")).toHaveTextContent(m.speakerSwitchFailed);
      expect(screen.getByRole("alert")).toHaveTextContent(m.microphoneSwitchFailed);
    } finally {
      input.mockRestore();
      output.mockRestore();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  it("shows local audio controls with system routing help even when media elements support output selection", async () => {
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: vi.fn() });
    try {
      voiceSession.setState((s) => ({ ...s, speechInput: "client", speechOutput: "client" }));
      render(() => <VoiceOverlay />);
      const devices = screen.getByRole("group", { name: m.audioDevices });
      const mic = within(devices).getByRole("button", { name: m.microphone });
      const speaker = within(devices).getByRole("button", { name: m.speaker });
      expect(mic.querySelector('[data-icon="mic"]')).not.toBeNull();
      expect(speaker.querySelector('[data-icon="volumeUp"]')).not.toBeNull();
      expect(within(devices).queryByRole("combobox")).toBeNull();
      const user = userEvent.setup();
      mic.focus();
      await user.keyboard("{Enter}");
      expect(mic).toHaveAttribute("aria-expanded", "true");
      expect(mic).toHaveAccessibleDescription(m.systemMicrophoneSettings);
      await user.click(speaker);
      expect(mic).toHaveAttribute("aria-expanded", "false");
      expect(speaker).toHaveAccessibleDescription(m.systemAudioSettings);
      await user.keyboard("{Escape}");
      expect(speaker).toHaveAttribute("aria-expanded", "false");
      expect(speaker).toHaveFocus();
      await user.click(mic);
      voiceSession.setState((s) => ({ ...s, speechInput: "gateway", speechOutput: "gateway" }));
      expect(screen.getByRole("combobox", { name: m.microphone })).toBeInTheDocument();
      expect(screen.getByRole("combobox", { name: m.speaker })).toBeInTheDocument();
      expect(screen.queryByText(m.systemMicrophoneSettings)).toBeNull();
    } finally {
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  it("shows the current microphone and explains system-managed output", async () => {
    voiceSession.setState((s) => ({
      ...s,
      connected: true,
      audioInputs: [{ deviceId: "usb", kind: "audioinput", label: "USB headset" }],
      selectedInputId: "usb",
    }));
    render(() => <VoiceOverlay />);
    expect(screen.getByRole("combobox", { name: m.microphone })).toHaveValue("usb");
    const speaker = screen.getByRole("button", { name: m.speaker });
    expect(speaker.querySelector('[data-icon="volumeUp"]')).not.toBeNull();
    await userEvent.setup().click(speaker);
    expect(screen.getByText(m.systemAudioSettings)).toBeInTheDocument();
    voiceSession.setState((s) => ({ ...s, audioSwitching: "input" }));
    voiceSession.issues.raise("audioInput", problem("microphoneSwitchFailed"), null);
    expect(screen.getByRole("combobox", { name: m.microphone })).toBeDisabled();
    expect(screen.getByRole("alert")).toHaveTextContent(m.microphoneSwitchFailed);
  });

  it("labels speaker choices and dispatches the selected output", async () => {
    const select = vi.spyOn(voiceSession, "selectOutputDevice").mockResolvedValue();
    Object.defineProperty(HTMLMediaElement.prototype, "setSinkId", { configurable: true, value: vi.fn() });
    try {
      voiceSession.setState((s) => ({
        ...s,
        connected: true,
        audioOutputs: [{ deviceId: "headset", kind: "audiooutput", label: "Bluetooth headphones" }],
      }));
      render(() => <VoiceOverlay />);
      await userEvent.setup().selectOptions(screen.getByRole("combobox", { name: m.speaker }), "headset");
      expect(select).toHaveBeenCalledWith("headset");
    } finally {
      select.mockRestore();
      Reflect.deleteProperty(HTMLMediaElement.prototype, "setSinkId");
    }
  });

  it("cycles the microphone directly with pointer and keyboard and resets its clock", async () => {
    voiceSession.setState((s) => ({ ...s, connected: true }));
    render(() => <VoiceOverlay />);
    const user = userEvent.setup();
    const microphone = screen.getByRole("button", {
      name: microphoneName(m.microphoneListening, m.microphoneMuteOnce),
    });
    expect(microphone.querySelector('[data-icon="mic"]')).not.toBeNull();
    expect(microphone.querySelector('[data-icon="schedule"]')).toBeNull();
    await user.click(microphone);
    expect(voiceSession.state.microphoneMode).toBe("muteOnce");
    expect(microphone).toHaveAccessibleName(microphoneName(m.microphoneMuteOnce, m.microphoneFullyMuted));
    expect(microphone.querySelector('[data-icon="micOff"]')).not.toBeNull();
    expect(microphone.querySelector('[data-icon="schedule"]')).not.toBeNull();
    expect(microphone).toHaveAccessibleDescription(m.microphoneMuteOnceHelp);
    voiceSession.setState((s) => ({ ...s, speaking: true }));
    expect(microphone).toHaveAccessibleDescription(m.microphoneMuteOnceHelp);
    await user.click(microphone);
    expect(voiceSession.state.microphoneMode).toBe("muted");
    expect(microphone).toHaveAccessibleName(microphoneName(m.microphoneFullyMuted, m.microphoneListening));
    expect(microphone.querySelector('[data-icon="schedule"]')).toBeNull();
    expect(microphone).toHaveAccessibleDescription(m.microphoneMutedHelp);
    await user.keyboard("{Enter}");
    expect(voiceSession.state.microphoneMode).toBe("listening");
    expect(microphone.querySelector('[data-icon="mic"]')).not.toBeNull();
    await user.keyboard(" ");
    expect(voiceSession.state.microphoneMode).toBe("muteOnce");
    voiceSession.setState((s) => ({ ...s, microphoneMode: "listening", speaking: false }));
    expect(microphone).toHaveAccessibleName(microphoneName(m.microphoneListening, m.microphoneMuteOnce));
    expect(microphone.querySelector('[data-icon="schedule"]')).toBeNull();
    expect(microphone).toHaveFocus();
    expect(voiceSession.state.selectedOutputId).toBe("");
  });

  it("keeps controls separate from the complete tool activity and subsequent status", async () => {
    const tool = "workspace_search_project_documents_by_author_and_revision_with_extended_filters_and_full_metadata";
    voiceSession.setState((s) => ({
      ...s,
      connected: true,
      speaking: true,
      activeTool: tool,
      toolHistory: [
        { sequence: 1, name: "task_list" },
        { sequence: 2, name: tool },
      ],
    }));
    render(() => <VoiceOverlay />);
    const controls = screen.getByRole("group", { name: m.voiceControls });
    const activity = screen.getByRole("status", { name: m.voiceActivity });
    expect(within(controls).getByRole("button", { name: /^Microphone mode:/ })).toBeInTheDocument();
    expect(within(controls).getByRole("button", { name: m.voiceSettings })).toBeInTheDocument();
    expect(within(controls).getByRole("button", { name: m.endSession })).toBeInTheDocument();
    expect(controls.contains(activity)).toBe(false);
    expect(controls.compareDocumentPosition(activity) & Node.DOCUMENT_POSITION_FOLLOWING).not.toBe(0);
    expect(activity).toHaveTextContent(m.callingTool);
    const history = screen.getByRole("region", { name: m.toolHistory });
    expect(
      within(history)
        .getAllByRole("listitem")
        .map((row) => row.textContent),
    ).toEqual(["task_list", tool]);
    expect(history).toHaveAttribute("tabindex", "0");
    voiceSession.setState((s) => ({ ...s, activeTool: null, speaking: false }));
    expect(activity).toHaveTextContent(m.listening);
    expect(history).toHaveTextContent(tool);
    voiceSession.setState((s) => ({ ...s, connected: false }));
    expect(screen.queryByRole("region", { name: m.toolHistory })).toBeNull();
    const show = screen.getByRole("button", { name: m.showTranscript });
    expect(show).toBeVisible();
    expect(document.getElementById(show.getAttribute("aria-controls") ?? "")).not.toBeNull();
    await userEvent.click(show);
    expect(screen.getByRole("button", { name: m.hideTranscript })).toHaveFocus();
    expect(screen.getByRole("region", { name: m.toolHistory })).toHaveTextContent(tool);
    expect(screen.queryByRole("region", { name: m.transcript })).toBeNull();
  });

  it("shows gateway work behind speech and ahead of muting", () => {
    voiceSession.setState((s) => ({
      ...s,
      connected: true,
      microphoneMode: "muted",
      turnState: TurnStateTranscribing,
    }));
    render(() => <VoiceOverlay />);
    expect(screen.getByText(m.transcribing)).toBeInTheDocument();

    voiceSession.setState((s) => ({ ...s, turnState: TurnStateThinking }));
    expect(screen.getByText(m.thinking)).toBeInTheDocument();

    voiceSession.setState((s) => ({ ...s, speaking: true }));
    expect(screen.getByText(m.speaking)).toBeInTheDocument();

    voiceSession.setState((s) => ({ ...s, speaking: false, turnState: TurnStateIdle }));
    expect(screen.getByText(m.microphoneFullyMuted, { selector: "span" })).toBeInTheDocument();
  });
});

describe("VoiceOverlay settings", () => {
  it("expands settings from the compact panel and Escape restores focus", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    const trigger = screen.getByRole("button", { name: m.voiceSettings });
    expect(trigger).toHaveAttribute("aria-expanded", "false");
    await user.click(trigger);
    expect(trigger).toHaveAttribute("aria-expanded", "true");
    const input = screen.getByRole("textbox", { name: m.voiceLanguage });
    await user.click(input);
    fireEvent.keyDown(input, { key: "F4" });
    expect(connectMock).not.toHaveBeenCalled();
    await user.keyboard("{Escape}");
    expect(trigger).toHaveAttribute("aria-expanded", "false");
    expect(trigger).toHaveFocus();
  });

  it("keeps settings expanded and disables preferences while connecting", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    voiceSession.setState((s) => ({ ...s, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    expect(allDisabled(chips(m.synthesisModel))).toBe(true);
    expect(screen.getByRole("textbox", { name: m.voiceLanguage })).toBeDisabled();
    expect(screen.getByText(m.endSessionToChange)).toBeInTheDocument();
  });

  it("allows correcting the language after a failed connection", async () => {
    voiceSession.issues.raise(
      "connection",
      voiceProblem("gatewayReported", new RemoteError("invalid voice.language")),
      null,
    );
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    const input = screen.getByRole("textbox", { name: m.voiceLanguage });
    await user.click(input);
    vi.useFakeTimers();
    fireEvent.input(input, { target: { value: "en-GB" } });
    vi.advanceTimersByTime(1000);
    vi.useRealTimers();
    expect(voiceSession.state.languageTag).toBe("en-GB");
    expect(input).toHaveFocus();
    await user.keyboard("{Escape}");
    expect(screen.getByRole("button", { name: m.voiceSettings })).toHaveFocus();
    expect(screen.queryByRole("region", { name: m.voiceSettings })).not.toBeInTheDocument();
  });

  it("uses the edited language when connecting before the debounce expires", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    await user.click(screen.getByRole("textbox"));
    vi.useFakeTimers();
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "fr-CA" } });
    vi.useRealTimers();
    await user.click(screen.getByRole("button", { name: m.connect }));
    expect(voiceSession.state.languageTag).toBe("fr-CA");
    expect(connectMock).toHaveBeenCalledOnce();
  });

  it("keeps invalid language errors visible after close and prevents using the old language", async () => {
    voiceSession.setState((state) => ({
      ...state,
      transcript: [{ kind: "transcript", speaker: "assistant", text: "Ready", final: true }],
    }));
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    await user.click(screen.getByRole("textbox"));
    vi.useFakeTimers();
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "en_US" } });
    vi.useRealTimers();
    await user.click(screen.getByRole("button", { name: m.closeVoiceSettings }));
    expect(screen.queryByRole("region", { name: m.voiceSettings })).toBeNull();
    expect(screen.getByRole("alert")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: m.connect }));
    expect(connectMock).not.toHaveBeenCalled();
    expect(screen.getByRole("textbox")).toHaveFocus();
    await user.clear(screen.getByRole("textbox"));
    await user.type(screen.getByRole("textbox"), "de-DE");
    await user.click(screen.getByRole("button", { name: m.connect }));
    expect(voiceSession.state.languageTag).toBe("de-DE");
    expect(connectMock).toHaveBeenCalledOnce();
  });

  it("returns a dismissed invalid language to the saved one, which Connect then uses", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    await user.type(screen.getByRole("textbox"), "_invalid");
    await user.click(screen.getByRole("button", { name: m.closeVoiceSettings }));
    expect(screen.getByRole("alert")).toHaveTextContent(m.languageTagInvalid);
    await user.click(screen.getByRole("button", { name: m.dismissErrors }));
    expect(screen.queryByRole("alert")).toBeNull();
    expect(screen.getByRole("textbox", { hidden: true })).toHaveValue("en-US");
    await user.click(screen.getByRole("button", { name: m.connect }));
    expect(connectMock).toHaveBeenCalledOnce();
    expect(voiceSession.state.languageTag).toBe("en-US");
  });

  it("starts with the saved language when only a host settings view holds a failed draft", async () => {
    const user = userEvent.setup();
    render(() => (
      <>
        <VoiceSettings />
        <VoiceOverlay />
      </>
    ));
    const host = screen.getByRole("textbox");
    await user.type(host, "_invalid");
    await user.click(screen.getByRole("button", { name: m.connect }));
    expect(host).toHaveAttribute("aria-invalid", "true");
    expect(connectMock).toHaveBeenCalledOnce();
    expect(voiceSession.state.languageTag).toBe("en-US");
  });

  it("keeps an invalid language blocked after a successful voice mode change", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    await user.type(screen.getByRole("textbox"), "_invalid");
    await user.click(chip(chips(m.synthesisModel), "browser"));
    expect(checkedValue(chips(m.synthesisModel))).toBe("browser");
    expect(screen.getByRole("textbox")).toHaveAttribute("aria-invalid", "true");
    expect(screen.getByRole("alert")).toHaveTextContent(m.languageTagInvalid);
    await user.click(screen.getByRole("button", { name: m.connect }));
    expect(connectMock).not.toHaveBeenCalled();
    expect(screen.getByRole("textbox")).toHaveFocus();
  });

  it("allows connecting with the saved mode after a mode persistence failure", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.voiceSettings }));
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      await user.click(chip(chips(m.synthesisModel), "browser"));
      expect(screen.getByRole("alert")).toHaveTextContent(`${m.saveFailed} ${m.errorStorage}`);
      expect(screen.getByRole("textbox")).toHaveAttribute("aria-invalid", "false");
      await user.click(screen.getByRole("button", { name: m.connect }));
      expect(connectMock).toHaveBeenCalledOnce();
      expect(voiceSession.state.speechInput).toBe("gateway");
    } finally {
      save.mockRestore();
    }
  });

  it("closes settings with the close button, restores focus, and finishes pending saves", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    const trigger = screen.getByRole("button", { name: m.voiceSettings });
    await user.click(trigger);
    vi.useFakeTimers();
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "fr-CA" } });
    fireEvent.click(screen.getByRole("button", { name: m.closeVoiceSettings }));
    expect(screen.queryByRole("region", { name: m.voiceSettings })).toBeNull();
    expect(trigger).toHaveAttribute("aria-expanded", "false");
    expect(trigger).toHaveFocus();
    vi.advanceTimersByTime(1000);
    expect(localStorage.getItem("gomode.voiceLanguage")).toBe("fr-CA");
  });
});

describe("VoiceOverlay connection", () => {
  it("does not revive a pending start when its runtime permission is revoked and restored", async () => {
    const [allowed, setAllowed] = createSignal(true);
    render(() => <VoiceOverlay canStart={allowed} />);
    const enumeration = deferred<void>();
    enumerateDevicesMock.mockReturnValueOnce(enumeration.promise);
    fireEvent.click(screen.getByRole("button", { name: m.connect }));
    setAllowed(false);
    setAllowed(true);
    enumeration.resolve();
    await enumeration.promise;
    expect(connectMock).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: m.connect }));
    await waitFor(() => expect(connectMock).toHaveBeenCalledOnce());
  });

  it("lets only the latest Connect action continue after device enumeration", async () => {
    render(() => <VoiceOverlay />);
    const first = deferred<void>();
    const second = deferred<void>();
    enumerateDevicesMock.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
    const button = screen.getByRole("button", { name: m.connect });
    fireEvent.click(button);
    fireEvent.click(button);
    try {
      first.resolve();
      await first.promise;
      expect(connectMock).not.toHaveBeenCalled();
      second.resolve();
      await second.promise;
      expect(connectMock).toHaveBeenCalledOnce();
    } finally {
      first.resolve();
      second.resolve();
      await Promise.all([first.promise, second.promise]);
    }
  });

  it("does not start a changed voice mode from an older pending Connect action", async () => {
    render(() => <VoiceOverlay />);
    const enumeration = deferred<void>();
    enumerateDevicesMock.mockReturnValueOnce(enumeration.promise);
    fireEvent.click(screen.getByRole("button", { name: m.connect }));
    voiceSession.setState((state) => ({ ...state, speechInput: "client", speechOutput: "client" }));
    enumeration.resolve();
    await enumeration.promise;
    expect(connectMock).not.toHaveBeenCalled();
  });

  it("cannot revive a pending Connect action after an explicit cancel", async () => {
    render(() => <VoiceOverlay />);
    const enumeration = deferred<void>();
    enumerateDevicesMock.mockReturnValueOnce(enumeration.promise);
    fireEvent.click(screen.getByRole("button", { name: m.connect }));
    voiceSession.setState((state) => ({ ...state, connectStatus: { key: "waitingForServer", detail: null } }));
    fireEvent.click(screen.getByRole("button", { name: m.cancelConnection }));
    expect(disconnectMock).toHaveBeenCalledOnce();
    enumeration.resolve();
    await enumeration.promise;
    expect(connectMock).not.toHaveBeenCalled();
  });

  it("calls connect() on mic button click", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.click(screen.getByRole("button", { name: m.connect }));
    expect(connectMock).toHaveBeenCalledOnce();
  });

  it("unlocks chime audio before asynchronous device enumeration", async () => {
    let finishEnumeration: () => void = () => {
      throw new Error("Device enumeration did not start");
    };
    enumerateDevicesMock.mockResolvedValueOnce();
    enumerateDevicesMock.mockImplementationOnce(
      () =>
        new Promise<void>((resolve) => {
          finishEnumeration = resolve;
        }),
    );
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);

    const click = user.click(screen.getByRole("button", { name: m.connect }));
    await waitFor(() => expect(prepareAudioMock).toHaveBeenCalledOnce());

    expect(enumerateDevicesMock).toHaveBeenCalledTimes(2);
    expect(connectMock).not.toHaveBeenCalled();
    finishEnumeration();
    await click;
    expect(connectMock).toHaveBeenCalledOnce();
  });

  it("starts voice mode when F4 is pressed", async () => {
    const user = userEvent.setup();
    render(() => <VoiceOverlay />);
    await user.keyboard("{F4}");
    expect(connectMock).toHaveBeenCalledOnce();
  });

  it("starts voice mode with F4 while an editor is focused", async () => {
    const user = userEvent.setup();
    render(() => (
      <>
        <input aria-label="Prompt" />
        <VoiceOverlay />
      </>
    ));
    await user.click(screen.getByRole("textbox", { name: "Prompt" }));
    await user.keyboard("{F4}");
    expect(connectMock).toHaveBeenCalledOnce();
  });

  it("stops voice mode when F4 is pressed while connected", async () => {
    voiceSession.setState((s) => ({ ...s, connected: true }));
    render(() => <VoiceOverlay />);
    fireEvent.keyDown(document, { key: "F4" });
    await waitFor(() => expect(voiceSession.state.connected).toBe(false));
    expect(disconnectMock).toHaveBeenCalledOnce();
    expect(connectMock).not.toHaveBeenCalled();
  });

  it("words each connection step from the host catalog, with the gateway's own text under it", () => {
    voiceSession.setState((s) => ({ ...s, connectStatus: { key: "settingUpBrowserSpeech", detail: null } }));
    render(() => <VoiceOverlay messages={() => frenchVoiceMessages} />);
    expect(screen.getByText(frenchVoiceMessages.settingUpBrowserSpeech)).toBeInTheDocument();

    voiceSession.setState((s) => ({
      ...s,
      connectStatus: { key: "waitingForServer", detail: "Server is starting voice models…" },
    }));
    expect(screen.getByText(frenchVoiceMessages.waitingForServer)).toBeInTheDocument();
    expect(screen.getByText("Server is starting voice models…")).toBeInTheDocument();
    expect(screen.queryByText(frenchVoiceMessages.settingUpBrowserSpeech)).toBeNull();
  });

  it("localizes reconnect status and a problem's sentence and cause, keeping a local exception's text in the details", () => {
    const messages: VoiceMessages = { ...defaultVoiceMessages, reconnecting: "Reconnexion…" };
    voiceSession.setState((s) => ({
      ...s,
      connectStatus: { key: "reconnecting", detail: null },
    }));
    const [catalog, setCatalog] = createSignal(messages);
    render(() => <VoiceOverlay messages={catalog} />);
    expect(screen.getByText("Reconnexion…")).toBeInTheDocument();
    expect(screen.queryByText(/ICE failed/)).toBeNull();

    voiceSession.setState((s) => ({ ...s, connectStatus: null }));
    voiceSession.issues.raise("connection", voiceProblem("connectionFailed", new Error("Bearer secret-token")), null);
    expect(screen.getByRole("alert")).toHaveTextContent(`${m.connectionFailed} ${m.errorUnexpected}`);
    setCatalog(frenchVoiceMessages);
    expect(screen.getByRole("alert")).toHaveTextContent(
      `${frenchVoiceMessages.connectionFailed} ${frenchVoiceMessages.errorUnexpected}`,
    );
    expect(screen.getByText("Error: Bearer secret-token").closest("details")?.open).toBe(false);
    fireEvent.click(screen.getByRole("button", { name: frenchVoiceMessages.dismissErrors }));
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("updates a plain reactive messages prop when the host language changes", () => {
    const [messages, setMessages] = createSignal<VoiceMessages>(defaultVoiceMessages);
    render(() => <VoiceOverlay messages={messages()} />);
    expect(screen.getByRole("button", { name: m.connect })).toBeInTheDocument();

    setMessages({ ...defaultVoiceMessages, connect: "Connecter la voix", voiceAssistant: "Assistant vocal" });
    expect(screen.getByRole("button", { name: "Connecter la voix" })).toBeInTheDocument();
    expect(screen.getByRole("region", { name: "Assistant vocal" })).toBeInTheDocument();
  });
});

describe("VoiceOverlay notifications", () => {
  it("suppresses notifications for the whole active voice mode", async () => {
    render(() => <VoiceOverlay />);
    await waitFor(() => expect(setVoiceActiveMock).toHaveBeenLastCalledWith(false));

    voiceSession.setState((s) => ({ ...s, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    await waitFor(() => expect(setVoiceActiveMock).toHaveBeenLastCalledWith(true));

    voiceSession.setState((s) => ({ ...s, connectStatus: null, connected: true }));
    await waitFor(() => expect(setVoiceActiveMock).toHaveBeenLastCalledWith(true));

    voiceSession.setState((s) => ({ ...s, connected: false }));
    await waitFor(() => expect(setVoiceActiveMock).toHaveBeenLastCalledWith(false));
  });

  it("clears notification suppression when unmounted", async () => {
    const view = render(() => <VoiceOverlay />);
    voiceSession.setState((s) => ({ ...s, connected: true }));
    await waitFor(() => expect(setVoiceActiveMock).toHaveBeenLastCalledWith(true));

    view.unmount();
    await waitFor(() => expect(setVoiceActiveMock).toHaveBeenLastCalledWith(false));
  });
});

// shownCount formats a count in the host locale as getByText sees it: the
// default normalizer collapses the no-break spaces some locales group with.
const shownCount = (value: number) => value.toLocaleString().replace(/\s+/g, " ");

it("discloses reported usage after disconnect with zero distinct from unavailable", async () => {
  voiceSession.issues.raise("connection", problem("gatewayUnreachable"), null);
  voiceSession.setState((state) => ({
    ...state,
    transcript: [
      { kind: "transcript", speaker: "user", text: "Hello", final: true },
      { kind: "reasoning", speaker: "assistant", text: "Consider the request", final: true, responseID: "a" },
      {
        kind: "transcript",
        speaker: "assistant",
        text: "Ready",
        final: true,
        responseID: "a",
        responseUsage: { inputTokens: 234, outputTokens: 0, cachedTokens: 0 },
      },
      {
        kind: "transcript",
        speaker: "assistant",
        text: "Unknown input",
        final: true,
        responseID: "b",
        responseUsage: { outputTokens: 12 },
      },
    ],
    usage: {
      totals: { inputTokens: 1234, outputTokens: 0, cachedTokens: 128 },
      latest: {
        kind: "session.usage",
        sessionID: "one",
        provider: "test",
        model: "model",
        contextTokens: 2048,
        contextWindow: 8192,
        totals: { inputTokens: 1234, outputTokens: 0, cachedTokens: 128 },
        lastResponse: { inputTokens: 234, outputTokens: 0, cachedTokens: 0 },
      },
    },
  }));
  render(() => <VoiceOverlay />);
  const user = userEvent.setup();
  await user.click(screen.getByRole("button", { name: m.showTranscript }));
  const settings = screen.getByRole("button", { name: m.voiceSettings });
  await user.click(settings);
  const toggle = screen.getByRole("switch", { name: m.showUsageStats });
  expect(toggle).not.toBeChecked();
  await user.click(toggle);
  expect(localStorage.getItem("gomode.voiceUsageStats")).toBe("on");
  expect(within(screen.getByRole("region", { name: m.usage })).getByText(shownCount(1234))).toBeVisible();
  await user.click(screen.getByRole("button", { name: m.closeVoiceSettings }));
  const table = screen.getByRole("region", { name: m.usage });
  expect(within(table).getByText(shownCount(1234))).toBeVisible();
  expect(within(table).getByText("0")).toBeVisible();
  expect(within(table).getByText("128")).toBeVisible();
  expect(
    within(table)
      .getByRole("img", { name: `Input tokens: ${(1234).toLocaleString()}` })
      .querySelector('[data-icon="arrowUpward"]'),
  ).not.toBeNull();
  expect(
    within(table).getByRole("img", { name: "Cached input tokens: 128" }).querySelector('[data-icon="cached"]'),
  ).not.toBeNull();
  expect(
    within(table)
      .getByRole("img", { name: `Context tokens: ${(2048).toLocaleString()} / ${(8192).toLocaleString()}` })
      .querySelector('[data-icon="dataUsage"]'),
  ).not.toBeNull();
  const inputMetric = screen.getByRole("img", { name: "Input tokens: 234" });
  expect(inputMetric).toBeVisible();
  expect(
    within(screen.getByRole("region", { name: m.transcript })).getByRole("img", { name: "Output tokens: 0" }),
  ).toBeVisible();
  expect(screen.getByRole("img", { name: "Cached input tokens: 0" })).toBeVisible();
  expect(screen.getByRole("img", { name: "Input tokens: Not reported" })).toHaveTextContent("—");
  expect(inputMetric.parentElement?.parentElement).toHaveTextContent(`${m.assistant} Ready`);
  inputMetric.focus();
  voiceSession.setState((state) => ({
    ...state,
    transcript: state.transcript.map((entry) =>
      entry.responseID === "a" && entry.kind === "transcript"
        ? { ...entry, text: "Ready now", responseUsage: { inputTokens: 235, outputTokens: 0, cachedTokens: 0 } }
        : entry,
    ),
  }));
  expect(screen.getByRole("img", { name: "Input tokens: 235" })).toBe(inputMetric);
  expect(inputMetric).toHaveFocus();
  expect(screen.getByText("Input tokens: 235")).toBeVisible();
  expect(screen.getByRole("region", { name: m.transcript })).not.toContainElement(
    screen.getByText("Input tokens: 235"),
  );
  await user.keyboard("{Escape}");
  expect(screen.queryByText("Input tokens: 235")).toBeNull();
  expect(screen.getByText("test · model")).toBeVisible();
  await user.click(settings);
  await user.click(toggle);
  await user.keyboard("{Escape}");
  expect(screen.queryByRole("region", { name: m.usage })).toBeNull();
  expect(screen.queryByRole("img", { name: "Input tokens: 235" })).toBeNull();
  expect(voiceSession.state.usage?.totals.inputTokens).toBe(1234);
  await user.click(settings);
  expect(toggle).not.toBeChecked();
  await user.click(toggle);
  await user.keyboard("{Escape}");
  expect(within(screen.getByRole("region", { name: m.usage })).getByText(shownCount(1234))).toBeVisible();
  voiceSession.issues.resolve("connection");
  voiceSession.setState((state) => ({ ...state, usage: null, connected: true }));
  expect(within(screen.getByRole("region", { name: m.usage })).getByText(m.usageNotReported)).toBeVisible();
  // A provider that bills by time reports session seconds without token counts.
  const seconds = "30:34";
  voiceSession.setState((state) => ({
    ...state,
    usage: {
      totals: { sessionSeconds: 1834.6 },
      latest: {
        kind: "session.usage",
        sessionID: "two",
        provider: "test",
        model: "model",
        totals: { sessionSeconds: 1834.6 },
      },
    },
  }));
  const usage = screen.getByRole("region", { name: m.usage });
  expect(within(usage).getByRole("img", { name: `${m.usageSessionTime}: ${seconds}` })).toHaveTextContent(seconds);
  expect(within(usage).queryByText(m.usageNotReported)).toBeNull();
  expect(within(usage).queryByRole("img", { name: /^Input tokens/ })).toBeNull();
});

it("observes transcript reflow when the first response arrives after connecting", async () => {
  const observe = vi.spyOn(ResizeObserver.prototype, "observe");
  try {
    voiceSession.setState((state) => ({ ...state, connected: true }));
    render(() => <VoiceOverlay />);
    expect(screen.queryByRole("region", { name: m.transcript })).toBeNull();
    voiceSession.setState((state) => ({
      ...state,
      transcript: [{ kind: "transcript", speaker: "assistant", text: "Ready", final: true }],
    }));
    const transcript = await screen.findByRole("region", { name: m.transcript });
    expect(observe).toHaveBeenCalledWith(transcript);
    expect(transcript).toBeVisible();
  } finally {
    observe.mockRestore();
  }
});

it("follows old-row usage layout updates while preserving manual transcript scroll", async () => {
  voiceSession.setState((state) => ({
    ...state,
    connected: true,
    showUsageStats: true,
    transcript: [
      { kind: "transcript", speaker: "assistant", text: "Earlier", final: true, responseID: "a" },
      { kind: "transcript", speaker: "user", text: "Later", final: true },
    ],
  }));
  render(() => <VoiceOverlay />);
  const transcript = screen.getByRole("region", { name: m.transcript });
  Object.defineProperties(transcript, {
    scrollHeight: { configurable: true, value: 1000 },
    clientHeight: { configurable: true, value: 100 },
  });
  const correctUsage = (inputTokens: number) =>
    voiceSession.setState((state) => ({
      ...state,
      transcript: state.transcript.map((entry) =>
        entry.responseID === "a" ? { ...entry, responseUsage: { inputTokens, outputTokens: 0 } } : entry,
      ),
    }));
  correctUsage(10);
  await waitFor(() => expect(transcript.scrollTop).toBe(1000));
  transcript.scrollTop = 400;
  fireEvent.scroll(transcript);
  correctUsage(11);
  await Promise.resolve();
  expect(transcript.scrollTop).toBe(400);
  transcript.scrollTop = 900;
  fireEvent.scroll(transcript);
  correctUsage(12);
  await waitFor(() => expect(transcript.scrollTop).toBe(1000));
});

it("keeps the close control outside the scrolling transcript when interim rows are recreated", async () => {
  const entry = { kind: "transcript" as const, speaker: "user" as const, text: "Interim", final: false };
  voiceSession.setState((state) => ({ ...state, connected: true, transcript: [entry, entry] }));
  render(() => <VoiceOverlay />);
  const log = screen.getByRole("region", { name: m.transcript });
  const close = screen.getByRole("button", { name: m.hideTranscript });
  expect(log).not.toContainElement(close);
  close.focus();
  const old = log.querySelectorAll("[class*='transcriptEntry']")[1];
  voiceSession.setState((state) => ({ ...state, transcript: [entry] }));
  voiceSession.setState((state) => ({ ...state, transcript: [entry, entry] }));
  expect(log.querySelectorAll("[class*='transcriptEntry']")[1]).not.toBe(old);
  expect(close).toHaveFocus();
  await userEvent.click(close);
  expect(log).not.toBeInTheDocument();
  expect(screen.getByRole("button", { name: m.showTranscript })).toHaveFocus();
});
