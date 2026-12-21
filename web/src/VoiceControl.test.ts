// Tests control WebSocket counting, resume, resend, and the end of a session that cannot resume.

import { afterEach, beforeEach, describe, it } from "node:test";
import { expect, vi } from "../tests/expect";
import { CONTROL_RESUME_WINDOW_MS, ControlChannel, type ControlEnd } from "./VoiceControl";

class FakeSocket {
  static readonly OPEN = 1;
  readyState = 0;
  readonly sent: string[] = [];
  closed: number | null = null;
  onopen: (() => void) | null = null;
  onmessage: ((event: MessageEvent<unknown>) => void) | null = null;
  onclose: ((event: CloseEvent) => void) | null = null;

  open(): void {
    this.readyState = 1;
    this.onopen?.();
  }
  send(text: string): void {
    this.sent.push(text);
  }
  close(code: number): void {
    this.closed = code;
    this.readyState = 3;
  }
  receive(value: unknown): void {
    this.onmessage?.(new MessageEvent("message", { data: JSON.stringify(value) }));
  }
  drop(code: number): void {
    this.readyState = 3;
    this.onclose?.(new CloseEvent("close", { code }));
  }
  kinds(): string[] {
    return this.sent.map((text) => (JSON.parse(text) as { kind: string }).kind);
  }
}

interface Harness {
  channel: ControlChannel;
  sockets: FakeSocket[];
  messages: string[];
  ended: Array<{ end: ControlEnd; code: number }>;
  resumed: number;
  dialFails: boolean;
}

function harness(): Harness {
  const h: Harness = {
    channel: null as unknown as ControlChannel,
    sockets: [],
    messages: [],
    ended: [],
    resumed: 0,
    dialFails: false,
  };
  h.channel = new ControlChannel(
    () => {
      if (h.dialFails) return Promise.reject(new Error("offline"));
      const socket = new FakeSocket();
      h.sockets.push(socket);
      return Promise.resolve(socket as unknown as WebSocket);
    },
    {
      open: () => h.channel.send(JSON.stringify({ kind: "session.setup" })),
      message: (text) => h.messages.push((JSON.parse(text) as { kind: string }).kind),
      resuming: () => {},
      resumed: () => h.resumed++,
      ended: (end, code) => h.ended.push({ end, code }),
    },
  );
  return h;
}

// Starts a session that received session.ready with token "t1".
async function ready(h: Harness): Promise<FakeSocket> {
  await h.channel.start();
  const socket = h.sockets[0]!;
  socket.open();
  socket.receive({ kind: "session.status", message: "Loading" });
  socket.receive({ kind: "session.ready", resumeToken: "t1" });
  return socket;
}

beforeEach(() => {
  vi.stubGlobal("WebSocket", FakeSocket);
  vi.useFakeTimers();
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe("ControlChannel", () => {
  it("resumes a dropped connection and resends what the gateway missed", async () => {
    const h = harness();
    const first = await ready(h);
    h.channel.send(JSON.stringify({ kind: "user.message", text: "a" }));
    first.drop(1006);
    // Sent while resuming, it waits for the new connection.
    expect(h.channel.send(JSON.stringify({ kind: "user.message", text: "b" }))).toBe(true);
    await vi.advanceTimersByTimeAsync(0);
    const second = h.sockets[1]!;
    second.open();
    expect(JSON.parse(second.sent[0]!)).toEqual({ kind: "session.resume", resumeToken: "t1", received: 2 });
    // The gateway received session.setup and "a" only.
    second.receive({ kind: "session.resumed", resumeToken: "t2", received: 2 });
    expect(second.sent.slice(1).map((text) => JSON.parse(text) as unknown)).toEqual([
      { kind: "user.message", text: "b" },
    ]);
    expect(h.resumed).toBe(1);
    second.receive({ kind: "turn.status", state: "idle" });
    expect(h.messages).toEqual(["session.status", "session.ready", "turn.status"]);
    // The next resume carries the new token and the new count.
    second.drop(1006);
    await vi.advanceTimersByTimeAsync(0);
    h.sockets[2]!.open();
    expect(JSON.parse(h.sockets[2]!.sent[0]!)).toEqual({ kind: "session.resume", resumeToken: "t2", received: 3 });
    expect(h.ended).toEqual([]);
  });

  it("sends a report outside the resume sequence, only while a connection carries the session", async () => {
    const h = harness();
    await h.channel.start();
    const first = h.sockets[0]!;
    const report = JSON.stringify({ kind: "peer.playback" });
    expect(h.channel.sendUnsequenced(report)).toBe(false);
    // Opening sends session.setup.
    first.open();
    first.receive({ kind: "session.ready", resumeToken: "t1" });
    // More reports than the outbox holds leave the sequence alone.
    for (let i = 0; i < 300; i++) expect(h.channel.sendUnsequenced(report)).toBe(true);
    first.drop(1006);
    // Dropped while resuming, it never reaches the next connection.
    expect(h.channel.sendUnsequenced(report)).toBe(false);
    await vi.advanceTimersByTimeAsync(0);
    const second = h.sockets[1]!;
    second.open();
    expect(h.channel.sendUnsequenced(report)).toBe(false);
    expect(JSON.parse(second.sent[0]!)).toEqual({ kind: "session.resume", resumeToken: "t1", received: 1 });
    // The gateway missed session.setup; the resume sends it again and no report.
    second.receive({ kind: "session.resumed", resumeToken: "t2", received: 0 });
    expect(second.kinds()).toEqual(["session.resume", "session.setup"]);
    expect(h.ended).toEqual([]);
    expect(h.channel.sendUnsequenced(report)).toBe(true);
    expect(second.kinds()).toEqual(["session.resume", "session.setup", "peer.playback"]);
  });

  it("ends when the gateway rejects the resume", async () => {
    const h = harness();
    (await ready(h)).drop(1006);
    await vi.advanceTimersByTimeAsync(0);
    const second = h.sockets[1]!;
    second.open();
    second.receive({ kind: "error", message: "session cannot resume" });
    expect(h.ended).toEqual([{ end: "lost", code: 1006 }]);
    expect(second.closed).toBe(1000);
    expect(h.channel.send("{}")).toBe(false);
  });

  it("ends when it cannot resend a message the gateway missed", async () => {
    const h = harness();
    (await ready(h)).drop(1006);
    await vi.advanceTimersByTimeAsync(0);
    h.sockets[1]!.open();
    h.sockets[1]!.receive({ kind: "session.resumed", resumeToken: "t2", received: 5 });
    expect(h.ended).toEqual([{ end: "lost", code: 1006 }]);
  });

  it("retries until the resume window ends", async () => {
    const h = harness();
    (await ready(h)).drop(1006);
    h.dialFails = true;
    await vi.advanceTimersByTimeAsync(CONTROL_RESUME_WINDOW_MS - 1);
    expect(h.ended).toEqual([]);
    await vi.advanceTimersByTimeAsync(2000);
    expect(h.ended).toEqual([{ end: "lost", code: 1006 }]);
    expect(h.sockets).toHaveLength(1);
  });

  it("replaces a stalled resume attempt", async () => {
    const h = harness();
    (await ready(h)).drop(1006);
    await vi.advanceTimersByTimeAsync(0);
    // The upgrade never completes.
    await vi.advanceTimersByTimeAsync(5000);
    expect(h.sockets[1]!.closed).toBe(4000);
    await vi.advanceTimersByTimeAsync(0);
    expect(h.sockets).toHaveLength(3);
  });

  it("does not resume before session.ready", async () => {
    const h = harness();
    await h.channel.start();
    h.sockets[0]!.open();
    h.sockets[0]!.drop(1006);
    expect(h.ended).toEqual([{ end: "lost", code: 1006 }]);
    await vi.advanceTimersByTimeAsync(CONTROL_RESUME_WINDOW_MS);
    expect(h.sockets).toHaveLength(1);
  });

  it("ends on a normal close from the gateway", async () => {
    const h = harness();
    (await ready(h)).drop(1000);
    expect(h.ended).toEqual([{ end: "closed", code: 1000 }]);
  });

  it("does not resume a gateway that shuts down", async () => {
    const h = harness();
    (await ready(h)).drop(1001);
    expect(h.ended).toEqual([{ end: "lost", code: 1001 }]);
    await vi.advanceTimersByTimeAsync(CONTROL_RESUME_WINDOW_MS);
    expect(h.sockets).toHaveLength(1);
  });

  it("moves a ready session to a new connection on request", async () => {
    const h = harness();
    expect(h.channel.reconnect()).toBe(false);
    const first = await ready(h);
    expect(h.channel.reconnect()).toBe(true);
    expect(first.closed).toBe(4000);
    // The close of the replaced connection does not start a second resume.
    first.drop(4000);
    await vi.advanceTimersByTimeAsync(0);
    expect(h.sockets).toHaveLength(2);
    expect(h.channel.reconnect()).toBe(false);
  });

  it("ends a session after the gateway's last messages", async () => {
    const h = harness();
    const socket = await ready(h);
    expect(h.channel.end()).toBe(true);
    expect(socket.kinds().at(-1)).toBe("session.close");
    socket.receive({ kind: "session.usage" });
    expect(h.messages.at(-1)).toBe("session.usage");
    // The session accepts relayed messages meanwhile, but no new connection.
    expect(h.channel.send("{}")).toBe(true);
    expect(h.channel.reconnect()).toBe(false);
    expect(socket.closed).toBeNull();
    socket.drop(1000);
    expect(h.ended).toEqual([{ end: "closed", code: 1000 }]);
  });

  it("gives up on a gateway that does not end the session", async () => {
    for (const end of ["silent", "dropped"]) {
      const h = harness();
      const socket = await ready(h);
      expect(h.channel.end()).toBe(true);
      if (end === "dropped") socket.drop(1006);
      else await vi.advanceTimersByTimeAsync(5000);
      expect(h.ended).toEqual([{ end: "lost", code: 1006 }]);
      await vi.advanceTimersByTimeAsync(CONTROL_RESUME_WINDOW_MS);
      expect(h.sockets).toHaveLength(1);
    }
  });

  it("cannot end a session that is not ready or resumes", async () => {
    const h = harness();
    await h.channel.start();
    h.sockets[0]!.open();
    expect(h.channel.end()).toBe(false);
    h.sockets[0]!.receive({ kind: "session.ready", resumeToken: "t1" });
    h.sockets[0]!.drop(1006);
    expect(h.channel.end()).toBe(false);
    h.channel.close();
    expect(h.ended).toEqual([]);
  });

  it("closes the session with status 1000", async () => {
    const h = harness();
    const socket = await ready(h);
    h.channel.close();
    expect(socket.closed).toBe(1000);
    expect(h.channel.send("{}")).toBe(false);
    expect(h.ended).toEqual([]);
  });

  it("rejects a message before session.ready without an open connection", async () => {
    const h = harness();
    await h.channel.start();
    expect(h.channel.send("{}")).toBe(false);
    h.sockets[0]!.open();
    expect(h.sockets[0]!.kinds()).toEqual(["session.setup"]);
  });
});
