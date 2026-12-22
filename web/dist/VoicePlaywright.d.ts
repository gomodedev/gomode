// Code generated from web/src/VoicePlaywright.ts by scripts/build_frontend.mjs. DO NOT EDIT.

import type { SessionSetup } from "../../sdk/voicegateway/ts/v3/types.gen.ts";
/** Minimal structural subset of Playwright's Route used by voice test helpers. */
export interface PlaywrightRoute {
    request(): {
        url(): string;
    };
    fulfill(response: {
        json: unknown;
    }): Promise<void>;
}
/** Minimal structural subset of Playwright's WebSocketRoute used by voice test helpers. */
export interface PlaywrightWebSocketRoute {
    send(message: string): void;
    onMessage(handler: (message: string | Uint8Array) => void): void;
    close(): Promise<void>;
}
/** Minimal structural subset of Playwright's Page used by voice test helpers. */
export interface PlaywrightPage {
    addInitScript<Arg>(script: (arg: Arg) => void, arg: Arg): Promise<unknown>;
    addInitScript(script: () => void): Promise<unknown>;
    route(url: string, handler: (route: PlaywrightRoute) => Promise<void> | void): Promise<unknown>;
    routeWebSocket(url: string, handler: (ws: PlaywrightWebSocketRoute) => Promise<void> | void): Promise<unknown>;
}
/** Calls a tool in the page and resolves with the result the page returns. */
export type VoiceTool = (name: string, args: Record<string, unknown>) => Promise<unknown>;
/** Plays the model for one user utterance: it calls tools and returns the reply. */
export type VoiceTurn = (question: string, tool: VoiceTool) => Promise<string>;
/** What one turn exchanged with the page. */
export interface PlayedTurn {
    question: string;
    calls: {
        name: string;
        args: Record<string, unknown>;
        result: unknown;
    }[];
    answer: string;
}
/** In-page handle installed by [installFakeVoiceTransport] for inspecting sent frames and pushing gateway frames. */
export interface FakeVoiceTransportFixture {
    sent: Array<Record<string, unknown>>;
    receive(frame: Record<string, unknown>): void;
    peerCount: number;
    closed: boolean;
    tracks: MediaStreamTrack[];
}
/** Replaces the browser's speech services before the page loads. The
 *  microphone is a real silent track, so the level meter reads zero. Each
 *  recognition session hears the next utterance and the sessions after the
 *  last hear silence, as BrowserSpeech consumes them: interim snapshots, then
 *  a final result that a continuous session delivers after its quiet boundary.
 *  Synthesis completes each utterance without audio. */
export declare function fakeBrowserSpeech(page: PlaywrightPage, utterances: string[]): Promise<void>;
/** Plays the voice gateway's v3 text transport in the order the real local-stack
 *  text session uses: session.ready answers session.setup; each user.message
 *  starts a thinking turn whose steps each end in one tool.call until a step
 *  streams assistant.text.delta, and idle follows the last step. Each user
 *  message plays the next turn; played resolves after the last turn's idle. */
export declare function scriptTextGateway(page: PlaywrightPage, turns: VoiceTurn[]): Promise<{
    setup: Promise<SessionSetup>;
    played: Promise<PlayedTurn[]>;
}>;
/** Replaces the browser's v3 voice control WebSocket and RTCPeerConnection boundary and
 *  routes the v3 choices, info, and session-ticket HTTP endpoints. Exposes the fixture on
 *  `window[globalKey]` so tests can inspect sent protocol frames and push gateway frames
 *  while keeping the Go Mode runtime real. */
export declare function installFakeVoiceTransport(page: PlaywrightPage, globalKey: string): Promise<void>;
