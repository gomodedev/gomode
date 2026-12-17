// Tests the browser voice-mode chime notes, their order, and a session's chime lifecycle.

import { afterEach, beforeEach, describe, it } from "node:test";
import { expect, vi } from "../tests/expect";

import { VoiceModeChime, WebAudioVoiceChime, type VoiceChimeNote } from "./VoiceChime";

const notes: Array<{ frequency: number; start: number; stop: number }> = [];

class FakeAudioContext {
  readonly currentTime = 2;
  readonly destination = {} as AudioDestinationNode;
  readonly state = "running";

  createGain(): GainNode {
    return {
      connect: (destination: AudioNode) => destination,
      gain: {
        linearRampToValueAtTime: () => {},
        setValueAtTime: () => {},
      },
    } as unknown as GainNode;
  }

  createOscillator(): OscillatorNode {
    const note = { frequency: 0, start: 0, stop: 0 };
    notes.push(note);
    return {
      connect: (destination: AudioNode) => destination,
      frequency: {
        setValueAtTime: (value: number) => {
          note.frequency = value;
        },
      },
      start: (when: number) => {
        note.start = when;
      },
      stop: (when: number) => {
        note.stop = when;
      },
      type: "sine",
    } as unknown as OscillatorNode;
  }

  resume(): Promise<void> {
    return Promise.resolve();
  }
}

describe("WebAudioVoiceChime", () => {
  beforeEach(() => {
    notes.length = 0;
    vi.stubGlobal("AudioContext", FakeAudioContext as unknown as typeof AudioContext);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("rises to start and falls to end, each note after the one before", () => {
    const chime = new WebAudioVoiceChime();

    chime.play("connecting");
    chime.play("connected");
    chime.play("disconnecting");
    chime.play("disconnected");

    expect(notes.map((note) => note.frequency)).toEqual([523.25, 659.25, 659.25, 523.25]);
    // Each note starts after the one before ends, though all were asked for at once.
    for (let i = 1; i < notes.length; i++)
      expect(notes[i]?.start).toBeGreaterThan(notes[i - 1]?.stop ?? Number.POSITIVE_INFINITY);
  });
});

describe("VoiceModeChime", () => {
  it("chimes a session's start and end once each and stays silent through recovery", () => {
    const played: VoiceChimeNote[] = [];
    const chime = new VoiceModeChime({ prepare: () => {}, play: (note) => played.push(note) }, () => true);

    chime.ending();
    chime.connected();
    chime.started();
    chime.started();
    chime.connected();
    chime.connected();
    chime.ending();
    chime.ending();
    chime.ended();
    chime.ended();

    expect(played).toEqual(["connecting", "connected", "disconnecting", "disconnected"]);
  });

  it("drops an end's completion once a new start began", () => {
    const played: VoiceChimeNote[] = [];
    const chime = new VoiceModeChime({ prepare: () => {}, play: (note) => played.push(note) }, () => true);

    chime.started();
    chime.ending();
    chime.started();
    chime.ended();

    expect(played).toEqual(["connecting", "disconnecting", "connecting"]);
  });

  it("completes an end only if its command was audible", () => {
    const played: VoiceChimeNote[] = [];
    let audible = false;
    const chime = new VoiceModeChime({ prepare: () => {}, play: (note) => played.push(note) }, () => audible);

    chime.started();
    chime.ending();
    audible = true;
    chime.ended();

    expect(played).toEqual([]);
  });
});
