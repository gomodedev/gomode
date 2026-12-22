// Code generated from web/src/VoicePlaywright.ts by scripts/build_frontend.mjs. DO NOT EDIT.

// Playwright helpers for scripted Go Mode voice sessions and fake v3 control-WebSocket transports.
/** Replaces the browser's speech services before the page loads. The
 *  microphone is a real silent track, so the level meter reads zero. Each
 *  recognition session hears the next utterance and the sessions after the
 *  last hear silence, as BrowserSpeech consumes them: interim snapshots, then
 *  a final result that a continuous session delivers after its quiet boundary.
 *  Synthesis completes each utterance without audio. */
export async function fakeBrowserSpeech(page, utterances) {
    await page.addInitScript((heard) => {
        // Browser recognition and speech output select the text transport.
        localStorage.setItem("gomode.voiceMode", "browser");
        Object.defineProperty(navigator.mediaDevices, "getUserMedia", {
            value: () => Promise.resolve(new AudioContext().createMediaStreamDestination().stream),
        });
        const pending = [...heard];
        class Recognition {
            continuous = false;
            interimResults = false;
            lang = "";
            maxAlternatives = 1;
            onstart = null;
            onend = null;
            onerror = null;
            onresult = null;
            start() {
                setTimeout(() => {
                    this.onstart?.();
                    const words = pending.shift()?.split(" ");
                    if (!words)
                        return;
                    const snapshots = [words.slice(0, 2), words.slice(0, 4), words].map((part, index, all) => ({
                        isFinal: index === all.length - 1,
                        0: { transcript: part.join(" ") },
                    }));
                    snapshots.forEach((result, index) => setTimeout(() => this.onresult?.({ resultIndex: 0, results: [result] }), 100 * (index + 1)));
                });
            }
            abort() {
                setTimeout(() => this.onend?.());
            }
        }
        Object.assign(window, { SpeechRecognition: Recognition, webkitSpeechRecognition: Recognition });
        const synthesis = Object.assign(new EventTarget(), {
            paused: false,
            pending: false,
            speaking: false,
            getVoices: () => [],
            speak(spoken) {
                setTimeout(() => spoken.dispatchEvent(new Event("end")), 50);
            },
            cancel() { },
            pause() { },
            resume() { },
        });
        Object.defineProperty(window, "speechSynthesis", { value: synthesis, configurable: true });
    }, utterances);
}
function deferred() {
    let resolve;
    let reject;
    const promise = new Promise((res, rej) => {
        resolve = res;
        reject = rej;
    });
    return { promise, resolve, reject };
}
/** Plays the voice gateway's v3 text transport in the order the real local-stack
 *  text session uses: session.ready answers session.setup; each user.message
 *  starts a thinking turn whose steps each end in one tool.call until a step
 *  streams assistant.text.delta, and idle follows the last step. Each user
 *  message plays the next turn; played resolves after the last turn's idle. */
export async function scriptTextGateway(page, turns) {
    const setup = deferred();
    const played = deferred();
    const sessionID = "scripted-text-session";
    await page.route("**/api/voicegateway/v3/voice/session/ticket", (route) => route.fulfill({ json: { ticket: "scripted-ticket" } }));
    await page.routeWebSocket("**/api/voicegateway/v3/voice/session/browser", (socket) => {
        const records = [];
        // Each user message and each tool result starts a model step.
        let generation = 0;
        let calls = 0;
        const results = new Map();
        const send = (message) => socket.send(JSON.stringify(message));
        const fail = (error) => {
            setup.reject(error);
            played.reject(error);
        };
        async function play(question) {
            const turn = turns[records.length];
            if (!turn)
                throw new Error(`Unscripted user message: ${question}`);
            const record = { question, calls: [], answer: "" };
            records.push(record);
            generation++;
            send({ kind: "turn.status", state: "thinking" });
            const answer = await turn(question, async (name, args) => {
                const id = `local-call-${++calls}`;
                const result = new Promise((resolve) => results.set(id, resolve));
                send({ kind: "tool.call", id, name, args });
                const message = await result;
                if (message.name !== name)
                    throw new Error(`Tool result ${id} names ${message.name}, not ${name}`);
                generation++;
                record.calls.push({ name, args, result: message.result });
                return message.result;
            });
            record.answer = answer;
            const responseID = `${sessionID}-local-${generation}`;
            // A model streams fragments rather than sentences.
            for (const text of answer.match(/(?:\S+\s*){1,4}/g) ?? [])
                send({ kind: "assistant.text.delta", text, responseID });
            send({ kind: "turn.status", state: "idle" });
            if (records.length === turns.length)
                played.resolve(records);
        }
        socket.onMessage((data) => {
            const raw = typeof data === "string" ? data : new TextDecoder().decode(data);
            const message = JSON.parse(raw);
            switch (message.kind) {
                case "session.setup":
                    setup.resolve(message);
                    send({ kind: "session.ready" });
                    return;
                case "user.message":
                    play(message.text).catch(fail);
                    return;
                case "tool.result": {
                    const result = message;
                    const resolve = results.get(result.id);
                    if (!resolve)
                        return fail(new Error(`Unknown tool result ${result.id}`));
                    results.delete(result.id);
                    resolve(result);
                    return;
                }
                case "context.update":
                    // Passive context. A request to respond would start an unscripted turn.
                    if (message.generate)
                        fail(new Error("Unexpected generated context update"));
                    return;
                case "session.close":
                    void socket.close();
                    return;
                default:
                    fail(new Error(`Unexpected client message ${message.kind}`));
            }
        });
    });
    return { setup: setup.promise, played: played.promise };
}
/** Replaces the browser's v3 voice control WebSocket and RTCPeerConnection boundary and
 *  routes the v3 choices, info, and session-ticket HTTP endpoints. Exposes the fixture on
 *  `window[globalKey]` so tests can inspect sent protocol frames and push gateway frames
 *  while keeping the Go Mode runtime real. */
export async function installFakeVoiceTransport(page, globalKey) {
    await page.addInitScript((key) => {
        const fixture = {
            sent: [],
            receive() {
                throw new Error("Voice transport is not connected");
            },
            peerCount: 0,
            closed: false,
            tracks: [],
        };
        window[key] = fixture;
        const RealWebSocket = window.WebSocket;
        class FakeVoiceWebSocket extends EventTarget {
            static CONNECTING = 0;
            static OPEN = 1;
            static CLOSING = 2;
            static CLOSED = 3;
            CONNECTING = 0;
            OPEN = 1;
            CLOSING = 2;
            CLOSED = 3;
            readyState = 0;
            protocol = "gomode.session.v3";
            url;
            onopen = null;
            onclose = null;
            onmessage = null;
            onerror = null;
            constructor(url) {
                super();
                this.url = String(url);
                fixture.receive = (frame) => this.receive(frame);
                setTimeout(() => {
                    if (this.readyState !== 0)
                        return;
                    this.readyState = 1;
                    const ev = new Event("open");
                    this.onopen?.(ev);
                    this.dispatchEvent(ev);
                }, 0);
            }
            send(raw) {
                const frame = JSON.parse(raw);
                fixture.sent.push(frame);
                if (frame.kind === "session.setup") {
                    const plan = { kind: "peer.plan", id: "fixture-plan", remote: "gateway", iceServers: [] };
                    queueMicrotask(() => this.receive(plan));
                }
                if (frame.kind === "peer.offer") {
                    const offer = frame;
                    const answer = { kind: "peer.answer", planID: offer.planID, sdp: "fixture-answer" };
                    const ready = { kind: "session.ready" };
                    queueMicrotask(() => {
                        this.receive(answer);
                        this.receive(ready);
                    });
                }
                if (frame.kind === "session.close") {
                    queueMicrotask(() => this.close(1000, ""));
                    return;
                }
                // Complete greeting and tool turns as a gateway with no generated
                // audio does. Quiet context received during a tool waits for turn idle.
                if (frame.kind === "user.message" || frame.kind === "tool.result") {
                    const idle = { kind: "turn.status", state: "idle" };
                    queueMicrotask(() => this.receive(idle));
                }
            }
            receive(frame) {
                const ev = new MessageEvent("message", { data: JSON.stringify(frame) });
                this.onmessage?.(ev);
                this.dispatchEvent(ev);
            }
            close(code, reason) {
                if (this.readyState === 3)
                    return;
                this.readyState = 3;
                const ev = new CloseEvent("close", { code: code ?? 1000, reason: reason ?? "", wasClean: true });
                queueMicrotask(() => {
                    this.onclose?.(ev);
                    this.dispatchEvent(ev);
                });
            }
        }
        const PatchedWebSocket = new Proxy(RealWebSocket, {
            construct(target, args, newTarget) {
                const url = String(args[0]);
                if (url.includes("/api/voicegateway/v3/voice/session/browser"))
                    return new FakeVoiceWebSocket(url);
                return Reflect.construct(target, args, newTarget);
            },
        });
        Object.defineProperty(window, "WebSocket", { value: PatchedWebSocket, configurable: true });
        class Peer extends EventTarget {
            iceGatheringState = "complete";
            connectionState = "connected";
            iceConnectionState = "connected";
            localDescription = null;
            constructor() {
                super();
                fixture.peerCount++;
                fixture.closed = false;
            }
            addTrack(track) {
                fixture.tracks.push(track);
            }
            getSenders() {
                return [];
            }
            createOffer() {
                return Promise.resolve({
                    type: "offer",
                    sdp: "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=candidate:1 1 udp 2130706431 192.0.2.2 50000 typ host\r\n",
                });
            }
            setLocalDescription(offer) {
                this.localDescription = offer;
                return Promise.resolve();
            }
            setRemoteDescription() {
                return Promise.resolve();
            }
            close() {
                fixture.closed = true;
                this.connectionState = "closed";
                this.iceConnectionState = "closed";
            }
        }
        Object.defineProperty(window, "RTCPeerConnection", { value: Peer, configurable: true });
    }, globalKey);
    await page.route("**/api/voicegateway/v3/**", async (route) => {
        const url = route.request().url();
        if (url.endsWith("/voice/choices"))
            await route.fulfill({
                json: {
                    choices: [{ id: "fixture", label: "Fixture voice", transports: ["webrtc"] }],
                    defaults: [{ transport: "webrtc", id: "fixture" }],
                },
            });
        else if (url.endsWith("/voice/info"))
            await route.fulfill({ json: {} });
        else if (url.endsWith("/voice/session/ticket"))
            await route.fulfill({ json: { ticket: "fixture-ticket" } });
        else
            throw new Error(`Unexpected voice transport request ${url}`);
    });
}
