// Synthesizes the browser voice-mode start and end notes, each as its event happens.

const CHIME_GAIN = 0.12;
const NOTE_DURATION_SECONDS = 0.12;
const NOTE_GAP_SECONDS = 0.035;
const ATTACK_SECONDS = 0.012;

/**
 * The notes of the voice-mode chimes. Starting rises and ending falls: the first note of each marks the
 * command, the second its completion, so the time between them varies. Android's VoiceChimeNote matches.
 */
export type VoiceChimeNote = "connecting" | "connected" | "disconnecting" | "disconnected";

const NOTE_FREQUENCIES: Record<VoiceChimeNote, number> = {
  // A start command arrived.
  connecting: 523.25,
  // The gateway reported the session ready.
  connected: 659.25,
  // A hang-up command or failure arrived.
  disconnecting: 659.25,
  // The connection closed and the gateway closed its session.
  disconnected: 523.25,
};

export interface VoiceChimePlayer {
  prepare(): void;
  /** Plays note once the notes before it end. */
  play(note: VoiceChimeNote): void;
}

export class WebAudioVoiceChime implements VoiceChimePlayer {
  private context: AudioContext | null = null;
  // The context time from which the next note may start: the last note's end plus a gap.
  private nextStart = 0;

  prepare(): void {
    const context = this.audioContext();
    if (context.state === "suspended") {
      void context.resume().catch((error: unknown) => console.warn("Could not enable voice chimes", error));
    }
  }

  // Sessions play notes while they tear down; a sound that cannot play must not interrupt that.
  play(note: VoiceChimeNote): void {
    try {
      this.schedule(note);
    } catch (error) {
      console.warn("Could not play voice chime", error);
    }
  }

  private schedule(note: VoiceChimeNote): void {
    const context = this.audioContext();
    const noteStart = Math.max(context.currentTime, this.nextStart);
    const noteEnd = noteStart + NOTE_DURATION_SECONDS;
    this.nextStart = noteEnd + NOTE_GAP_SECONDS;
    const oscillator = context.createOscillator();
    const gain = context.createGain();
    oscillator.type = "sine";
    oscillator.frequency.setValueAtTime(NOTE_FREQUENCIES[note], noteStart);
    gain.gain.setValueAtTime(0, noteStart);
    gain.gain.linearRampToValueAtTime(CHIME_GAIN, noteStart + ATTACK_SECONDS);
    gain.gain.linearRampToValueAtTime(0, noteEnd);
    oscillator.connect(gain).connect(context.destination);
    oscillator.start(noteStart);
    oscillator.stop(noteEnd);
  }

  private audioContext(): AudioContext {
    this.context ??= new AudioContext();
    return this.context;
  }
}

/**
 * One session's chime lifecycle: a start, readiness, the end command, and its completion. Readiness plays
 * only after a start, so recovery plays nothing; the end plays only after a start, whether or not the
 * session became ready. A note plays only while audible() holds; the end's completion follows its command.
 */
export class VoiceModeChime {
  private readonly player: VoiceChimePlayer;
  private readonly audible: () => boolean;
  private phase: "idle" | "starting" | "connected" | "ending" = "idle";
  private endAudible = false;

  constructor(player: VoiceChimePlayer, audible: () => boolean) {
    this.player = player;
    this.audible = audible;
  }

  /** A start command: plays "connecting" unless the session already runs. */
  started(): void {
    if (this.phase === "starting" || this.phase === "connected") return;
    this.phase = "starting";
    if (this.audible()) this.player.play("connecting");
  }

  connected(): void {
    if (this.phase !== "starting") return;
    this.phase = "connected";
    if (this.audible()) this.player.play("connected");
  }

  /** The end command: plays "disconnecting" once per started session. */
  ending(): void {
    if (this.phase !== "starting" && this.phase !== "connected") return;
    this.phase = "ending";
    this.endAudible = this.audible();
    if (this.endAudible) this.player.play("disconnecting");
  }

  /** The end's completion: plays "disconnected" after ending(); after a new start it plays nothing. */
  ended(): void {
    if (this.phase !== "ending") return;
    this.phase = "idle";
    if (this.endAudible) this.player.play("disconnected");
  }
}
