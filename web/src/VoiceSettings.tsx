// Saved all-in-one or independently selected voice stages shared by overlay and host settings.

import {
  batch,
  createEffect,
  createMemo,
  createSignal,
  createUniqueId,
  onCleanup,
  onMount,
  Show,
  For,
  Match,
  Switch,
  on,
  untrack,
  type Accessor,
  type JSX,
} from "solid-js";
import { browserRecognitionAvailable, browserSynthesisAvailable, browserVoiceMatchesLanguage } from "./BrowserSpeech";
import {
  BROWSER_SPEECH_RATES,
  configuredVoiceGatewayURL,
  voiceGatewayApi,
  voiceSession,
  type SpeechStage,
  type VoiceSetupMode,
} from "./VoiceSession";
import { voiceProblem, voiceProblemMessage, type VoiceProblem, type VoiceSettingsIssueKey } from "./VoiceIssues";
import ErrorDetail from "./ErrorDetail";
import { WebAudioThinkingEarcon } from "./ThinkingEarcon";
import { defaultVoiceSettingsMessages, type VoiceProblemKey, type VoiceSettingsMessages } from "./VoiceMessages";
import VoiceIcon from "./VoiceIcon";
import controls from "./VoiceControls.module.css";
import styles from "./VoiceSettings.module.css";

/**
 * Every field reports its problems through voiceSession.issues under its key, so a host page that
 * embeds these settings without the overlay shows them at the controls too. While this view is
 * shown, the list leaves them to it.
 */
const [languageDraftOwner, setLanguageDraftOwner] = createSignal<Element | null>(null);

/**
 * The root element of the settings view whose language draft failed to save, or null. The overlay
 * blocks Connect only for its own view's draft; another view's draft never reaches a session.
 */
export { languageDraftOwner };

export default function VoiceSettings(props: {
  messages?: Partial<VoiceSettingsMessages> | Accessor<Partial<VoiceSettingsMessages>>;
  /** False while the host hides this view, so field problems show in the list instead. */
  visible?: boolean;
  /** Rendered at the inline end of the Voice heading, such as the host's close button. */
  tabAction?: JSX.Element;
}) {
  const [creditsOpen, setCreditsOpen] = createSignal(false);
  let loadedGateway: number | undefined;
  createEffect(
    on(
      () =>
        [
          voiceSession.gatewayIdentity(),
          voiceSession.state.connected || voiceSession.state.connectStatus !== null,
          voiceSession.state.choicesStatus === "idle",
        ] as const,
      ([gateway, active, idle]) => {
        if (active || (gateway === loadedGateway && !idle)) return;
        loadedGateway = gateway;
        void voiceSession.loadVoiceChoices();
      },
    ),
  );
  const messages = () => {
    const value = props.messages;
    return { ...defaultVoiceSettingsMessages, ...(typeof value === "function" ? value() : value) };
  };
  const issues = voiceSession.issues;
  createEffect(() => {
    if (props.visible !== false) onCleanup(issues.showSettings());
  });
  const report = (key: VoiceSettingsIssueKey, action: VoiceProblemKey, error: unknown) =>
    issues.raise(key, voiceProblem(action, error), null);
  // A field's problem in this view's language.
  const problemText = (key: VoiceSettingsIssueKey) => {
    const problem = issues.problem(key);
    return problem === null ? null : voiceProblemMessage(messages(), problem).text;
  };
  // The catalog failure's sentence beside its retry, and its details on their own row below.
  const choicesMessage = () => {
    const problem = issues.problem("choices");
    return problem === null ? null : voiceProblemMessage(messages(), problem);
  };
  const [tag, setTag] = createSignal(voiceSession.state.languageTag);
  let savedTag = voiceSession.state.languageTag;
  createEffect(() => {
    const next = voiceSession.state.languageTag;
    setTag((draft) => (draft === savedTag ? next : draft));
    savedTag = next;
  });
  // Each view keeps its own draft, so the shared problem belongs to the view whose draft raised it.
  let root!: HTMLDivElement;
  const ownsLanguageError = () => languageDraftOwner() === root;
  const languageError = () => (ownsLanguageError() ? problemText("save.languageTag") : null);
  const failLanguage = (error: unknown) =>
    batch(() => {
      setLanguageDraftOwner(root);
      report("save.languageTag", "saveFailed", error);
    });
  const clearLanguageError = () => {
    if (!untrack(ownsLanguageError)) return;
    batch(() => {
      setLanguageDraftOwner(null);
      issues.resolve("save.languageTag");
    });
  };
  // Only dismissal resolves the key while this view still owns it: return the field to the saved
  // language, the one a session uses.
  createEffect(
    on(
      () => issues.problem("save.languageTag"),
      (error) => {
        if (error !== null || !untrack(ownsLanguageError)) return;
        setLanguageDraftOwner(null);
        setTag(voiceSession.state.languageTag);
      },
    ),
  );
  // The draft dies with this view, and so does its problem.
  onCleanup(clearLanguageError);
  // The overlay grows upward from the viewport bottom, so a message shown during
  // a press moves its target before release and the click misses. Show blur
  // errors after the press, one task later: a touch tap dispatches its
  // compatibility mouse events and click in a single task.
  const [shownLanguageError, setShownLanguageError] = createSignal<string | null>(null);
  let pressing = false;
  let reveal: ReturnType<typeof setTimeout> | undefined;
  const scheduleReveal = () => {
    clearTimeout(reveal);
    reveal = pressing ? undefined : setTimeout(() => setShownLanguageError(languageError()));
  };
  createEffect(() => {
    if (languageError() === null) {
      clearTimeout(reveal);
      setShownLanguageError(null);
    } else scheduleReveal();
  });
  onMount(() => {
    const press = () => {
      pressing = true;
    };
    const release = () => {
      pressing = false;
      if (languageError() !== null && shownLanguageError() !== languageError()) scheduleReveal();
    };
    document.addEventListener("pointerdown", press, true);
    document.addEventListener("pointerup", release, true);
    document.addEventListener("pointercancel", release, true);
    onCleanup(() => {
      clearTimeout(reveal);
      document.removeEventListener("pointerdown", press, true);
      document.removeEventListener("pointerup", release, true);
      document.removeEventListener("pointercancel", release, true);
    });
  });
  // A changed gateway, choice, or speech location replaces the voice pickers; their failed saves no
  // longer apply. Deferred, so mounting a second view keeps the first one's problems.
  createEffect(
    on(
      () => [
        voiceSession.gatewayIdentity(),
        voiceSession.state.choiceIDs.text,
        voiceSession.state.choiceIDs.webrtc,
        voiceSession.state.speechInput,
        voiceSession.state.speechOutput,
      ],
      () => issues.resolve("save.browserSpeechRate", "save.browserVoiceURI", "save.voiceName"),
      { defer: true },
    ),
  );
  // One save failure at a time among setup controls: a later successful save
  // shows that storage works again, so it clears whichever control failed.
  const onSetupSave = (key: SetupSaveKey) => (problem: VoiceProblem | null) =>
    batch(() => {
      issues.resolve(...SETUP_SAVE_KEYS.filter((other) => problem === null || other !== key));
      if (problem !== null) issues.raise(key, problem, null);
    });
  const resolutionError = (stage: SpeechStage | null) =>
    voiceSession.state.choicesStatus === "error" ? null : problemText(stage === null ? "choices" : `choices.${stage}`);
  const speakingVoicesShown = () => voiceSession.speakingVoices.length > 0;
  // Loading and catalog failures replace the pickers with their status line; a dismissed failure keeps its retry.
  const pickersShown = () =>
    voiceSession.state.choicesStatus !== "loading" && voiceSession.state.choicesStatus !== "error";
  // Without a speaking-voice picker, the model picker owns the session's voice failure.
  const unplacedVoiceError = () => (speakingVoicesShown() ? null : problemText("voiceName"));
  const modelError = () => problemText("save.choice") ?? resolutionError(null) ?? unplacedVoiceError();
  const speakingVoiceError = () => problemText("save.voiceName") ?? problemText("voiceName");
  const browserDescriptionId = createUniqueId();
  const speechOffHintId = createUniqueId();
  const active = () => voiceSession.state.connected || voiceSession.state.connectStatus !== null;
  const recognitionSupported = browserRecognitionAvailable();
  const synthesisSupported = browserSynthesisAvailable();
  const [browserVoices, setBrowserVoices] = createSignal<SpeechSynthesisVoice[]>([]);
  createEffect(() => {
    if (
      voiceSession.state.speechOutput !== "client" ||
      voiceSession.state.speechOff ||
      props.visible === false ||
      !synthesisSupported
    )
      return;
    const synthesis = window.speechSynthesis;
    const refresh = () =>
      setBrowserVoices(
        [...synthesis.getVoices()].sort(
          (a, b) =>
            a.lang.localeCompare(b.lang) || a.name.localeCompare(b.name) || a.voiceURI.localeCompare(b.voiceURI),
        ),
      );
    synthesis.addEventListener("voiceschanged", refresh);
    refresh();
    onCleanup(() => synthesis.removeEventListener("voiceschanged", refresh));
  });
  const matchingBrowserVoices = createMemo(() =>
    browserVoices().filter((voice) => browserVoiceMatchesLanguage(voice, voiceSession.state.languageTag)),
  );
  const browserVoiceLabels = createMemo(
    () => new Map(matchingBrowserVoices().map((voice) => [voice.voiceURI, `${voice.name} (${voice.lang})`])),
  );
  // A saved voice the browser no longer offers shows as the browser default, which speech uses.
  const browserVoice = createMemo(() => {
    const uri = voiceSession.state.browserVoiceURI;
    return matchingBrowserVoices().some((voice) => voice.voiceURI === uri) ? uri : "";
  });
  let pendingSave: ReturnType<typeof setTimeout> | null = null;
  const saveLanguage = () => {
    if (pendingSave !== null) {
      clearTimeout(pendingSave);
      pendingSave = null;
    }
    if (active() || tag() === voiceSession.state.languageTag) return;
    try {
      voiceSession.selectLanguage(tag());
      setTag(voiceSession.state.languageTag);
      clearLanguageError();
    } catch (err) {
      failLanguage(err);
    }
  };
  createEffect(() => {
    const draft = tag();
    if (active() || draft === voiceSession.state.languageTag) return;
    const timer = setTimeout(saveLanguage, 1000);
    pendingSave = timer;
    onCleanup(() => {
      clearTimeout(timer);
      if (pendingSave === timer) pendingSave = null;
    });
  });
  const setupName = createUniqueId();
  const setupErrorId = createUniqueId();
  const voiceHeadingId = createUniqueId();
  const displayHeadingId = createUniqueId();
  const browserVoiceId = createUniqueId();
  const speedId = createUniqueId();
  const speakingVoiceId = createUniqueId();
  const languageId = createUniqueId();
  // The gateway reports its build apart from its choices, so either failing leaves the other.
  const [gatewayBuild, setGatewayBuild] = createSignal<string | null>(null);
  createEffect(
    on(configuredVoiceGatewayURL, () => {
      setGatewayBuild(null);
      const request = new AbortController();
      onCleanup(() => request.abort());
      voiceGatewayApi.voiceGatewayInfo({}, request.signal).then(
        (info) => setGatewayBuild(info.version || null),
        // An older gateway has no info route; the URL then shows alone.
        () => {},
      );
    }),
  );
  const reasoningErrorId = createUniqueId();
  const usageErrorId = createUniqueId();
  const reasoningError = () => problemText("save.showReasoning");
  const usageError = () => problemText("save.showUsageStats");
  const setupRadios: Partial<Record<VoiceSetupMode, HTMLInputElement>> = {};
  const chooseSetup = (mode: VoiceSetupMode) => {
    try {
      voiceSession.selectSetupMode(mode);
      onSetupSave("save.setupMode")(null);
    } catch (error) {
      // A native radio checks itself before change; restore the effective setup.
      for (const [option, radio] of Object.entries(setupRadios))
        radio.checked = option === voiceSession.state.setupMode;
      onSetupSave("save.setupMode")(voiceProblem("saveFailed", error));
    }
  };
  const retry = () => (
    <button
      type="button"
      class={`${controls.control} ${styles.retry}`}
      aria-label={messages().choicesRetry}
      title={messages().choicesRetry}
      disabled={active()}
      onClick={() => {
        void voiceSession.loadVoiceChoices();
      }}
    >
      <VoiceIcon name="refresh" />
    </button>
  );

  return (
    <div ref={root} class={styles.settings}>
      <section class={styles.group} aria-labelledby={voiceHeadingId}>
        <div class={styles.headingRow}>
          <h2 id={voiceHeadingId} class={styles.heading}>
            {messages().voiceSection}
          </h2>
          {props.tabAction}
        </div>
        <Show when={active()}>
          <p class={styles.notice}>{messages().endSessionToChange}</p>
        </Show>
        <div class={styles.field}>
          <div class={styles.setupRow}>
            <div
              class={styles.segmented}
              role="radiogroup"
              aria-label={messages().voiceSetup}
              aria-describedby={issues.problem("save.setupMode") === null ? undefined : setupErrorId}
            >
              <For each={["all-in-one", "parts"] as const}>
                {(mode) => (
                  <label class={styles.segment}>
                    <input
                      ref={(radio) => {
                        setupRadios[mode] = radio;
                      }}
                      type="radio"
                      name={setupName}
                      value={mode}
                      checked={voiceSession.state.setupMode === mode}
                      disabled={
                        active() ||
                        voiceSession.state.choicesStatus !== "ready" ||
                        (voiceSession.choicesForSetup(mode).length === 0 && voiceSession.state.setupMode !== mode)
                      }
                      onChange={() => chooseSetup(mode)}
                    />
                    <span class={styles.segmentCheck}>
                      <VoiceIcon name="check" />
                    </span>
                    <span class={styles.segmentLabel}>
                      {mode === "all-in-one" ? messages().allInOne : messages().separateStages}
                    </span>
                  </label>
                )}
              </For>
            </div>
          </div>
          <FieldError id={setupErrorId} message={problemText("save.setupMode")} />
        </div>
        <div class={styles.fieldGrid}>
          <Switch>
            <Match when={voiceSession.state.choicesStatus === "loading"}>
              <p class={styles.statusLine} role="status">
                {messages().choicesLoading}
              </p>
            </Match>
            <Match when={voiceSession.state.choicesStatus === "error"}>
              <div class={styles.statusLine}>
                <Show when={choicesMessage()}>
                  {(message) => (
                    <p class={styles.error} role="alert">
                      {message().text}
                    </p>
                  )}
                </Show>
                {retry()}
                <ErrorDetail detail={choicesMessage()?.details} label={messages().errorDetails} />
              </div>
            </Match>
            <Match when={voiceSession.state.setupMode === "parts"}>
              <SpeechStageChips
                stage="input"
                label={messages().recognition}
                browser={messages().browserSpeech}
                supported={recognitionSupported}
                disabled={active()}
                error={problemText("save.speechInput") ?? resolutionError("input")}
                hint={
                  <Show when={voiceSession.state.speechInput === "client"}>
                    <p id={browserDescriptionId} class={styles.hint}>
                      {recognitionSupported
                        ? messages().browserSpeechPrivacy
                        : messages().browserRecognitionUnavailable}
                    </p>
                  </Show>
                }
                hintId={voiceSession.state.speechInput === "client" ? browserDescriptionId : undefined}
                onSave={onSetupSave("save.speechInput")}
              />
              <ChoiceChips
                label={messages().languageModel}
                disabled={active()}
                error={modelError()}
                retry={
                  voiceSession.state.voiceStatus === "error" && unplacedVoiceError() !== null ? retry() : undefined
                }
                onSave={onSetupSave("save.choice")}
              />
              <SpeechStageChips
                stage="output"
                label={messages().synthesisModel}
                browser={messages().browserSpeech}
                off={messages().speechOff}
                supported={synthesisSupported}
                disabled={active()}
                error={problemText("save.speechOutput") ?? resolutionError("output")}
                hint={
                  <Switch>
                    <Match when={voiceSession.state.speechOff}>
                      <p id={speechOffHintId} class={styles.hint}>
                        {messages().speechOffHint}
                      </p>
                    </Match>
                    <Match when={voiceSession.state.speechOutput === "client" && !synthesisSupported}>
                      <p class={styles.hint}>{messages().browserSynthesisUnavailable}</p>
                    </Match>
                  </Switch>
                }
                hintId={voiceSession.state.speechOff ? speechOffHintId : undefined}
                onSave={onSetupSave("save.speechOutput")}
              />
            </Match>
            <Match when={true}>
              <ChoiceChips
                label={messages().gatewayModel}
                disabled={active()}
                error={modelError()}
                retry={
                  voiceSession.state.voiceStatus === "error" && unplacedVoiceError() !== null ? retry() : undefined
                }
                onSave={onSetupSave("save.choice")}
              />
            </Match>
          </Switch>
          <Field label={messages().voiceLanguage} for={languageId} error={shownLanguageError()}>
            {(errorId) => (
              <input
                id={languageId}
                class={`${styles.textField} ${styles.languageField}`}
                type="text"
                disabled={active()}
                value={tag()}
                // The example shows the BCP 47 format once the field is cleared.
                placeholder={messages().voiceLanguageExample}
                onInput={(event) => {
                  setTag(event.currentTarget.value);
                  clearLanguageError();
                }}
                // Flush before a close or connect click can use the saved preference.
                onBlur={saveLanguage}
                aria-invalid={shownLanguageError() !== null}
                aria-describedby={errorId()}
                spellcheck={false}
                autocapitalize="none"
              />
            )}
          </Field>
          <Show
            when={
              pickersShown() &&
              voiceSession.state.setupMode === "parts" &&
              voiceSession.state.speechOutput === "client" &&
              !voiceSession.state.speechOff &&
              synthesisSupported
            }
          >
            <Field label={messages().speakingVoice} for={browserVoiceId} error={problemText("save.browserVoiceURI")}>
              {(errorId) => (
                <Picker>
                  <select
                    id={browserVoiceId}
                    disabled={active()}
                    value={browserVoice()}
                    onChange={(event) => {
                      try {
                        voiceSession.selectBrowserVoice(event.currentTarget.value);
                        issues.resolve("save.browserVoiceURI");
                      } catch (err) {
                        event.currentTarget.value = browserVoice();
                        report("save.browserVoiceURI", "saveFailed", err);
                      }
                    }}
                    aria-describedby={errorId()}
                  >
                    <option value="" selected={browserVoice() === ""}>
                      {messages().browserVoiceDefault}
                    </option>
                    {/* Keyed by URI: a refreshed voice list keeps each option, so the selection survives. */}
                    <For each={matchingBrowserVoices().map((voice) => voice.voiceURI)}>
                      {(uri) => (
                        <option value={uri} selected={browserVoice() === uri}>
                          {browserVoiceLabels().get(uri)}
                        </option>
                      )}
                    </For>
                  </select>
                </Picker>
              )}
            </Field>
            <Field label={messages().speakingSpeed} for={speedId} error={problemText("save.browserSpeechRate")}>
              {(errorId) => (
                <Picker>
                  <select
                    id={speedId}
                    disabled={active()}
                    value={voiceSession.state.browserSpeechRate}
                    onChange={(event) => {
                      try {
                        voiceSession.selectBrowserSpeechRate(Number(event.currentTarget.value));
                        issues.resolve("save.browserSpeechRate");
                      } catch (err) {
                        event.currentTarget.value = String(voiceSession.state.browserSpeechRate);
                        report("save.browserSpeechRate", "saveFailed", err);
                      }
                    }}
                    aria-describedby={errorId()}
                  >
                    <For each={BROWSER_SPEECH_RATES}>{(rate) => <option value={rate}>{`${rate}×`}</option>}</For>
                  </select>
                </Picker>
              )}
            </Field>
          </Show>
          <Show when={pickersShown() && speakingVoicesShown()}>
            <Field
              label={messages().speakingVoice}
              for={speakingVoiceId}
              error={speakingVoiceError()}
              retry={voiceSession.state.voiceStatus === "error" ? retry() : undefined}
            >
              {(errorId) => (
                <Picker>
                  <select
                    id={speakingVoiceId}
                    disabled={
                      active() ||
                      voiceSession.state.choicesStatus !== "ready" ||
                      voiceSession.state.voiceStatus !== "ready"
                    }
                    value={voiceSession.state.voiceName ?? ""}
                    onChange={(event) => {
                      try {
                        voiceSession.selectSpeakingVoice(event.currentTarget.value);
                        issues.resolve("save.voiceName");
                      } catch (err) {
                        event.currentTarget.value = voiceSession.state.voiceName ?? "";
                        report("save.voiceName", "saveFailed", err);
                      }
                    }}
                    aria-describedby={errorId()}
                  >
                    <option value="">
                      {voiceSession.defaultSpeakingVoice === ""
                        ? messages().speakingVoiceDefault
                        : messages().speakingVoiceNamedDefault.replace("{voice}", voiceSession.defaultSpeakingVoice)}
                    </option>
                    <For each={voiceSession.speakingVoices}>{(name) => <option value={name}>{name}</option>}</For>
                  </select>
                </Picker>
              )}
            </Field>
          </Show>
          {/* The URL shows even when the gateway fails, for support reports; the build once its info loads. */}
          <div class={`${styles.field} ${styles.gatewayIdentity}`}>
            <p class={styles.label}>{messages().voiceGateway}</p>
            <p class={styles.hint}>
              {/* Without the base URL's trailing slash, as Android shows it. */}
              {[configuredVoiceGatewayURL().replace(/\/$/, ""), gatewayBuild()].filter(Boolean).join(" · ")}
            </p>
          </div>
        </div>
      </section>
      <section class={styles.group} aria-labelledby={displayHeadingId}>
        <h2 id={displayHeadingId} class={styles.heading}>
          {messages().displaySection}
        </h2>
        <div class={styles.fieldGrid}>
          <div>
            <label class={styles.switchRow}>
              <span>{messages().showReasoning}</span>
              <input
                type="checkbox"
                role="switch"
                class={styles.switch}
                checked={voiceSession.state.showReasoning}
                aria-describedby={reasoningError() === null ? undefined : reasoningErrorId}
                onChange={(event) => {
                  const next = event.currentTarget.checked;
                  try {
                    voiceSession.setShowReasoning(next);
                    issues.resolve("save.showReasoning");
                  } catch (err) {
                    event.currentTarget.checked = !next;
                    report("save.showReasoning", "reasoningSaveFailed", err);
                  }
                }}
              />
            </label>
            <FieldError id={reasoningErrorId} message={reasoningError()} />
          </div>
          <div>
            <label class={styles.switchRow}>
              <span>{messages().showUsageStats}</span>
              <input
                type="checkbox"
                role="switch"
                class={styles.switch}
                checked={voiceSession.state.showUsageStats}
                aria-describedby={usageError() === null ? undefined : usageErrorId}
                onChange={(event) => {
                  const next = event.currentTarget.checked;
                  try {
                    voiceSession.setShowUsageStats(next);
                    issues.resolve("save.showUsageStats");
                  } catch (err) {
                    event.currentTarget.checked = !next;
                    report("save.showUsageStats", "usageSaveFailed", err);
                  }
                }}
              />
            </label>
            <FieldError id={usageErrorId} message={usageError()} />
          </div>
        </div>
      </section>
      <details class={styles.credits} onToggle={(event) => setCreditsOpen(event.currentTarget.open)}>
        <summary>{messages().credits}</summary>
        <Show when={creditsOpen()}>
          <ThinkingMusicPreview active={active()} visible={props.visible !== false} messages={messages} />
        </Show>
        <p>{messages().musicComposer}</p>
        <p>{messages().musicArranger}</p>
      </details>
    </div>
  );
}

/** The setup controls, which share one save failure at a time. */
const SETUP_SAVE_KEYS = ["save.choice", "save.setupMode", "save.speechInput", "save.speechOutput"] as const;

type SetupSaveKey = (typeof SETUP_SAVE_KEYS)[number];

/** A stacked label, its control, optional hint, and the error the control owns. */
function Field(props: {
  label: string;
  for: string;
  error: string | null;
  hint?: JSX.Element;
  retry?: JSX.Element;
  /** Receives the error's ID while an error is shown, for the control's aria-describedby. */
  children: (errorId: Accessor<string | undefined>) => JSX.Element;
}) {
  const errorId = createUniqueId();
  return (
    <div class={styles.field}>
      <label class={styles.label} for={props.for}>
        {props.label}
      </label>
      {props.children(() => (props.error === null ? undefined : errorId))}
      {props.hint}
      <FieldError id={errorId} message={props.error} retry={props.retry} />
    </div>
  );
}

function FieldError(props: { id: string; message: string | null; retry?: JSX.Element }) {
  return (
    <Show when={props.message}>
      {(message) => (
        <div class={styles.errorLine}>
          <p id={props.id} class={styles.error} role="alert">
            {message()}
          </p>
          {props.retry}
        </div>
      )}
    </Show>
  );
}

/** An outlined native select with a Material dropdown arrow. */
function Picker(props: { children: JSX.Element }) {
  return (
    <div class={styles.picker}>
      {props.children}
      <span class={styles.pickerArrow}>
        <VoiceIcon name="arrowDropDown" />
      </span>
    </div>
  );
}

function ThinkingMusicPreview(props: { active: boolean; visible: boolean; messages: Accessor<VoiceSettingsMessages> }) {
  const [playing, setPlaying] = createSignal(false);
  const [error, setError] = createSignal(false);
  const preview = new WebAudioThinkingEarcon({
    onPlaybackChange: (playing, error) => {
      setPlaying(playing);
      setError(error !== null);
    },
  });
  createEffect(() => {
    if (props.active || !props.visible) preview.setThinking(false);
  });
  onCleanup(() => preview.dispose());
  return (
    <>
      <div class={styles.preview}>
        <span>{props.messages().thinkingMusic}</span>
        <button
          type="button"
          class={`${controls.control} ${controls.outlined}`}
          disabled={props.active || !props.visible}
          aria-label={playing() ? props.messages().stopMusicLabel : props.messages().playMusicLabel}
          title={playing() ? props.messages().stopMusicLabel : props.messages().playMusicLabel}
          onClick={() => {
            if (playing()) preview.setThinking(false);
            else {
              preview.prepare();
              preview.setThinking(true);
            }
          }}
        >
          <VoiceIcon name={playing() ? "stop" : "playArrow"} />
        </button>
      </div>
      <Show when={error()}>
        <p class={styles.previewError} role="alert">
          {props.messages().musicPlaybackError}
        </p>
      </Show>
    </>
  );
}

type ChipOption = { value: string; label: string; disabled: boolean };

/** A labelled radio group of wrapping filter chips, its hint, and the error it owns. */
function ChipField(props: {
  label: string;
  options: readonly ChipOption[];
  selected: string;
  disabled: boolean;
  error: string | null;
  hint?: JSX.Element;
  hintId?: string;
  retry?: JSX.Element;
  /** Saves the picked value, throwing when it cannot be saved. */
  onSelect: (value: string) => void;
  onSave: (problem: VoiceProblem | null) => void;
}) {
  const name = createUniqueId();
  const labelId = createUniqueId();
  const errorId = createUniqueId();
  // Keyed by value, so a chip keeps its element, and focus, when others come and go.
  const byValue = createMemo(() => new Map(props.options.map((option) => [option.value, option])));
  const values = createMemo(() => props.options.map((option) => option.value));
  let group!: HTMLDivElement;
  return (
    <div class={styles.field}>
      <span id={labelId} class={styles.label}>
        {props.label}
      </span>
      <div
        ref={group}
        class={styles.chips}
        role="radiogroup"
        aria-labelledby={labelId}
        aria-describedby={
          [props.error === null ? undefined : errorId, props.hintId].filter(Boolean).join(" ") || undefined
        }
      >
        <For each={values()}>
          {(value) => (
            <label class={styles.chip}>
              <input
                type="radio"
                name={name}
                value={value}
                checked={props.selected === value}
                disabled={props.disabled || byValue().get(value)?.disabled === true}
                onChange={() => {
                  try {
                    props.onSelect(value);
                    props.onSave(null);
                  } catch (err) {
                    // A native radio checks itself before change; restore the effective choice.
                    for (const radio of group.querySelectorAll("input")) radio.checked = radio.value === props.selected;
                    props.onSave(voiceProblem("saveFailed", err));
                  }
                }}
              />
              <span class={styles.chipCheck}>
                <VoiceIcon name="check" />
              </span>
              <span class={styles.chipLabel}>{byValue().get(value)?.label}</span>
            </label>
          )}
        </For>
      </div>
      {props.hint}
      <FieldError id={errorId} message={props.error} retry={props.retry} />
    </div>
  );
}

function ChoiceChips(props: {
  label: string;
  disabled: boolean;
  error: string | null;
  retry: JSX.Element | undefined;
  onSave: (problem: VoiceProblem | null) => void;
}) {
  const selected = () => voiceSession.state.choiceIDs[voiceSession.transport] ?? "";
  // Discovery falls back from a withdrawn choice, so only an empty list leaves no chip checked.
  const options = createMemo(() =>
    voiceSession
      .choicesForSetup(voiceSession.state.setupMode)
      .map((choice) => ({ value: choice.id, label: choice.label, disabled: false })),
  );
  return (
    <ChipField
      label={props.label}
      options={options()}
      selected={selected()}
      disabled={props.disabled || voiceSession.state.choicesStatus !== "ready"}
      error={props.error}
      retry={props.retry}
      onSelect={(value) => voiceSession.selectChoice(value)}
      onSave={props.onSave}
    />
  );
}

function SpeechStageChips(props: {
  stage: SpeechStage;
  label: string;
  browser: string;
  /** The label of the no-sound choice; only the output stage offers it. */
  off?: string;
  supported: boolean;
  disabled: boolean;
  error: string | null;
  hint: JSX.Element;
  hintId?: string;
  onSave: (problem: VoiceProblem | null) => void;
}) {
  const selected = () =>
    props.stage === "output" && voiceSession.state.speechOff
      ? "off"
      : voiceSession.speech[props.stage] === "client"
        ? "browser"
        : voiceSession.composableChoice
          ? `model:${voiceSession.state.speechModelIDs[props.stage] ?? ""}`
          : "gateway";
  const options = createMemo(() => {
    const models = voiceSession.state.speechModels[props.stage];
    const fixed = voiceSession.state.choices.find(
      (choice) => choice.id === voiceSession.state.choiceIDs[voiceSession.transport],
    );
    const fixedStage = !voiceSession.composableChoice && fixed?.transports.includes("webrtc") ? fixed : null;
    const options: ChipOption[] = [];
    if (fixedStage !== null) options.push({ value: "gateway", label: fixedStage.label, disabled: false });
    options.push({ value: "browser", label: props.browser, disabled: !props.supported });
    for (const model of models) options.push({ value: `model:${model.id}`, label: model.label, disabled: false });
    if (props.off !== undefined) options.push({ value: "off", label: props.off, disabled: false });
    return options;
  });
  return (
    <ChipField
      label={props.label}
      options={options()}
      selected={selected()}
      disabled={props.disabled || voiceSession.state.choicesStatus === "loading"}
      error={props.error}
      hint={props.hint}
      hintId={props.hintId}
      onSelect={(value) =>
        voiceSession.selectSpeechStage(
          props.stage,
          value === "off" ? "off" : value === "browser" ? "client" : "gateway",
          value.startsWith("model:") ? value.slice(6) : null,
        )
      }
      onSave={props.onSave}
    />
  );
}
