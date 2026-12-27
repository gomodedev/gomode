// Browser recognition and synthesis with platform-specific utterance and restart handling.

import type { ErrorCause, ErrorDescription } from "./Errors";
import { voiceProblem, type VoiceProblem } from "./VoiceIssues";

/** Match a browser voice to a language without restricting its region. */
export function browserVoiceMatchesLanguage(voice: SpeechSynthesisVoice, languageTag: string): boolean {
  return voice.lang.toLowerCase().split(/[-_]/u)[0] === languageTag.toLowerCase().split(/[-_]/u)[0];
}

export interface RecognitionResultEvent {
  resultIndex: number;
  results: ArrayLike<{ isFinal: boolean; 0: { transcript: string } }>;
}

export interface BrowserRecognition {
  continuous: boolean;
  interimResults: boolean;
  lang: string;
  maxAlternatives: number;
  unspokenPunctuation?: boolean;
  onstart: (() => void) | null;
  onend: (() => void) | null;
  onerror: ((event: { error: string }) => void) | null;
  onresult: ((event: RecognitionResultEvent) => void) | null;
  start(): void;
  abort(): void;
}

type RecognitionConstructor = new () => BrowserRecognition;

function recognitionConstructor(): RecognitionConstructor | null {
  // Ordinary Firefox installations do not enable recognition. Constructor
  // presence in other browsers does not promise an installed language model.
  if (/Firefox\//i.test(navigator.userAgent)) return null;
  const host = window as Window & {
    SpeechRecognition?: RecognitionConstructor;
    webkitSpeechRecognition?: RecognitionConstructor;
  };
  return host.SpeechRecognition ?? host.webkitSpeechRecognition ?? null;
}

export function browserRecognitionAvailable(): boolean {
  return recognitionConstructor() !== null;
}

export function browserSynthesisAvailable(): boolean {
  return "speechSynthesis" in window && typeof SpeechSynthesisUtterance !== "undefined";
}

/** iOS recognition can stall after UI audio playback; omit voice-mode chimes. */
export function browserSpeechAvoidsChimes(): boolean {
  return (
    /iPad|iPhone|iPod/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1)
  );
}

// Web Speech reports failures as error codes rather than exceptions.
function speechError(code: string): ErrorDescription {
  const cause: ErrorCause =
    code === "network"
      ? "network"
      : code === "not-allowed" || code === "service-not-allowed"
        ? "permission"
        : code === "audio-capture" || code === "audio-busy"
          ? "device"
          : code === "language-not-supported" ||
              code === "language-unavailable" ||
              code === "synthesis-unavailable" ||
              code === "voice-unavailable"
            ? "unsupported"
            : "unexpected";
  return { cause, retryAfterSeconds: null, detail: null };
}

interface SpeechCallbacks {
  nextSpeech(): string | null;
  listening(value: boolean): void;
  speaking(value: boolean): void;
  interim(text: string): void;
  final(text: string): void;
  error(problem: VoiceProblem, permissionDenied: boolean): void;
}

export class BrowserSpeech {
  private recognition: BrowserRecognition | null = null;
  private accepting = false;
  private wantsListening = false;
  private disposed = false;
  private restartTimer: ReturnType<typeof setTimeout> | null = null;
  private startupTimer: ReturnType<typeof setTimeout> | null = null;
  private utterance: SpeechSynthesisUtterance | null = null;
  private voicesCleanup: (() => void) | null = null;
  // Retain only the current fragment, including while saved voices load.
  private pendingSpeech: string | null = null;
  private boundaryTimer: ReturnType<typeof setTimeout> | null = null;
  private activityTimer: ReturnType<typeof setTimeout> | null = null;
  private abortTimer: ReturnType<typeof setTimeout> | null = null;

  constructor(
    private readonly languageTag: string,
    private voiceURI: string,
    private readonly rate: number,
    private readonly callbacks: SpeechCallbacks,
  ) {}

  listen(): void {
    if (this.disposed) return;
    this.wantsListening = true;
    if (this.recognition === null && this.restartTimer === null) this.startRecognition();
  }

  stopListening(): void {
    const recognition = this.accepting ? this.recognition : null;
    this.wantsListening = false;
    this.accepting = false;
    this.clearTimers();
    this.callbacks.listening(false);
    if (recognition !== null) {
      this.abortTimer = setTimeout(() => {
        this.abortTimer = null;
        if (!this.disposed && this.recognition === recognition) {
          this.wantsListening = false;
          this.callbacks.error(voiceProblem("browserSpeechDidNotStop", null), false);
        }
      }, 5000);
      recognition.abort();
    }
  }

  speak(): void {
    if (this.disposed) return;
    if (this.utterance === null && this.voicesCleanup === null) this.startSpeaking();
  }

  stopSpeaking(): void {
    this.voicesCleanup?.();
    this.voicesCleanup = null;
    const active = this.utterance !== null;
    // Revoke playback identity before cancel(), which may dispatch callbacks.
    this.utterance = null;
    this.pendingSpeech = null;
    if (active) window.speechSynthesis.cancel();
  }

  private startSpeaking(): void {
    try {
      const text = this.pendingSpeech ?? this.callbacks.nextSpeech();
      if (text === null) {
        this.callbacks.speaking(false);
        return;
      }
      this.pendingSpeech = text;
      const utterance = new SpeechSynthesisUtterance(text);
      utterance.lang = this.languageTag;
      utterance.rate = this.rate;
      const voices = window.speechSynthesis.getVoices();
      if (this.voiceURI !== "" && voices.length === 0) {
        // Chrome loads voices asynchronously on a fresh page. Keep the first
        // fragment queued until discovery completes, then speak with the
        // browser default when the voices never load.
        if (this.voicesCleanup !== null) return;
        const ready = () => {
          if (window.speechSynthesis.getVoices().length === 0) return;
          this.voicesCleanup?.();
          this.voicesCleanup = null;
          this.startSpeaking();
        };
        const timer = setTimeout(() => {
          this.voicesCleanup?.();
          this.voicesCleanup = null;
          this.voiceURI = "";
          this.startSpeaking();
        }, 5000);
        window.speechSynthesis.addEventListener("voiceschanged", ready);
        this.voicesCleanup = () => {
          clearTimeout(timer);
          window.speechSynthesis.removeEventListener("voiceschanged", ready);
        };
        this.callbacks.speaking(true);
        return;
      }
      // macOS includes novelty voices. Enumeration order and localService do
      // not indicate quality; honor the user's selection, or the browser
      // default when the browser no longer offers it.
      const voice =
        voices.find(
          (candidate) =>
            this.voiceURI !== "" &&
            candidate.voiceURI === this.voiceURI &&
            browserVoiceMatchesLanguage(candidate, this.languageTag),
        ) ?? voices.find((candidate) => candidate.default && browserVoiceMatchesLanguage(candidate, this.languageTag));
      if (voice) utterance.voice = voice;
      this.pendingSpeech = null;
      this.utterance = utterance;
      utterance.onend = () => {
        if (this.utterance !== utterance || this.disposed) return;
        this.utterance = null;
        this.startSpeaking();
      };
      utterance.onerror = (event) => {
        if (this.utterance !== utterance || this.disposed) return;
        this.stopSpeaking();
        this.callbacks.error({ action: "browserSynthesisFailed", cause: speechError(event.error) }, false);
      };
      this.callbacks.speaking(true);
      // Starting capture from the callback can fail and revoke this playback.
      if (this.disposed || this.utterance !== utterance) return;
      window.speechSynthesis.speak(utterance);
    } catch (error) {
      this.stopSpeaking();
      this.callbacks.error(voiceProblem("browserSynthesisFailed", error), false);
    }
  }

  close(): void {
    this.disposed = true;
    this.stopListening();
    if (this.abortTimer !== null) clearTimeout(this.abortTimer);
    this.abortTimer = null;
    if (this.recognition !== null) {
      this.recognition.onstart = null;
      this.recognition.onend = null;
      this.recognition.onerror = null;
      this.recognition.onresult = null;
      this.recognition = null;
    }
    this.stopSpeaking();
  }

  private startRecognition(): void {
    const Constructor = recognitionConstructor();
    if (Constructor === null) {
      this.callbacks.error(voiceProblem("browserRecognitionUnavailable", null), false);
      return;
    }
    const recognition = new Constructor();
    this.recognition = recognition;
    this.accepting = true;
    // textarea/DICTATION.md at 97dd5ec: Android's continuous mode exposes
    // overlapping partial results as finals. Use one-shot sessions there.
    recognition.continuous = !/Android/i.test(navigator.userAgent);
    recognition.interimResults = true;
    recognition.lang = this.languageTag;
    recognition.maxAlternatives = 1;
    if ("unspokenPunctuation" in recognition) recognition.unspokenPunctuation = true;
    let delivered = false;
    let final = "";
    let interim = "";
    const deliver = () => {
      if (delivered || !this.accepting || !this.wantsListening || final.trim() === "" || interim.trim() !== "") return;
      delivered = true;
      this.stopListening();
      this.callbacks.final(final.trim());
    };
    const watchActivity = () => {
      if (this.activityTimer !== null) clearTimeout(this.activityTimer);
      this.activityTimer = setTimeout(() => {
        if (final.trim() !== "") {
          interim = "";
          deliver();
          return;
        }
        // Silence is not a failure. Cycle the engine to recover silent stalls,
        // but wait for end before restarting. The abort watchdog catches hangs.
        this.stopListening();
        this.wantsListening = true;
      }, 30000);
    };
    this.callbacks.interim("");
    recognition.onstart = () => {
      if (this.recognition !== recognition || !this.accepting || !this.wantsListening) return;
      if (this.startupTimer !== null) clearTimeout(this.startupTimer);
      this.startupTimer = null;
      this.callbacks.listening(true);
      watchActivity();
    };
    recognition.onresult = (event) => {
      if (this.recognition !== recognition || !this.accepting || !this.wantsListening || delivered) return;
      // Results are a complete session snapshot, not new text. Replace the
      // interim suffix; never append overlapping Android partial hypotheses.
      watchActivity();
      if (this.boundaryTimer !== null) clearTimeout(this.boundaryTimer);
      this.boundaryTimer = null;
      final = "";
      interim = "";
      for (let index = 0; index < event.results.length; index++) {
        const result = event.results[index];
        if (!result) continue;
        const text = result[0].transcript;
        if (result.isFinal) final += text;
        else interim += text;
      }
      this.callbacks.interim((final + interim).trim());
      if (!recognition.continuous) deliver();
      else if (final.trim() !== "" && interim.trim() === "") {
        // Continuous engines can finalize a segment before the utterance ends.
        // Wait for a quiet boundary; later snapshots replace the whole draft.
        this.boundaryTimer = setTimeout(deliver, 800);
      }
    };
    recognition.onerror = (event) => {
      if (this.recognition !== recognition || !this.accepting || !this.wantsListening) return;
      if (event.error === "no-speech") return;
      this.stopListening();
      this.callbacks.error(
        { action: "browserRecognitionFailed", cause: speechError(event.error) },
        event.error === "not-allowed",
      );
    };
    recognition.onend = () => {
      if (this.recognition !== recognition) return;
      // End is a hard boundary. Preserve committed speech even when the
      // engine abandons its last unfinished hypothesis.
      interim = "";
      deliver();
      this.recognition = null;
      this.accepting = false;
      this.clearTimers();
      if (this.abortTimer !== null) clearTimeout(this.abortTimer);
      this.abortTimer = null;
      this.callbacks.listening(false);
      // Never start a replacement before end. A mute, turn, or disconnect
      // clears wantsListening and suppresses this restart.
      if (this.wantsListening && !this.disposed) {
        this.restartTimer = setTimeout(() => {
          this.restartTimer = null;
          if (this.wantsListening && !this.disposed) this.startRecognition();
        }, 250);
      }
    };
    this.startupTimer = setTimeout(() => {
      if (this.recognition !== recognition || !this.wantsListening) return;
      this.stopListening();
      this.callbacks.error(voiceProblem("browserSpeechDidNotStart", null), false);
    }, 5000);
    try {
      recognition.start();
    } catch (error) {
      this.recognition = null;
      this.stopListening();
      this.callbacks.error(voiceProblem("browserSpeechDidNotStart", error), false);
    }
  }

  private clearTimers(): void {
    if (this.restartTimer !== null) clearTimeout(this.restartTimer);
    if (this.startupTimer !== null) clearTimeout(this.startupTimer);
    this.restartTimer = null;
    this.startupTimer = null;
    if (this.boundaryTimer !== null) clearTimeout(this.boundaryTimer);
    if (this.activityTimer !== null) clearTimeout(this.activityTimer);
    this.boundaryTimer = null;
    this.activityTimer = null;
  }
}
