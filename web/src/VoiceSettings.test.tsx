// Tests saved browser voice preferences and platform availability in shared settings.

import { afterEach, beforeEach, describe, it } from "node:test";
import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { createSignal } from "solid-js";
import { FakeAudioContext } from "../tests/thinking-audio";
import userEvent from "@testing-library/user-event";
import { expect, vi } from "../tests/expect";
import { createVoiceSession } from "../tests/voice-session";
import { fakeSynthesis, installBrowserSpeech } from "../tests/browser-speech";
import { allDisabled, checkedValue, chip, chips } from "../tests/chips";
import VoiceSettings from "./VoiceSettings";
import { voiceSession } from "./VoiceSession";
import { defaultVoiceMessages as m } from "./VoiceMessages";

vi.spyOn(voiceSession, "loadVoiceChoices").mockResolvedValue();

let restore: () => void;
beforeEach(() => {
  localStorage.clear();
  restore = installBrowserSpeech("Chrome desktop");
  voiceSession.issues.resolve(...voiceSession.issues.list().map((issue) => issue.key));
  voiceSession.setState((s) => ({
    ...s,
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
    choiceIDs: { text: "chat", webrtc: "chat" },
    speechModels: {
      input: [{ id: "whisper", label: "Whisper" }],
      output: [{ id: "kokoro", label: "Kokoro" }],
    },
    speechModelIDs: { input: "whisper", output: "kokoro" },
    choicesStatus: "ready",
    voiceName: null,
    browserVoiceURI: "",
    browserSpeechRate: 1,
    voiceStatus: "idle",
    speechInput: "gateway",
    speechOutput: "gateway",
    languageTag: "en-US",
    connected: false,
    showUsageStats: false,
    connectStatus: null,
  }));
});
afterEach(() => {
  vi.useRealTimers();
  restore();
  vi.unstubAllGlobals();
});

describe("VoiceSettings", () => {
  it("saves browser speaking speed, restores it after reload, and locks it during a session", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    expect(screen.queryByRole("combobox", { name: m.speakingSpeed })).not.toBeInTheDocument();
    await user.click(chip(chips(m.synthesisModel), "browser"));
    const speed = screen.getByRole("combobox", { name: m.speakingSpeed });
    expect(speed).toHaveValue("1");
    await user.selectOptions(speed, "1.5");
    expect(localStorage.getItem("gomode.browserSpeechRate")).toBe("1.5");
    expect(createVoiceSession().state.browserSpeechRate).toBe(1.5);
    voiceSession.setState((s) => ({ ...s, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    expect(speed).toBeDisabled();
    expect(() => voiceSession.selectBrowserSpeechRate(2)).toThrow("End the session");
  });

  it("keeps the saved speaking speed when storage fails", async () => {
    const user = userEvent.setup();
    voiceSession.selectSpeechInput("client");
    voiceSession.selectSpeechOutput("client");
    render(() => <VoiceSettings />);
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      const speed = screen.getByRole("combobox", { name: m.speakingSpeed });
      await user.selectOptions(speed, "1.5");
      expect(speed).toHaveValue("1");
      expect(voiceSession.state.browserSpeechRate).toBe(1);
      expect(speed).toHaveAccessibleDescription(`${m.saveFailed} ${m.errorStorage}`);
    } finally {
      save.mockRestore();
    }
  });

  it("rejects invalid speaking speeds and recovers an invalid stored preference", () => {
    for (const rate of [0, 10, Number.NaN, Infinity])
      expect(() => voiceSession.selectBrowserSpeechRate(rate)).toThrow("speaking speed");
    localStorage.setItem("gomode.browserSpeechRate", "NaN");
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    expect(createVoiceSession().state.browserSpeechRate).toBe(1);
    expect(warn).toHaveBeenCalledOnce();
  });

  it("loads browser voices asynchronously, saves a selection, and retains it across settings mounts", async () => {
    const user = userEvent.setup();
    voiceSession.selectSpeechInput("client");
    voiceSession.selectSpeechOutput("client");
    const view = render(() => <VoiceSettings />);
    const select = screen.getByRole("combobox", { name: m.speakingVoice });
    expect(select).toHaveValue("");
    fakeSynthesis.voices = [{ name: "Samantha", lang: "en-US", voiceURI: "samantha" } as SpeechSynthesisVoice];
    fakeSynthesis.dispatchEvent(new Event("voiceschanged"));
    await user.selectOptions(select, "samantha");
    expect(localStorage.getItem("gomode.browserVoiceURI")).toBe("samantha");
    expect(voiceSession.state.browserVoiceURI).toBe("samantha");
    expect(createVoiceSession().state.browserVoiceURI).toBe("samantha");
    view.unmount();
    render(() => <VoiceSettings />);
    expect(screen.getByRole("combobox", { name: m.speakingVoice })).toHaveValue("samantha");
    // Browsers return new voice objects from every getVoices() call.
    fakeSynthesis.voices = fakeSynthesis.voices.map((voice) => ({ ...voice }) as SpeechSynthesisVoice);
    fakeSynthesis.dispatchEvent(new Event("voiceschanged"));
    expect(screen.getByRole("combobox", { name: m.speakingVoice })).toHaveValue("samantha");
    await user.click(chip(chips(m.synthesisModel), "model:kokoro"));
    await user.click(chip(chips(m.synthesisModel), "browser"));
    expect(screen.getByRole("combobox", { name: m.speakingVoice })).toHaveValue("samantha");
    voiceSession.setState((s) => ({ ...s, connected: true }));
    expect(screen.getByRole("combobox", { name: m.speakingVoice })).toBeDisabled();
  });

  it("filters browser voices by base language across regions and catalog updates", async () => {
    voiceSession.selectSpeechOutput("client");
    fakeSynthesis.voices = [
      { name: "US English", lang: "en-US", voiceURI: "english-us" },
      { name: "UK English", lang: "en-GB", voiceURI: "english-uk" },
      { name: "French", lang: "fr-FR", voiceURI: "french" },
    ] as SpeechSynthesisVoice[];
    render(() => <VoiceSettings />);
    const user = userEvent.setup();
    const voices = () => screen.getByRole("combobox", { name: m.speakingVoice });
    expect(screen.getByRole("option", { name: "US English (en-US)" })).toBeInTheDocument();
    expect(screen.getByRole("option", { name: "UK English (en-GB)" })).toBeInTheDocument();
    expect(screen.queryByRole("option", { name: "French (fr-FR)" })).toBeNull();
    expect(() => voiceSession.selectBrowserVoice("french")).toThrow("available speaking voice");
    await user.selectOptions(voices(), "english-uk");
    voiceSession.selectLanguage("en-AU");
    expect(voices()).toHaveValue("english-uk");
    fakeSynthesis.voices.push({
      name: "Canadian English",
      lang: "EN-CA",
      voiceURI: "english-ca",
    } as SpeechSynthesisVoice);
    fakeSynthesis.dispatchEvent(new Event("voiceschanged"));
    expect(screen.getByRole("option", { name: "Canadian English (EN-CA)" })).toBeInTheDocument();
    voiceSession.selectLanguage("fr-CA");
    expect(screen.queryByRole("option", { name: "US English (en-US)" })).toBeNull();
    expect(screen.queryByRole("option", { name: "UK English (en-GB)" })).toBeNull();
    expect(screen.getByRole("option", { name: "French (fr-FR)" })).toBeInTheDocument();
    await waitFor(() => expect(voices()).toHaveValue(""));
    await user.selectOptions(voices(), "french");
    expect(voiceSession.state.browserVoiceURI).toBe("french");
  });

  it("shows the browser default for a saved browser voice the browser does not offer", async () => {
    const user = userEvent.setup();
    voiceSession.selectSpeechInput("client");
    voiceSession.selectSpeechOutput("client");
    const first = { name: "First", lang: "en-US", voiceURI: "first" } as SpeechSynthesisVoice;
    const selected = { name: "Selected", lang: "en-US", voiceURI: "selected" } as SpeechSynthesisVoice;
    fakeSynthesis.voices = [first, selected];
    render(() => <VoiceSettings />);
    const select = screen.getByRole("combobox", { name: m.speakingVoice });
    await user.selectOptions(select, "selected");
    for (const voices of [[first], [], [first, selected]]) {
      fakeSynthesis.voices = voices;
      fakeSynthesis.dispatchEvent(new Event("voiceschanged"));
      await waitFor(() => expect(select).toHaveValue(voices.includes(selected) ? "selected" : ""));
      expect(voiceSession.state.browserVoiceURI).toBe("selected");
    }
  });

  it("restores the browser voice selection if saving fails", async () => {
    const user = userEvent.setup();
    voiceSession.selectSpeechInput("client");
    voiceSession.selectSpeechOutput("client");
    fakeSynthesis.voices = [{ name: "Samantha", lang: "en-US", voiceURI: "samantha" } as SpeechSynthesisVoice];
    render(() => <VoiceSettings />);
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      const select = screen.getByRole("combobox", { name: m.speakingVoice });
      await user.selectOptions(select, "samantha");
      expect(select).toHaveValue("");
      expect(voiceSession.state.browserVoiceURI).toBe("");
      expect(select).toHaveAccessibleDescription(`${m.saveFailed} ${m.errorStorage}`);
    } finally {
      save.mockRestore();
    }
  });

  it("stops the music preview when credits collapse, settings hide, or a voice session starts", async () => {
    FakeAudioContext.instances = [];
    vi.stubGlobal("AudioContext", FakeAudioContext);
    const user = userEvent.setup();
    const [visible, setVisible] = createSignal(true);
    const view = render(() => <VoiceSettings visible={visible()} />);
    await user.click(screen.getByText(m.credits, { exact: true }));
    await user.click(await screen.findByRole("button", { name: m.playMusicLabel }));
    expect(screen.getByRole("button", { name: m.stopMusicLabel })).toBeEnabled();
    const first = FakeAudioContext.instances[0];
    if (!first) throw new Error("Preview did not create an audio context");
    await user.click(screen.getByText(m.credits, { exact: true }));
    await waitFor(() => expect(first.close).toHaveBeenCalledOnce());
    await user.click(screen.getByText(m.credits, { exact: true }));
    await user.click(await screen.findByRole("button", { name: m.playMusicLabel }));
    setVisible(false);
    expect(screen.getByRole("button", { name: m.playMusicLabel })).toBeDisabled();
    setVisible(true);
    await user.click(screen.getByRole("button", { name: m.playMusicLabel }));
    voiceSession.setState((s) => ({ ...s, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    expect(screen.getByRole("button", { name: m.playMusicLabel })).toBeDisabled();
    voiceSession.setState((s) => ({ ...s, connectStatus: null }));
    expect(screen.getByRole("button", { name: m.playMusicLabel })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: m.playMusicLabel }));
    const last = FakeAudioContext.instances.at(-1);
    view.unmount();
    expect(last?.close).toHaveBeenCalledOnce();
  });

  it("keeps Play available after a playback failure", async () => {
    vi.stubGlobal(
      "AudioContext",
      class {
        constructor() {
          throw new Error("Unavailable");
        }
      },
    );
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    await user.click(screen.getByText(m.credits, { exact: true }));
    await user.click(await screen.findByRole("button", { name: m.playMusicLabel }));
    expect(screen.getByText(m.musicPlaybackError)).toBeVisible();
    expect(screen.getByRole("button", { name: m.playMusicLabel })).toBeEnabled();
    expect(warn).toHaveBeenCalledExactlyOnceWith("Could not play thinking audio", expect.any(Error));
  });
  it("saves recognition and speech output independently and locks both during sessions", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    const input = chips(m.recognition);
    const output = chips(m.synthesisModel);
    expect(input).not.toHaveAttribute("aria-describedby");
    expect(screen.queryByText(/vendor’s cloud/)).not.toBeInTheDocument();
    await user.click(chip(output, "browser"));
    expect(voiceSession.speech).toEqual({ input: "gateway", output: "client" });
    expect(JSON.parse(localStorage.getItem(`gomode.voiceSetup.${window.location.origin}`) ?? "null")).toMatchObject({
      partsInput: "gateway",
      partsOutput: "client",
    });
    await user.click(chip(input, "browser"));
    expect(voiceSession.speech).toEqual({ input: "client", output: "client" });
    expect(input).toHaveAccessibleDescription(/vendor’s cloud/);
    voiceSession.setState((s) => ({ ...s, connected: true }));
    expect(allDisabled(input)).toBe(true);
    expect(allDisabled(output)).toBe(true);
  });

  it("saves speech output off as client output that plays nothing", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    await user.click(chip(chips(m.synthesisModel), "off"));
    expect(voiceSession.speech).toEqual({ input: "gateway", output: "client" });
    expect(voiceSession.state.speechOff).toBe(true);
    expect(chips(m.synthesisModel)).toHaveAccessibleDescription(m.speechOffHint);
    expect(JSON.parse(localStorage.getItem(`gomode.voiceSetup.${window.location.origin}`) ?? "null")).toMatchObject({
      partsOutput: "off",
    });
    expect(createVoiceSession().state.speechOff).toBe(true);
    await user.click(chip(chips(m.synthesisModel), "browser"));
    expect(voiceSession.state.speechOff).toBe(false);
  });

  it("migrates saved browser and cloud modes while preserving independent overrides", () => {
    for (const [mode, location] of [
      ["browser", "client"],
      ["cloud", "gateway"],
    ]) {
      localStorage.setItem("gomode.voiceMode", mode!);
      expect(createVoiceSession().speech).toEqual({ input: location, output: location });
    }
    localStorage.setItem("gomode.voiceMode", "browser");
    localStorage.setItem("gomode.voiceInput", "gateway");
    expect(createVoiceSession().speech).toEqual({ input: "gateway", output: "client" });
  });

  it("explains locked voice controls once while display switches stay editable", () => {
    render(() => <VoiceSettings />);
    const notice = m.endSessionToChange;
    expect(screen.queryByText(notice)).toBeNull();
    voiceSession.setState((s) => ({ ...s, connected: true }));
    expect(screen.getAllByText(notice)).toHaveLength(1);
    for (const radio of screen.getAllByRole("radio")) expect(radio).toBeDisabled();
    for (const select of screen.queryAllByRole("combobox")) expect(select).toBeDisabled();
    expect(screen.getByRole("textbox", { name: m.voiceLanguage })).toBeDisabled();
    for (const toggle of screen.getAllByRole("switch")) expect(toggle).toBeEnabled();
    expect(screen.getByRole("heading", { name: m.voiceSection })).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: m.displaySection })).toBeInTheDocument();
  });

  it("toggles a display switch from anywhere on its row", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    await user.click(screen.getByText(m.showUsageStats));
    expect(screen.getByRole("switch", { name: m.showUsageStats })).toBeChecked();
    expect(voiceSession.state.showUsageStats).toBe(true);
  });

  it("shows assistant reasoning only after the operator enables it", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    const toggle = screen.getByRole("switch", { name: m.showReasoning });
    expect(toggle).not.toBeChecked();
    await user.click(toggle);
    expect(toggle).toBeChecked();
    expect(voiceSession.state.showReasoning).toBe(true);
    expect(localStorage.getItem("gomode.voiceReasoning")).toBe("on");
    voiceSession.setState((s) => ({ ...s, connected: true, connectStatus: null }));
    expect(toggle).toBeEnabled();
    await user.click(toggle);
    expect(voiceSession.state.showReasoning).toBe(false);
  });

  it("saves usage visibility and keeps it editable during a call", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    const toggle = screen.getByRole("switch", { name: m.showUsageStats });
    expect(toggle).not.toBeChecked();
    await user.click(toggle);
    expect(toggle).toBeChecked();
    expect(voiceSession.state.showUsageStats).toBe(true);
    expect(localStorage.getItem("gomode.voiceUsageStats")).toBe("on");
    voiceSession.setState((s) => ({ ...s, connected: true, connectStatus: null }));
    expect(toggle).toBeEnabled();
    await user.click(toggle);
    expect(voiceSession.state.showUsageStats).toBe(false);
  });

  it("follows another settings view's saved language without overwriting a draft", async () => {
    const user = userEvent.setup();
    render(() => (
      <>
        <VoiceSettings />
        <VoiceSettings />
      </>
    ));
    const inputs = screen.getAllByRole("textbox");
    voiceSession.selectLanguage("fr-CA");
    expect(inputs[0]).toHaveValue("fr-CA");
    expect(inputs[1]).toHaveValue("fr-CA");
    const second = inputs[1];
    if (!second) throw new Error("second settings view has no textbox");
    await user.clear(second);
    await user.type(second, "de-DE");
    voiceSession.selectLanguage("en-GB");
    expect(inputs[0]).toHaveValue("en-GB");
    expect(inputs[1]).toHaveValue("de-DE");
  });

  it("keeps a failed language draft and its dismissal to the view that raised it", () => {
    vi.useFakeTimers();
    render(() => (
      <>
        <VoiceSettings />
        <VoiceSettings />
      </>
    ));
    const [host, other] = screen.getAllByRole("textbox");
    if (!host || !other) throw new Error("two settings views need two textboxes");
    fireEvent.input(host, { target: { value: "en_US" } });
    fireEvent.blur(host);
    vi.advanceTimersByTime(0);
    expect(host).toHaveAttribute("aria-invalid", "true");
    expect(other).toHaveValue("en-US");
    expect(other).toHaveAttribute("aria-invalid", "false");
    expect(screen.getAllByRole("alert")).toHaveLength(1);
    // Editing the other view neither clears nor reverts the failed draft.
    fireEvent.input(other, { target: { value: "en-G" } });
    expect(host).toHaveValue("en_US");
    expect(voiceSession.issues.problem("save.languageTag")?.action).toBe("languageTagInvalid");
    // Dismissal reverts only the view whose draft failed.
    voiceSession.issues.resolve("save.languageTag");
    expect(host).toHaveValue("en-US");
    expect(other).toHaveValue("en-G");
  });

  it("saves one second after the last edit and normalizes the language", () => {
    vi.useFakeTimers();
    render(() => <VoiceSettings />);
    const input = screen.getByRole("textbox");
    fireEvent.input(input, { target: { value: "fr" } });
    vi.advanceTimersByTime(900);
    fireEvent.input(input, { target: { value: "fr-ca" } });
    vi.advanceTimersByTime(999);
    expect(voiceSession.state.languageTag).toBe("en-US");
    expect(localStorage.getItem("gomode.voiceLanguage")).toBeNull();
    vi.advanceTimersByTime(1);
    expect(voiceSession.state.languageTag).toBe("fr-CA");
    expect(localStorage.getItem("gomode.voiceLanguage")).toBe("fr-CA");
    expect(input).toHaveValue("fr-CA");
  });

  it("flushes the language on blur before the debounce expires", () => {
    vi.useFakeTimers();
    render(() => <VoiceSettings />);
    const input = screen.getByRole("textbox");
    fireEvent.input(input, { target: { value: "fr-CA" } });
    fireEvent.blur(input);
    expect(voiceSession.state.languageTag).toBe("fr-CA");
    expect(localStorage.getItem("gomode.voiceLanguage")).toBe("fr-CA");
  });

  it("shows a blur language error only after the press that moved focus ends", () => {
    vi.useFakeTimers();
    render(() => <VoiceSettings />);
    const input = screen.getByRole("textbox");
    fireEvent.input(input, { target: { value: "en_US" } });
    fireEvent.pointerDown(document.body);
    fireEvent.blur(input);
    vi.advanceTimersByTime(0);
    expect(screen.queryByRole("alert")).toBeNull();
    expect(input).not.toHaveAttribute("aria-invalid", "true");
    fireEvent.pointerUp(document.body);
    expect(screen.queryByRole("alert")).toBeNull();
    vi.advanceTimersByTime(0);
    expect(input).toHaveAccessibleDescription(m.languageTagInvalid);
    expect(input).toHaveAttribute("aria-invalid", "true");
  });

  it("reports invalid language without changing the saved preference and recovers on edit", () => {
    vi.useFakeTimers();
    render(() => <VoiceSettings />);
    const input = screen.getByRole("textbox");
    fireEvent.input(input, { target: { value: "en_US" } });
    vi.advanceTimersByTime(1000);
    expect(input).toHaveAccessibleDescription(m.languageTagInvalid);
    expect(input).toHaveAttribute("aria-invalid", "true");
    expect(voiceSession.state.languageTag).toBe("en-US");
    fireEvent.input(input, { target: { value: "de-DE" } });
    expect(screen.queryByRole("alert")).toBeNull();
    vi.advanceTimersByTime(1000);
    expect(localStorage.getItem("gomode.voiceLanguage")).toBe("de-DE");
  });

  it("keeps the draft while an active session prevents saving", () => {
    vi.useFakeTimers();
    render(() => <VoiceSettings />);
    const input = screen.getByRole("textbox");
    fireEvent.input(input, { target: { value: "fr-CA" } });
    voiceSession.setState((s) => ({ ...s, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    vi.advanceTimersByTime(1000);
    expect(input).toBeDisabled();
    expect(voiceSession.state.languageTag).toBe("en-US");
    voiceSession.setState((s) => ({ ...s, connectStatus: null }));
    vi.advanceTimersByTime(1000);
    expect(voiceSession.state.languageTag).toBe("fr-CA");
  });

  it("cancels pending saves when the settings view unmounts", () => {
    vi.useFakeTimers();
    const view = render(() => <VoiceSettings />);
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "fr-CA" } });
    view.unmount();
    vi.advanceTimersByTime(1000);
    expect(voiceSession.state.languageTag).toBe("en-US");
  });

  it("reports storage failures without changing the saved language", () => {
    vi.useFakeTimers();
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      render(() => <VoiceSettings />);
      fireEvent.input(screen.getByRole("textbox"), { target: { value: "fr-CA" } });
      vi.advanceTimersByTime(1000);
      expect(screen.getByRole("textbox")).toHaveAccessibleDescription(`${m.saveFailed} ${m.errorStorage}`);
      expect(voiceSession.state.languageTag).toBe("en-US");
    } finally {
      save.mockRestore();
    }
  });

  it("restores the reasoning checkbox when saving the preference fails", async () => {
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      const user = userEvent.setup();
      render(() => <VoiceSettings />);
      const toggle = screen.getByRole("switch", { name: m.showReasoning });
      await user.click(toggle);
      expect(toggle).not.toBeChecked();
      expect(toggle).toHaveAccessibleDescription(`${m.reasoningSaveFailed} ${m.errorStorage}`);
      expect(voiceSession.state.showReasoning).toBe(false);
    } finally {
      save.mockRestore();
    }
  });

  it("restores the usage checkbox when saving the preference fails", async () => {
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      const user = userEvent.setup();
      render(() => <VoiceSettings />);
      const toggle = screen.getByRole("switch", { name: m.showUsageStats });
      await user.click(toggle);
      expect(toggle).not.toBeChecked();
      expect(toggle).toHaveAccessibleDescription(`${m.usageSaveFailed} ${m.errorStorage}`);
      expect(voiceSession.state.showUsageStats).toBe(false);
    } finally {
      save.mockRestore();
    }
  });

  it("shows field problems at their control when a host embeds settings, leaving the list to others while shown", async () => {
    const [visible, setVisible] = createSignal(true);
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      const user = userEvent.setup();
      const listed = () => voiceSession.issues.listed().map((issue) => issue.key);
      const view = render(() => <VoiceSettings visible={visible()} />);
      const toggle = screen.getByRole("switch", { name: m.showUsageStats });
      await user.click(toggle);
      expect(toggle).toHaveAccessibleDescription(`${m.usageSaveFailed} ${m.errorStorage}`);
      expect(voiceSession.issues.problem("save.showUsageStats")).not.toBeNull();
      expect(listed()).toEqual([]);
      setVisible(false);
      expect(listed()).toEqual(["save.showUsageStats"]);
      setVisible(true);
      expect(listed()).toEqual([]);
      view.unmount();
      expect(listed()).toEqual(["save.showUsageStats"]);
    } finally {
      save.mockRestore();
    }
  });

  it("drops the language problem with the draft when the view unmounts", () => {
    vi.useFakeTimers();
    const view = render(() => <VoiceSettings />);
    fireEvent.input(screen.getByRole("textbox"), { target: { value: "en_US" } });
    vi.advanceTimersByTime(1000);
    expect(voiceSession.issues.problem("save.languageTag")?.action).toBe("languageTagInvalid");
    view.unmount();
    expect(voiceSession.issues.problem("save.languageTag")).toBeNull();
  });

  it("restores the selected output when persistence fails", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      await user.click(chip(chips(m.synthesisModel), "browser"));
      expect(chips(m.synthesisModel)).toHaveAccessibleDescription(`${m.saveFailed} ${m.errorStorage}`);
      expect(checkedValue(chips(m.synthesisModel))).toBe("model:kokoro");
      expect(voiceSession.speech).toEqual({ input: "gateway", output: "gateway" });
    } finally {
      save.mockRestore();
    }
  });

  it("allows browser TTS on Firefox without browser recognition", async () => {
    Object.defineProperty(navigator, "userAgent", { configurable: true, value: "Firefox/150" });
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    const input = chips(m.recognition);
    const output = chips(m.synthesisModel);
    expect(chip(input, "browser")).toBeDisabled();
    expect(chip(output, "browser")).toBeEnabled();
    await user.click(chip(output, "browser"));
    expect(screen.getByRole("combobox", { name: m.speakingSpeed })).toBeInTheDocument();
    expect(voiceSession.speech).toEqual({ input: "gateway", output: "client" });
  });

  it("allows browser recognition when synthesis is unavailable", async () => {
    Reflect.deleteProperty(window, "speechSynthesis");
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    expect(chip(chips(m.synthesisModel), "browser")).toBeDisabled();
    await user.click(chip(chips(m.recognition), "browser"));
    expect(voiceSession.speech).toEqual({ input: "client", output: "gateway" });
  });
});
