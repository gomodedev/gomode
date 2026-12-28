// Tests voice setup selection, atomic persistence, catalog recovery, and settings request ownership.

import { readFileSync } from "node:fs";
import { afterEach, beforeEach, describe, it } from "node:test";
import { render, screen, waitFor } from "@solidjs/testing-library";
import userEvent from "@testing-library/user-event";
import { expect, vi } from "../tests/expect";
import { createVoiceSession } from "../tests/voice-session";
import { installBrowserSpeech } from "../tests/browser-speech";
import VoiceSettings from "./VoiceSettings";
import { allDisabled, checkedValue, chip, chips } from "../tests/chips";
import { deferred } from "../tests/deferred";
import { FakeAudioContext } from "../tests/thinking-audio";
import { configureVoiceGateway, voiceSession } from "./VoiceSession";

const metadata = {
  choices: [
    { id: "gemini", label: "Gemini Live", transports: ["webrtc"], voices: [{ name: "Aoede" }, { name: "Orus" }] },
    {
      id: "remote",
      label: "Remote LLM",
      transports: ["text", "webrtc"],
      voices: [{ name: "Kore" }, { name: "Leda" }],
    },
    { id: "local", label: "Local LLM", transports: ["text"] },
  ],
  defaults: [
    { transport: "text", id: "remote" },
    { transport: "webrtc", id: "gemini" },
  ],
};
const originalFetch = globalThis.fetch;
let restore: () => void;
beforeEach(() => {
  localStorage.clear();
  restore = installBrowserSpeech("Chrome desktop");
  // A start that fails plays the voice session's end notes.
  vi.stubGlobal("AudioContext", FakeAudioContext);
  voiceSession.disconnect();
  voiceSession.issues.resolve(...voiceSession.issues.list().map((issue) => issue.key));
  voiceSession.setState((s) => ({
    ...s,
    setupMode: "parts",
    speechInput: "gateway",
    speechOutput: "gateway",
    choices: [],
    choiceIDs: { text: null, webrtc: null },
    speechModels: { input: [], output: [] },
    speechModelIDs: { input: null, output: null },
  }));
  configureVoiceGateway("https://voice.example", null);
  globalThis.fetch = async (input) => {
    if (!String(input).endsWith("/voice/choices")) throw new Error(`Unexpected request ${String(input)}`);
    return new Response(JSON.stringify(metadata));
  };
});
afterEach(() => {
  voiceSession.disconnect();
  globalThis.fetch = originalFetch;
  restore();
  vi.unstubAllGlobals();
});

async function readyModel(): Promise<HTMLElement> {
  let group: HTMLElement;
  await waitFor(() => {
    expect(voiceSession.state.choicesStatus).toBe("ready");
    group = chips(/^(Model|Language model)$/);
    expect(allDisabled(group)).toBe(false);
    expect(checkedValue(group)).toBe(voiceSession.state.choiceIDs[voiceSession.transport] ?? "");
  });
  return group!;
}

const independent = {
  choices: [
    {
      id: "first",
      label: "First LLM",
      composable: true,
      transports: ["text", "webrtc"],
      speechModes: [
        { input: "gateway", output: "gateway" },
        { input: "gateway", output: "client" },
        { input: "client", output: "gateway" },
        { input: "client", output: "client" },
      ],
    },
    {
      id: "second",
      label: "Second LLM",
      composable: true,
      transports: ["text", "webrtc"],
      speechModes: [
        { input: "gateway", output: "gateway" },
        { input: "gateway", output: "client" },
        { input: "client", output: "gateway" },
        { input: "client", output: "client" },
      ],
    },
    { id: "bundle", label: "Fixed bundle", composable: false, transports: ["text", "webrtc"] },
    { id: "native", label: "Native audio", composable: false, transports: ["webrtc"], voices: [{ name: "Aoede" }] },
  ],
  defaults: [
    { transport: "text", id: "first" },
    { transport: "webrtc", id: "bundle" },
  ],
  recognitionModels: [
    { id: "asr-a", label: "Whisper" },
    { id: "asr-b", label: "Parakeet" },
  ],
  synthesisModels: [
    { id: "tts-a", label: "Gemini speech" },
    { id: "tts-b", label: "Kokoro" },
  ],
};

describe("voice choices", () => {
  for (const mode of ["parts", "all-in-one"] as const) {
    it(`restores a non-first ${mode} model after deferred discovery and gateway return`, async () => {
      const choices = [
        ...independent.choices,
        { id: "native-second", label: "Second native", composable: false, transports: ["webrtc"] },
      ];
      localStorage.setItem(
        "gomode.voiceSetup.https://voice.example",
        JSON.stringify({
          mode,
          nativeChoiceID: "native-second",
          partsChoiceID: "second",
          partsInput: "gateway",
          partsOutput: "gateway",
          recognitionModelID: "asr-b",
          synthesisModelID: "tts-b",
        }),
      );
      const first = deferred<Response>();
      const returned = deferred<Response>();
      let calls = 0;
      // Settings fetch the gateway info beside the choices; only choice requests count.
      globalThis.fetch = async (input) => {
        if (String(input).endsWith("/voice/info")) return new Response("{}");
        if (String(input).startsWith("https://other.example/"))
          return new Response(JSON.stringify({ ...independent, choices }));
        return ++calls === 1 ? first.promise : returned.promise;
      };
      render(() => <VoiceSettings />);
      await waitFor(() => expect(voiceSession.state.choicesStatus).toBe("loading"));
      // Let Solid mount the saved unavailable option before catalog insertion.
      await new Promise((resolve) => setTimeout(resolve, 0));
      first.resolve(new Response(JSON.stringify({ ...independent, choices })));
      const expected = mode === "parts" ? "second" : "native-second";
      expect(checkedValue(await readyModel())).toBe(expected);
      configureVoiceGateway("https://other.example", null);
      await readyModel();
      configureVoiceGateway("https://voice.example", null);
      await waitFor(() => expect(voiceSession.state.choicesStatus).toBe("loading"));
      await new Promise((resolve) => setTimeout(resolve, 0));
      returned.resolve(new Response(JSON.stringify({ ...independent, choices })));
      const select = await readyModel();
      expect(checkedValue(select)).toBe(expected);
      await userEvent.setup().click(chip(select, mode === "parts" ? "first" : "native"));
      expect(checkedValue(select)).toBe(mode === "parts" ? "first" : "native");
    });
  }

  it("shows the gateway's URL with the build from its info route, even when its choices fail", async () => {
    const requested: string[] = [];
    globalThis.fetch = async (input) => {
      const url = String(input);
      requested.push(url);
      if (url.endsWith("/voice/info")) return new Response(JSON.stringify({ version: "v0.7.1" }));
      return new Response("", { status: 502 });
    };
    render(() => <VoiceSettings />);
    expect(await screen.findByText("https://voice.example · v0.7.1")).toBeInTheDocument();
    expect(screen.getByText("Voice gateway")).toBeInTheDocument();
    await waitFor(() => expect(voiceSession.state.choicesStatus).toBe("error"));
    expect(requested).toContain("https://voice.example/api/voicegateway/v3/voice/info");
  });

  it("shows the gateway's URL alone when it has no info route", async () => {
    globalThis.fetch = async (input) =>
      String(input).endsWith("/voice/info")
        ? new Response("", { status: 404 })
        : new Response(JSON.stringify(metadata));
    render(() => <VoiceSettings />);
    await readyModel();
    expect(screen.getByText("https://voice.example")).toBeInTheDocument();
  });

  it("drops a slow build from the gateway it replaced", async () => {
    let release!: (response: Response) => void;
    globalThis.fetch = async (input) => {
      const url = String(input);
      if (url === "https://voice.example/api/voicegateway/v3/voice/info")
        return new Promise<Response>((resolve) => (release = resolve));
      if (url.endsWith("/voice/info")) return new Response(JSON.stringify({ version: "v0.8.0" }));
      return new Response(JSON.stringify(metadata));
    };
    render(() => <VoiceSettings />);
    await waitFor(() => expect(release).toBeDefined());
    configureVoiceGateway("https://other.example", null);
    expect(await screen.findByText("https://other.example · v0.8.0")).toBeInTheDocument();
    release(new Response(JSON.stringify({ version: "v0.7.1" })));
    await Promise.resolve();
    expect(screen.queryByText(/v0\.7\.1/)).toBeNull();
  });

  it("allows the parts journey in recognition, model, then speech order", async () => {
    globalThis.fetch = async () => new Response(JSON.stringify(metadata));
    render(() => <VoiceSettings />);
    await readyModel();
    const user = userEvent.setup();
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    await user.click(chip(chips("Recognition"), "browser"));
    const model = chips("Language model");
    await user.click(chip(model, "local"));
    expect(checkedValue(model)).toBe("local");
    expect(voiceSession.state.choiceIDs[voiceSession.transport]).toBe("local");
    expect(model).toHaveAccessibleDescription(/does not support the selected recognition and speech output/);
    await user.click(chip(chips("Speech"), "browser"));
    expect(checkedValue(model)).toBe("local");
    expect(screen.queryByRole("alert")).toBeNull();
    expect(voiceSession.speech).toEqual({ input: "client", output: "client" });
  });

  it("clears a failed tab save after a successful stage change", async () => {
    globalThis.fetch = async () => new Response(JSON.stringify(independent));
    render(() => <VoiceSettings />);
    await readyModel();
    const user = userEvent.setup();
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      await user.click(screen.getByRole("radio", { name: "All-in-one" }));
    } finally {
      save.mockRestore();
    }
    expect(screen.getByRole("radiogroup", { name: "Voice setup" })).toHaveAccessibleDescription(
      "Could not save the setting. Browser storage is unavailable.",
    );
    await user.click(chip(chips("Recognition"), "model:asr-b"));
    expect(voiceSession.state.speechModelIDs.input).toBe("asr-b");
    expect(screen.queryByRole("alert")).toBeNull();
  });

  for (const outcome of ["failure", "cancel"] as const) {
    it(`recovers discarded cold settings discovery after connection ${outcome}`, async () => {
      const settings = deferred<Response>();
      const connection = deferred<Response>();
      const retry = deferred<Response>();
      let requests = 0;
      globalThis.fetch = async (input) => {
        // Settings fetch the gateway info beside the choices; only choice requests count.
        if (String(input).endsWith("/voice/info")) return new Response("{}");
        requests++;
        return requests === 1 ? settings.promise : requests === 2 ? connection.promise : retry.promise;
      };
      const audio = vi.spyOn(voiceSession, "prepareAudio").mockImplementation(() => {});
      try {
        render(() => <VoiceSettings />);
        await waitFor(() => expect(requests).toBe(1));
        const connecting = voiceSession.connect();
        await waitFor(() => expect(requests).toBe(2));
        settings.resolve(new Response(JSON.stringify(independent)));
        await waitFor(() => expect(voiceSession.state.choicesStatus).toBe("idle"));
        expect(voiceSession.issues.problem("choices")).toBeNull();
        if (outcome === "cancel") voiceSession.disconnect();
        connection.resolve(
          outcome === "failure" ? new Response(null, { status: 503 }) : new Response(JSON.stringify(independent)),
        );
        await connecting;
        await waitFor(() => expect(requests).toBe(3));
        retry.resolve(new Response(JSON.stringify(independent)));
        expect(checkedValue(await readyModel())).toBe("first");
        expect(screen.getByRole("radio", { name: "All-in-one" })).toBeEnabled();
        expect(allDisabled(chips("Recognition"))).toBe(false);
        expect(voiceSession.issues.problem("choices")).toBeNull();
        expect(screen.queryByRole("status")).toBeNull();
      } finally {
        audio.mockRestore();
      }
    });
  }

  it("remembers the complete parts setup independently of the native model", async () => {
    globalThis.fetch = async () => new Response(JSON.stringify(independent));
    render(() => <VoiceSettings />);
    const user = userEvent.setup();
    const llm = await readyModel();
    expect(checkedValue(llm)).toBe("first");
    expect(screen.queryByRole("radio", { name: "Fixed bundle" })).toBeNull();
    const recognition = () => chips("Recognition");
    const synthesis = () => chips("Speech");
    await user.click(chip(llm, "second"));
    await user.click(chip(recognition(), "model:asr-b"));
    await user.click(chip(synthesis(), "model:tts-b"));
    for (const [input, output] of [
      ["browser", "model:tts-b"],
      ["browser", "browser"],
      ["model:asr-b", "browser"],
      ["model:asr-b", "model:tts-b"],
    ]) {
      await user.click(chip(recognition(), input!));
      await user.click(chip(synthesis(), output!));
      expect(checkedValue(llm)).toBe("second");
    }
    const parts = localStorage.getItem("gomode.voiceSetup.https://voice.example");
    const saved = JSON.parse(parts!);
    expect(saved.partsChoiceID).toBe("second");
    expect(saved.recognitionModelID).toBe("asr-b");
    expect(saved.synthesisModelID).toBe("tts-b");
    await user.click(screen.getByRole("radio", { name: "All-in-one" }));
    expect(checkedValue(chips("Model"))).toBe("native");
    expect(screen.queryByRole("radiogroup", { name: "Recognition" })).toBeNull();
    await user.selectOptions(screen.getByRole("combobox", { name: "Speaking voice" }), "Aoede");
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    expect(checkedValue(await readyModel())).toBe("second");
    expect(checkedValue(recognition())).toBe("model:asr-b");
    expect(checkedValue(synthesis())).toBe("model:tts-b");
    configureVoiceGateway("https://other.example", null);
    await waitFor(() => expect(checkedValue(recognition())).toBe("model:asr-a"));
    configureVoiceGateway("https://voice.example", null);
    await waitFor(() => expect(checkedValue(recognition())).toBe("model:asr-b"));
    voiceSession.setState((s) => ({ ...s, connected: true }));
    expect(allDisabled(recognition())).toBe(true);
    expect(allDisabled(synthesis())).toBe(true);
    expect(screen.getByRole("radio", { name: "All-in-one" })).toBeDisabled();
  });

  it("shows the first model for a withdrawn saved stage and restores a selection when persistence fails", async () => {
    localStorage.setItem("gomode.voiceSpeechModel.https://voice.example.input", "removed");
    globalThis.fetch = async () => new Response(JSON.stringify(independent));
    render(() => <VoiceSettings />);
    await readyModel();
    const select = chips("Recognition");
    expect(checkedValue(select)).toBe("model:asr-a");
    expect(select).not.toHaveAttribute("aria-describedby");
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      await userEvent.setup().click(chip(select, "model:asr-b"));
      expect(checkedValue(select)).toBe("model:asr-a");
      expect(select).toHaveAccessibleDescription("Could not save the setting. Browser storage is unavailable.");
    } finally {
      save.mockRestore();
    }
    await userEvent.setup().click(chip(select, "model:asr-b"));
    expect(checkedValue(select)).toBe("model:asr-b");
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("places each failure under the control that owns it", async () => {
    globalThis.fetch = async () => new Response(JSON.stringify({ ...independent, synthesisModels: [] }));
    render(() => <VoiceSettings />);
    const model = await readyModel();
    const recognition = chips("Recognition");
    const speech = chips("Speech");
    expect(speech).toHaveAccessibleDescription(/no speech models/);
    expect(recognition).not.toHaveAttribute("aria-describedby");
    expect(model).not.toHaveAttribute("aria-describedby");
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      await userEvent.setup().click(chip(recognition, "model:asr-b"));
    } finally {
      save.mockRestore();
    }
    expect(recognition).toHaveAccessibleDescription("Could not save the setting. Browser storage is unavailable.");
    expect(speech).toHaveAccessibleDescription(/no speech models/);
    expect(model).not.toHaveAttribute("aria-describedby");
    expect(screen.getAllByRole("alert")).toHaveLength(2);
    await userEvent.setup().click(chip(speech, "browser"));
    await userEvent.setup().click(chip(recognition, "model:asr-b"));
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("moves the setup choice with arrow keys from one Tab stop and skips an unavailable setup", async () => {
    globalThis.fetch = async () => new Response(JSON.stringify(independent));
    render(() => <VoiceSettings />);
    await readyModel();
    const user = userEvent.setup();
    const allInOne = screen.getByRole("radio", { name: "All-in-one" });
    const stages = screen.getByRole("radio", { name: "Separate stages" });
    await user.tab();
    expect(stages).toHaveFocus();
    await user.keyboard("{ArrowLeft}");
    expect(allInOne).toHaveFocus();
    expect(allInOne).toBeChecked();
    expect(voiceSession.state.setupMode).toBe("all-in-one");
    expect(JSON.parse(localStorage.getItem("gomode.voiceSetup.https://voice.example") ?? "null")).toMatchObject({
      mode: "all-in-one",
    });
    expect(checkedValue(chips("Model"))).toBe("native");
    await user.tab();
    expect(allInOne).not.toHaveFocus();
    expect(stages).not.toHaveFocus();
    await user.tab({ shift: true });
    expect(allInOne).toHaveFocus();
    await user.keyboard("{ArrowRight}");
    expect(stages).toBeChecked();
    expect(voiceSession.state.setupMode).toBe("parts");
    globalThis.fetch = async () =>
      new Response(
        JSON.stringify({
          ...independent,
          choices: independent.choices.filter((choice) => choice.composable),
          defaults: [{ transport: "text", id: "first" }],
        }),
      );
    configureVoiceGateway("https://other.example", null);
    await waitFor(() => expect(screen.getByRole("radio", { name: "All-in-one" })).toBeDisabled());
    const parts = screen.getByRole("radio", { name: "Separate stages" });
    await waitFor(() => expect(parts).toBeEnabled());
    parts.focus();
    await user.keyboard("{ArrowLeft}");
    expect(parts).toHaveFocus();
    expect(parts).toBeChecked();
    expect(voiceSession.state.setupMode).toBe("parts");
  });

  it("rejects choices without valid transports", async () => {
    const session = createVoiceSession();
    try {
      for (const transports of [null, []]) {
        globalThis.fetch = async () =>
          new Response(JSON.stringify({ ...independent, choices: [{ id: "a", label: "A", transports }] }));
        await session.loadVoiceChoices();
        expect(session.state.choicesStatus).toBe("error");
        expect(session.issues.problem("choices")?.cause?.cause).toBe("invalidResponse");
      }
    } finally {
      session.disconnect();
    }
  });

  it("ignores transports this client does not know", async () => {
    const session = createVoiceSession();
    try {
      globalThis.fetch = async () =>
        new Response(
          JSON.stringify({
            ...independent,
            choices: [
              ...independent.choices.map((choice) =>
                choice.id === "first" ? { ...choice, transports: ["text", "future"] } : choice,
              ),
              { id: "later", label: "Later", transports: ["future"] },
            ],
            defaults: [...independent.defaults, { transport: "future", id: "later" }],
          }),
        );
      await session.loadVoiceChoices();
      expect(session.state.choicesStatus).toBe("ready");
      expect(session.state.choices.map((choice) => choice.id)).toEqual(["first", "second", "bundle", "native"]);
      expect(session.state.choices[0]?.transports).toEqual(["text"]);
      expect(session.state.defaultChoiceIDs).toEqual({ text: "first", webrtc: "bundle" });
    } finally {
      session.disconnect();
    }
  });

  it("offers provider media and ignores webrtc media this client does not support", async () => {
    const session = createVoiceSession();
    try {
      globalThis.fetch = async () =>
        new Response(
          JSON.stringify({
            ...independent,
            choices: [
              ...independent.choices.map((choice) => (choice.id === "bundle" ? { ...choice, media: "relay" } : choice)),
              { id: "direct", label: "Direct", transports: ["webrtc"], media: "provider" },
              { id: "relayed", label: "Relayed", transports: ["webrtc"], media: "relay" },
            ],
          }),
        );
      await session.loadVoiceChoices();
      expect(session.state.choicesStatus).toBe("ready");
      expect(session.state.choices.map((choice) => choice.id)).toEqual([
        "first",
        "second",
        "bundle",
        "native",
        "direct",
      ]);
      expect(session.state.choices.find((choice) => choice.id === "bundle")?.transports).toEqual(["text"]);
      expect(session.state.defaultChoiceIDs).toEqual({ text: "first", webrtc: null });
    } finally {
      session.disconnect();
    }
  });

  it("rejects malformed and duplicate stage catalogs", async () => {
    const session = createVoiceSession();
    try {
      for (const recognitionModels of [
        [
          { id: "a", label: "A" },
          { id: "a", label: "Duplicate" },
        ],
        [{ id: "", label: "Empty" }],
        [null],
        "invalid",
      ]) {
        globalThis.fetch = async () => new Response(JSON.stringify({ ...independent, recognitionModels }));
        await session.loadVoiceChoices();
        expect(session.issues.problem("choices")?.cause?.cause).toBe("invalidResponse");
      }
    } finally {
      session.disconnect();
    }
  });

  const fixtures = JSON.parse(
    readFileSync(new URL("../testdata/voice-choices/selection.json", import.meta.url), "utf8"),
  ) as {
    selection: Array<{
      name: string;
      catalog: { voices?: unknown };
      savedVoice?: string;
      languageTag?: string;
      mode?: "text";
      voice?: string;
      error?: "catalog";
    }>;
  };
  for (const row of fixtures.selection) {
    it(`shared voice selection: ${row.name}`, async () => {
      localStorage.setItem("gomode.voiceMode", row.mode === "text" ? "browser" : "cloud");
      voiceSession.selectLanguage(row.languageTag ?? "en-US");
      if (row.savedVoice !== undefined) {
        localStorage.setItem('gomode.speakingVoice.["https://voice.example","gemini"]', row.savedVoice);
      }
      globalThis.fetch = async () =>
        new Response(
          JSON.stringify({
            choices: [{ id: "gemini", label: "Gemini Live", transports: ["text", "webrtc"], ...row.catalog }],
            defaults: [
              { transport: "webrtc", id: "gemini" },
              { transport: "text", id: "gemini" },
            ],
          }),
        );
      await voiceSession.loadVoiceChoices();
      expect(voiceSession.state.choicesStatus).toBe(row.error === "catalog" ? "error" : "ready");
      if (row.error === "catalog") return;
      expect(voiceSession.issues.problem("voiceName")).toBeNull();
      expect(voiceSession.state.voiceName).toBe(row.voice);
    });
  }

  it("filters native models from parts and retains a compatible LLM across speech changes", async () => {
    const modes = [
      { input: "gateway", output: "gateway" },
      { input: "gateway", output: "client" },
      { input: "client", output: "gateway" },
      { input: "client", output: "client" },
    ];
    globalThis.fetch = async () =>
      new Response(
        JSON.stringify({
          ...metadata,
          choices: metadata.choices.map((choice) =>
            choice.id === "remote" ? { ...choice, speechModes: modes } : choice,
          ),
        }),
      );
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    await readyModel();
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    await user.click(chip(chips("Speech"), "browser"));
    const model = chips("Language model");
    expect(checkedValue(model)).toBe("remote");
    expect(model.querySelector('input[value="gemini"]')).toBeNull();
    await user.click(chip(chips("Speech"), "gateway"));
    expect(checkedValue(model)).toBe("remote");
  });

  it("does not infer mixed speech support from legacy transport metadata", async () => {
    await voiceSession.loadVoiceChoices();
    voiceSession.selectSpeechOutput("client");
    expect(voiceSession.compatibleChoices).toEqual([]);
    expect(voiceSession.issues.problem("choices")?.action).toBe("modelUnsupportsSpeech");
  });

  it("persists the provider-default selection across catalog updates", async () => {
    globalThis.fetch = async () =>
      new Response(
        JSON.stringify({
          choices: [
            {
              id: "gemini",
              label: "Gemini Live",
              transports: ["webrtc"],
              voices: [{ name: "Aoede" }, { name: "Orus" }],
            },
          ],
          defaults: [{ transport: "webrtc", id: "gemini" }],
        }),
      );
    render(() => <VoiceSettings />);
    await readyModel();
    const speaking = screen.getByRole("combobox", { name: "Speaking voice" });
    expect(speaking).toHaveValue("");
    expect(screen.getByRole("option", { name: "Provider default" })).toBeInTheDocument();
    const user = userEvent.setup();
    await user.selectOptions(speaking, "Aoede");
    await user.selectOptions(speaking, "");
    globalThis.fetch = async () => new Response(JSON.stringify(metadata));
    const restored = createVoiceSession();
    await restored.loadVoiceChoices();
    expect(restored.state.voiceName).toBe("");
    expect(restored.issues.problem("voiceName")).toBeNull();
  });

  it("restores each setup and its parts model after reload and gateway replacement", async () => {
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    expect(checkedValue(await readyModel())).toBe("gemini");
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    await user.click(chip(chips("Recognition"), "browser"));
    await user.click(chip(chips("Speech"), "browser"));
    await user.click(chip(chips("Language model"), "local"));
    const restored = createVoiceSession();
    await restored.loadVoiceChoices();
    expect(restored.state.setupMode).toBe("parts");
    expect(restored.state.choiceIDs.text).toBe("local");
    expect(restored.speech).toEqual({ input: "client", output: "client" });
    await user.click(screen.getByRole("radio", { name: "All-in-one" }));
    expect(checkedValue(await readyModel())).toBe("gemini");
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    expect(checkedValue(await readyModel())).toBe("local");
    configureVoiceGateway("https://other.example", null);
    await waitFor(() => expect(checkedValue(chips("Model"))).toBe("gemini"));
    configureVoiceGateway("https://voice.example", null);
    await waitFor(() => expect(checkedValue(chips("Language model"))).toBe("local"));
    expect(screen.getAllByRole("radiogroup", { name: "Language model" })).toHaveLength(1);
    restored.disconnect();
  });

  it("uses the family default for a choice saved by the other family without overwriting it", async () => {
    localStorage.setItem("gomode.voiceChoice.https://voice.example.text", "gemini");
    voiceSession.selectSpeechInput("client");
    voiceSession.selectSpeechOutput("client");
    render(() => <VoiceSettings />);
    expect(checkedValue(await readyModel())).toBe("remote");
    expect(screen.queryByRole("alert")).toBeNull();
    expect(localStorage.getItem("gomode.voiceChoice.https://voice.example.text")).toBe("gemini");
  });

  it("offers the model for client speech when the gateway has no audio choice", async () => {
    voiceSession.selectSpeechInput("client");
    voiceSession.selectSpeechOutput("client");
    globalThis.fetch = async () =>
      new Response(
        JSON.stringify({
          choices: [{ id: "local", label: "Local LLM", transports: ["text"] }],
          defaults: [{ transport: "text", id: "local" }],
        }),
      );
    render(() => <VoiceSettings />);
    expect(checkedValue(await readyModel())).toBe("local");
    expect(screen.getAllByRole("radiogroup", { name: "Language model" })).toHaveLength(1);
  });

  it("saves native, parts-provider and browser voices independently", async () => {
    render(() => <VoiceSettings />);
    await readyModel();
    const user = userEvent.setup();
    const speaking = () => screen.getByRole("combobox", { name: "Speaking voice" });
    await user.selectOptions(speaking(), "Aoede");
    const restored = createVoiceSession();
    await restored.loadVoiceChoices();
    expect(restored.state.voiceName).toBe("Aoede");
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    expect(speaking()).toHaveValue("");
    await user.selectOptions(speaking(), "Leda");
    await user.click(screen.getByRole("radio", { name: "All-in-one" }));
    expect(speaking()).toHaveValue("Aoede");
    configureVoiceGateway("https://other.example", null);
    await readyModel();
    expect(speaking()).toHaveValue("");
    configureVoiceGateway("https://voice.example", null);
    await readyModel();
    expect(speaking()).toHaveValue("Aoede");
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    await user.click(chip(chips("Recognition"), "browser"));
    await user.click(chip(chips("Speech"), "browser"));
    expect(speaking()).toHaveValue("");
    expect(screen.getByRole("option", { name: "Browser default" })).toBeInTheDocument();
    expect(screen.queryByRole("option", { name: "Aoede" })).not.toBeInTheDocument();
    await user.click(chip(chips("Recognition"), "gateway"));
    await user.click(chip(chips("Speech"), "gateway"));
    expect(speaking()).toHaveValue("Leda");
    voiceSession.setState((s) => ({ ...s, connectStatus: { key: "settingUpWebRTC", detail: null } }));
    expect(speaking()).toBeDisabled();
    expect(() => voiceSession.selectSpeakingVoice("Kore")).toThrow("End the session");
    restored.disconnect();
  });

  it("offers the voices of the session language and saves synthesis voices per model", async () => {
    globalThis.fetch = async () =>
      new Response(
        JSON.stringify({
          ...independent,
          synthesisModels: [
            {
              id: "tts-a",
              label: "Kitten",
              voices: [
                { name: "French", language: "fr", default: true },
                { name: "FrenchWaiter", language: "fr" },
                { name: "Luna", language: "en", default: true },
                { name: "Narrator" },
              ],
            },
            { id: "tts-b", label: "Kokoro" },
          ],
        }),
      );
    voiceSession.selectLanguage("en-US");
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    await readyModel();
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    const options = () =>
      [...screen.getByRole("combobox", { name: "Speaking voice" }).querySelectorAll("option")].map((o) => o.value);
    // The default option names the voice the gateway uses in this language.
    const defaultLabel = () =>
      screen.getByRole("combobox", { name: "Speaking voice" }).querySelector("option")?.textContent;
    // A voice without a language speaks every one.
    expect(options()).toEqual(["", "Luna", "Narrator"]);
    expect(defaultLabel()).toBe("Default (Luna)");
    voiceSession.selectLanguage("fr-CA");
    expect(options()).toEqual(["", "French", "FrenchWaiter", "Narrator"]);
    expect(defaultLabel()).toBe("Default (French)");
    await user.selectOptions(screen.getByRole("combobox", { name: "Speaking voice" }), "FrenchWaiter");
    expect(localStorage.getItem('gomode.synthesisVoice.["https://voice.example","tts-a"]')).toBe("FrenchWaiter");
    expect(voiceSession.state.voiceName).toBe("FrenchWaiter");
    // The saved French voice does not speak English; English sessions use the default.
    voiceSession.selectLanguage("en-US");
    expect(options()).toEqual(["", "Luna", "Narrator"]);
    expect(voiceSession.state.voiceName).toBe("");
    // A synthesis model without voices offers no picker.
    await user.click(chip(chips("Speech"), "model:tts-b"));
    expect(screen.queryByRole("combobox", { name: "Speaking voice" })).toBeNull();
  });

  it("recovers failed speaking-voice reads and shows the default for a withdrawn saved voice", async () => {
    const key = 'gomode.speakingVoice.["https://voice.example","gemini"]';
    localStorage.setItem(key, "Retired");
    const read = window.Storage.prototype.getItem;
    const load = vi.spyOn(window.Storage.prototype, "getItem").mockImplementation(function (
      this: Storage,
      key: string,
    ) {
      if (key.startsWith("gomode.speakingVoice."))
        throw new DOMException("Voice storage unavailable", "QuotaExceededError");
      return read.call(this, key);
    });
    const prepare = vi.spyOn(voiceSession, "prepareAudio").mockImplementation(() => {});
    try {
      render(() => <VoiceSettings />);
      await readyModel();
      expect(screen.getByRole("combobox", { name: "Speaking voice" })).toBeDisabled();
      expect(screen.getByRole("combobox", { name: "Speaking voice" })).toHaveAccessibleDescription(
        "Could not read the saved speaking voice. Browser storage is unavailable.",
      );
      await voiceSession.connect();
      expect(voiceSession.issues.problem("voiceName")?.action).toBe("speakingVoiceFailed");
      load.mockRestore();
      await userEvent.setup().click(screen.getByRole("button", { name: "Retry loading voice choices" }));
      await waitFor(() => expect(screen.getByRole("combobox", { name: "Speaking voice" })).toBeEnabled());
      const speaking = screen.getByRole("combobox", { name: "Speaking voice" });
      expect(speaking).toHaveValue("");
      expect(speaking).not.toHaveAttribute("aria-describedby");
      expect(localStorage.getItem(key)).toBe("Retired");
      await userEvent.setup().selectOptions(speaking, "Aoede");
      expect(speaking).toHaveValue("Aoede");
      expect(localStorage.getItem(key)).toBe("Aoede");
      expect(screen.queryByRole("alert")).toBeNull();
    } finally {
      load.mockRestore();
      prepare.mockRestore();
    }
  });

  it("keeps the saved speaking voice when persistence fails", async () => {
    render(() => <VoiceSettings />);
    await readyModel();
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Voice write failed", "QuotaExceededError");
    });
    try {
      await userEvent.setup().selectOptions(screen.getByRole("combobox", { name: "Speaking voice" }), "Aoede");
      expect(voiceSession.state.voiceName).toBe("");
      expect(screen.getByRole("combobox", { name: "Speaking voice" })).toHaveValue("");
      expect(screen.getByRole("combobox", { name: "Speaking voice" })).toHaveAccessibleDescription(
        "Could not save the setting. Browser storage is unavailable.",
      );
    } finally {
      save.mockRestore();
    }
  });

  it("hides speaking voices when a choice omits or empties the catalog", async () => {
    globalThis.fetch = async () =>
      new Response(
        JSON.stringify({
          choices: [
            { id: "gemini", label: "Gemini Live", transports: ["webrtc"] },
            { id: "other", label: "Other", transports: ["webrtc"], voices: [] },
          ],
          defaults: [{ transport: "webrtc", id: "gemini" }],
        }),
      );
    render(() => <VoiceSettings />);
    const choice = await readyModel();
    expect(screen.queryByRole("combobox", { name: "Speaking voice" })).not.toBeInTheDocument();
    await userEvent.setup().click(chip(choice, "other"));
    expect(screen.queryByRole("combobox", { name: "Speaking voice" })).not.toBeInTheDocument();
    expect(voiceSession.state.voiceName).toBe("");
  });

  it("rejects invalid per-family defaults", async () => {
    for (const defaults of [
      [{ transport: "webrtc", id: "missing" }],
      [
        { transport: "webrtc", id: "remote" },
        { transport: "webrtc", id: "gemini" },
      ],
      [{ transport: "text", id: "gemini" }],
      [{ transport: "webrtc", id: "" }],
    ]) {
      configureVoiceGateway("https://voice.example", null);
      globalThis.fetch = async () => new Response(JSON.stringify({ choices: metadata.choices, defaults }));
      await voiceSession.loadVoiceChoices();
      expect(voiceSession.state.choicesStatus).toBe("error");
      expect(voiceSession.issues.problem("choices")).toMatchObject({
        action: "choicesFailed",
        cause: { cause: "invalidResponse" },
      });
    }
  });

  it("shows the default for a withdrawn inactive parts choice without saving it", async () => {
    localStorage.setItem("gomode.voiceChoice.https://voice.example.text", "removed");
    const user = userEvent.setup();
    render(() => <VoiceSettings />);
    expect(checkedValue(await readyModel())).toBe("gemini");
    await user.click(screen.getByRole("radio", { name: "Separate stages" }));
    expect(checkedValue(await readyModel())).toBe("remote");
    expect(screen.queryByRole("alert")).toBeNull();
    expect(localStorage.getItem("gomode.voiceChoice.https://voice.example.text")).toBe("removed");
  });

  it("shows pending discovery, reports failure, and retries", async () => {
    let rejectRequest: (error: Error) => void = () => {
      throw new Error("No discovery request");
    };
    const discovery = new Promise<Response>((_resolve, reject) => {
      rejectRequest = reject;
    });
    globalThis.fetch = () => discovery;
    render(() => <VoiceSettings />);
    expect(screen.getByRole("status")).toHaveTextContent("Loading voice choices");
    expect(screen.queryByRole("combobox")).toBeNull();
    expect(screen.queryByRole("radiogroup", { name: /^(Model|Language model)$/ })).toBeNull();
    expect(screen.getByRole("radio", { name: "Separate stages" })).toBeDisabled();
    rejectRequest(new TypeError("Failed to fetch"));
    await waitFor(() =>
      expect(screen.getByRole("alert")).toHaveTextContent("Could not load voice choices. Check your connection."),
    );
    expect(screen.queryByRole("status")).toBeNull();
    expect(screen.queryByRole("combobox")).toBeNull();
    expect(screen.queryByRole("radiogroup", { name: /^(Model|Language model)$/ })).toBeNull();
    // The cause and its retry share one line in place of the pickers.
    expect(screen.getByRole("alert").parentElement).toContainElement(
      screen.getByRole("button", { name: "Retry loading voice choices" }),
    );
    globalThis.fetch = async () => new Response(JSON.stringify(metadata));
    await userEvent.setup().click(screen.getByRole("button", { name: "Retry loading voice choices" }));
    expect(checkedValue(await readyModel())).toBe("gemini");
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("ignores delayed discovery from the gateway replaced during loading", async () => {
    let finishOld: (response: Response) => void = () => {
      throw new Error("No old request");
    };
    const old = new Promise<Response>((resolve) => {
      finishOld = resolve;
    });
    globalThis.fetch = async (input) =>
      String(input).startsWith("https://voice.example/")
        ? old
        : new Response(
            JSON.stringify({
              choices: [{ id: "new", label: "New gateway", transports: ["webrtc"] }],
              recognitionModels: [{ id: "fresh-asr", label: "Fresh ASR" }],
              defaults: [{ transport: "webrtc", id: "new" }],
            }),
          );
    render(() => <VoiceSettings />);
    configureVoiceGateway("https://new.example", null);
    const select = await readyModel();
    expect(checkedValue(select)).toBe("new");
    finishOld(new Response(JSON.stringify(metadata)));
    await old;
    await vi.waitFor(() => expect(voiceSession.state.choices.map((choice) => choice.id)).toEqual(["new"]));
    expect(checkedValue(select)).toBe("new");
    expect(voiceSession.state.speechModels.input.map((model) => model.id)).toEqual(["fresh-asr"]);
    expect(localStorage.getItem("gomode.voiceChoice.https://new.example.webrtc")).toBeNull();
  });

  it("retries a failed preference read and shows the default for a withdrawn saved choice", async () => {
    localStorage.setItem("gomode.voiceChoice.https://voice.example.text", "removed");
    localStorage.setItem("gomode.voiceMode", "browser");
    const prepare = vi.spyOn(voiceSession, "prepareAudio").mockImplementation(() => {});
    const read = window.Storage.prototype.getItem;
    const load = vi.spyOn(window.Storage.prototype, "getItem").mockImplementation(function (
      this: Storage,
      key: string,
    ) {
      if (key === "gomode.voiceChoice.https://voice.example.text")
        throw new DOMException("Storage unavailable", "QuotaExceededError");
      return read.call(this, key);
    });
    try {
      render(() => <VoiceSettings />);
      await waitFor(() =>
        expect(screen.getByRole("alert")).toHaveTextContent(
          "Could not load voice choices. Browser storage is unavailable.",
        ),
      );
      expect(screen.queryByRole("radiogroup", { name: "Language model" })).toBeNull();
      expect(screen.getByRole("button", { name: "Retry loading voice choices" })).toBeEnabled();
      await voiceSession.connect();
      expect(voiceSession.issues.problem("voiceName")?.action).toBe("speakingVoiceFailed");
      load.mockRestore();
      await userEvent.setup().click(screen.getByRole("button", { name: "Retry loading voice choices" }));
      const select = await readyModel();
      expect(checkedValue(select)).toBe("remote");
      expect(screen.queryByRole("alert")).toBeNull();
      expect(localStorage.getItem("gomode.voiceChoice.https://voice.example.text")).toBe("removed");
    } finally {
      load.mockRestore();
      prepare.mockRestore();
    }
  });

  it("defers replacement-gateway settings until the active setup is released", async () => {
    globalThis.fetch = async () => new Response(JSON.stringify(independent));
    const session = createVoiceSession();
    await session.loadVoiceChoices();
    session.selectSpeechStage("output", "client", null);
    session.setState((s) => ({ ...s, connected: true }));
    const before = JSON.stringify({
      speech: session.speech,
      ids: session.state.choiceIDs,
      models: session.state.speechModelIDs,
    });
    configureVoiceGateway("https://replacement.example", null);
    const request = vi.fn(async () => new Response(JSON.stringify(metadata)));
    globalThis.fetch = request;
    await session.loadVoiceChoices();
    expect(request).not.toHaveBeenCalled();
    expect(
      JSON.stringify({ speech: session.speech, ids: session.state.choiceIDs, models: session.state.speechModelIDs }),
    ).toBe(before);
    session.disconnect();
    await session.loadVoiceChoices();
    expect(session.state.setupMode).toBe("all-in-one");
    expect(session.state.choiceIDs.webrtc).toBe("gemini");
    expect(session.speech).toEqual({ input: "gateway", output: "gateway" });
  });

  it("keeps the entire effective setup when saving a mode change fails", async () => {
    render(() => <VoiceSettings />);
    const select = await readyModel();
    const before = JSON.stringify({
      mode: voiceSession.state.setupMode,
      speech: voiceSession.speech,
      ids: voiceSession.state.choiceIDs,
    });
    const stored = localStorage.getItem("gomode.voiceSetup.https://voice.example");
    const save = vi.spyOn(window.Storage.prototype, "setItem").mockImplementation(() => {
      throw new DOMException("Storage unavailable", "QuotaExceededError");
    });
    try {
      await userEvent.setup().click(screen.getByRole("radio", { name: "Separate stages" }));
      expect(checkedValue(select)).toBe("gemini");
      expect(
        JSON.stringify({
          mode: voiceSession.state.setupMode,
          speech: voiceSession.speech,
          ids: voiceSession.state.choiceIDs,
        }),
      ).toBe(before);
      expect(localStorage.getItem("gomode.voiceSetup.https://voice.example")).toBe(stored);
      expect(screen.getByRole("radiogroup", { name: "Voice setup" })).toHaveAccessibleDescription(
        "Could not save the setting. Browser storage is unavailable.",
      );
      expect(screen.getByRole("radio", { name: "All-in-one" })).toBeChecked();
      expect(screen.getByRole("radio", { name: "Separate stages" })).not.toBeChecked();
    } finally {
      save.mockRestore();
    }
    await userEvent.setup().click(screen.getByRole("radio", { name: "Separate stages" }));
    expect(checkedValue(await readyModel())).toBe("remote");
    expect(screen.queryByRole("alert")).toBeNull();
  });
});
