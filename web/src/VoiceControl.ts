// The browser end of a voice gateway control WebSocket: counts messages and resumes a dropped connection.

import {
  MessageKindSessionClose,
  MessageKindSessionReady,
  MessageKindSessionResume,
  MessageKindSessionResumed,
  type MessageEnvelope,
  type SessionClose,
  type SessionReady,
  type SessionResume,
  type SessionResumed,
} from "../../sdk/voicegateway/ts/v3/types.gen";

/**
 * How long a dropped connection tries to resume. The gateway keeps the session 30 s; stopping
 * earlier leaves time for the last attempt's ticket request and upgrade.
 */
export const CONTROL_RESUME_WINDOW_MS = 25_000;
/** The wait before the next resume attempt, and the bound on one attempt's upgrade and answer. */
const CONTROL_RESUME_RETRY_MS = 1000;
const CONTROL_RESUME_ATTEMPT_MS = 5000;
/** How long the gateway may take to report the final usage and close an ended session. */
const CONTROL_END_TIMEOUT_MS = 5000;
/** Client messages kept to send again on resume. A resume that needs older ones fails. */
const CONTROL_OUTBOX_LIMIT = 256;

/** Why a control channel ended: the gateway closed the session, or the connection dropped for good. */
export type ControlEnd = "closed" | "lost";

export interface ControlEvents {
  /** The first connection opened; the session sends session.setup. */
  open(): void;
  /** A gateway message, apart from session.resumed. */
  message(text: string): void;
  /** The connection dropped after session.ready and the channel resumes it. */
  resuming(): void;
  /** A new connection carries the session. */
  resumed(): void;
  /** The channel ended. code is the close code of the last connection, or 1006 when none closed. */
  ended(end: ControlEnd, code: number): void;
}

/**
 * ControlChannel carries one session's messages over its control WebSocket and replaces a dropped
 * connection, as voicev3.SessionResume in voicegateway/api/v3/protocol.go defines.
 *
 * A connection that drops before session.ready, or that the gateway closes with status 1000 or 1001,
 * ends the channel. After session.ready, a drop starts resume: the channel opens new connections
 * through dial until one answers session.resume with session.resumed, then sends again the
 * messages the gateway missed. Messages sent meanwhile wait for it. Resume gives up after
 * CONTROL_RESUME_WINDOW_MS, or when the gateway rejects it. After end(), a drop ends the channel.
 */
export class ControlChannel {
  private socket: WebSocket | null = null;
  /** The latest resume token, null before session.ready. */
  private token: string | null = null;
  private received = 0;
  private sent = 0;
  /** The latest sent messages; the last one is message number sent. */
  private outbox: string[] = [];
  /** When resume gives up, or null while a connection carries the session. */
  private resumeDeadline: number | null = null;
  /** Runs the next resume attempt, or bounds the current one or the wait of end(). */
  private timer: ReturnType<typeof setTimeout> | null = null;
  private ending = false;
  private done = false;

  constructor(
    private readonly dial: () => Promise<WebSocket>,
    private readonly events: ControlEvents,
  ) {}

  /** Opens the first connection. A dial failure rejects and leaves the channel unused. */
  async start(): Promise<void> {
    const socket = await this.dial();
    if (this.done) {
      socket.close(1000);
      return;
    }
    this.attach(socket, false);
  }

  /**
   * Sends text, or queues it while the channel resumes. Returns false when it cannot reach the
   * gateway: before session.ready, a message needs an open connection.
   */
  send(text: string): boolean {
    if (this.done) return false;
    const socket = this.socket;
    const open = socket !== null && this.resumeDeadline === null && socket.readyState === WebSocket.OPEN;
    if (open) {
      try {
        socket.send(text);
      } catch {
        // After session.ready, the close event resumes and sends it again.
        if (this.token === null) return false;
      }
    } else if (this.token === null) return false;
    this.sent++;
    this.outbox.push(text);
    if (this.outbox.length > CONTROL_OUTBOX_LIMIT) this.outbox.shift();
    return true;
  }

  /**
   * Sends a report outside the resume sequence: it neither counts toward session.resume nor waits
   * in the outbox, so a resume never replays it. Returns false, dropping text, before the first
   * connection opens and while the channel resumes.
   */
  sendUnsequenced(text: string): boolean {
    const socket = this.socket;
    if (this.done || socket === null || this.resumeDeadline !== null || socket.readyState !== WebSocket.OPEN)
      return false;
    try {
      socket.send(text);
    } catch {
      return false;
    }
    return true;
  }

  /** Replaces a connection that may no longer work, such as after a network change. Returns whether it resumes. */
  reconnect(): boolean {
    // Before session.ready there is no token, and a drop ends the channel.
    if (this.token === null || this.done || this.ending || this.resumeDeadline !== null) return false;
    const socket = this.socket;
    this.socket = null;
    // Any status but 1000 and 1001 keeps the session for resume.
    socket?.close(4000, "network changed");
    this.beginResume();
    return true;
  }

  /**
   * Asks the gateway to end the session. The channel then carries its last messages until the
   * gateway closes it, for up to CONTROL_END_TIMEOUT_MS. Returns false when no connection carries a
   * ready session: the caller closes the channel instead.
   */
  end(): boolean {
    if (this.token === null || this.done || this.ending || this.resumeDeadline !== null) return false;
    const msg: SessionClose = { kind: MessageKindSessionClose };
    if (this.socket?.readyState !== WebSocket.OPEN || !this.send(JSON.stringify(msg))) return false;
    this.ending = true;
    this.clearTimer();
    this.timer = setTimeout(() => this.finish("lost", 1006), CONTROL_END_TIMEOUT_MS);
    return true;
  }

  /** Ends the session at once: status 1000 tells the gateway to close it, without its final usage. */
  close(): void {
    if (this.done) return;
    this.done = true;
    this.clearTimer();
    const socket = this.socket;
    this.socket = null;
    socket?.close(1000);
  }

  private attach(socket: WebSocket, resume: boolean): void {
    this.socket = socket;
    socket.onopen = () => {
      if (this.socket !== socket) return;
      if (!resume) {
        this.events.open();
        return;
      }
      const msg: SessionResume = {
        kind: MessageKindSessionResume,
        resumeToken: this.token ?? "",
        received: this.received,
      };
      socket.send(JSON.stringify(msg));
    };
    socket.onmessage = (event: MessageEvent<unknown>) => {
      if (this.socket !== socket || typeof event.data !== "string") return;
      this.receive(socket, event.data);
    };
    socket.onclose = (event: CloseEvent) => {
      if (this.socket !== socket) return;
      this.socket = null;
      this.dropped(event.code);
    };
  }

  private receive(socket: WebSocket, text: string): void {
    let env: MessageEnvelope | null = null;
    try {
      env = JSON.parse(text) as MessageEnvelope;
    } catch {
      // Counted and delivered: the session reports it.
    }
    if (this.resumeDeadline !== null) {
      // The first message on a resuming connection accepts or rejects the resume.
      if (env?.kind === MessageKindSessionResumed) this.resumed(socket, env as SessionResumed);
      else this.finish("lost", 1006);
      return;
    }
    this.received++;
    if (env?.kind === MessageKindSessionReady) {
      const token = (env as SessionReady).resumeToken;
      if (token) this.token = token;
    }
    this.events.message(text);
  }

  private resumed(socket: WebSocket, msg: SessionResumed): void {
    const missed = this.sent - msg.received;
    if (missed < 0 || missed > this.outbox.length || !msg.resumeToken) {
      this.finish("lost", 1006);
      return;
    }
    this.token = msg.resumeToken;
    this.resumeDeadline = null;
    this.clearTimer();
    for (const text of this.outbox.slice(this.outbox.length - missed)) socket.send(text);
    this.events.resumed();
  }

  private dropped(code: number): void {
    if (this.done) return;
    if (this.resumeDeadline !== null) {
      this.retry(CONTROL_RESUME_RETRY_MS);
      return;
    }
    // 1001: the gateway shuts down and its sessions with it.
    if (code === 1000 || code === 1001 || this.token === null || this.ending) {
      this.finish(code === 1000 ? "closed" : "lost", code);
      return;
    }
    this.beginResume();
  }

  private beginResume(): void {
    this.resumeDeadline = Date.now() + CONTROL_RESUME_WINDOW_MS;
    this.events.resuming();
    this.retry(0);
  }

  private retry(delay: number): void {
    this.clearTimer();
    this.timer = setTimeout(() => {
      this.timer = null;
      void this.attempt();
    }, delay);
  }

  private async attempt(): Promise<void> {
    // close() and finish() clear the timer that calls it.
    if (this.resumeDeadline === null) return;
    if (Date.now() >= this.resumeDeadline) {
      this.finish("lost", 1006);
      return;
    }
    let socket: WebSocket;
    try {
      socket = await this.dial();
    } catch {
      if (!this.done) this.retry(CONTROL_RESUME_RETRY_MS);
      return;
    }
    if (this.done) {
      socket.close(1000);
      return;
    }
    this.attach(socket, true);
    // An upgrade or answer that stalls closes the attempt; its close starts the next one.
    this.timer = setTimeout(() => {
      this.timer = null;
      if (this.socket === socket && this.resumeDeadline !== null) {
        this.socket = null;
        socket.close(4000, "resume timed out");
        this.retry(0);
      }
    }, CONTROL_RESUME_ATTEMPT_MS);
  }

  private finish(end: ControlEnd, code: number): void {
    if (this.done) return;
    this.done = true;
    this.resumeDeadline = null;
    this.clearTimer();
    const socket = this.socket;
    this.socket = null;
    socket?.close(1000);
    this.events.ended(end, code);
  }

  private clearTimer(): void {
    if (this.timer !== null) clearTimeout(this.timer);
    this.timer = null;
  }
}
