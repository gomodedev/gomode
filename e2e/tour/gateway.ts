// Puts demo services behind one scripted voice gateway: the tour speaks for both sides, and the app calls real tools.
import { once } from "node:events";
import http from "node:http";
import type { AddressInfo } from "node:net";
import { Readable } from "node:stream";
import { json } from "node:stream/consumers";
import { WebSocket, WebSocketServer } from "ws";
import type {
  ContextUpdate,
  MessageEnvelope,
  SpeechEnded,
  SpeechStarted,
  ToolCall,
  ToolResult,
  TranscriptDelta,
  TurnStatus,
  VoiceChoicesResp,
} from "../../sdk/voicegateway/ts/v3/types.gen.ts";
import { waitFor } from "./android.ts";

const GATEWAY = "/api/voicegateway/v3/voice";
const CHOICES: VoiceChoicesResp = {
  choices: [{ id: "realtime", label: "Realtime", transports: ["webrtc"] }],
  defaults: [{ transport: "webrtc", id: "realtime" }],
};

type Message = SpeechEnded | SpeechStarted | ToolCall | TranscriptDelta | TurnStatus;

/** One call. The media gateway answers its WebRTC setup and nothing else; the tour sends the rest. */
class Call {
  readonly #app: WebSocket;
  readonly #results = new Map<string, unknown>();
  #tools = 0;
  /** The IDs that the app's context gives its services, by label. */
  readonly #services = new Map<string, string>();
  ready = false;

  constructor(app: WebSocket, media: WebSocket) {
    this.#app = app;
    const early: string[] = [];
    media.on("open", () => early.splice(0).forEach((text) => media.send(text)));
    media.on("message", (data: Buffer) => {
      const text = data.toString();
      const { kind } = JSON.parse(text) as MessageEnvelope;
      if (kind !== "session.ready" && !kind.startsWith("peer.")) return;
      app.send(text);
      this.ready ||= kind === "session.ready";
    });
    app.on("message", (data: Buffer) => {
      const text = data.toString();
      const message = JSON.parse(text) as MessageEnvelope;
      for (const [, label, id] of text.matchAll(/(\w+) \[([0-9a-f-]{36})\]/g)) {
        if (label && id) this.#services.set(label, id);
      }
      if (message.kind === "session.setup" || message.kind.startsWith("peer.")) {
        if (media.readyState === WebSocket.OPEN) media.send(text);
        else early.push(text);
      } else if (message.kind === "tool.result") {
        const { id, result } = message as ToolResult;
        this.#results.set(id, result);
      } else if (message.kind === "context.update" && (message as ContextUpdate).generate) {
        this.send({ kind: "turn.status", state: "idle" });
      }
    });
    app.on("close", () => media.terminate());
  }

  send(message: Message): void {
    this.#app.send(JSON.stringify(message));
  }

  close(): void {
    this.#app.terminate();
  }

  /** Runs one of the app's tools and returns its result. */
  async tool(name: string, args: object): Promise<unknown> {
    const id = `tour-${++this.#tools}`;
    this.send({ kind: "tool.call", id, name, args });
    const result = (await waitFor(`the result of ${name}`, () => this.#results.get(id))) as { error?: unknown };
    if (result.error !== undefined) throw new Error(`${name}: ${JSON.stringify(result.error)}`);
    return result;
  }

  /** Shows another service, as the model does when asked to. */
  async switchTo(label: string): Promise<void> {
    await this.tool("switch_server", { server_id: this.#services.get(label) });
  }

  /** Runs a tool of the service on screen and returns the service's own result. */
  async serviceTool(tool: string, args: object): Promise<unknown> {
    const result = await this.tool("dispatch_service_tool", { kind: "mcp", tool, arguments: args });
    return (result as { result: unknown }).result;
  }
}

/** Events without the resource alarms of the rendering machine, whose load caic's header would otherwise show. */
async function* withoutAlarms(events: http.IncomingMessage): AsyncGenerator<string> {
  let partial = "";
  for await (const chunk of events.setEncoding("utf8")) {
    partial += String(chunk);
    const end = partial.lastIndexOf("\n") + 1;
    yield partial.slice(0, end).replaceAll(/"(cpu|mem)Level":"(?:warning|high)"/g, '"$1Level":"normal"');
    partial = partial.slice(end);
  }
}

export class ScriptedGateway {
  readonly #media: string;
  readonly #servers: http.Server[] = [];
  readonly #calls: Call[] = [];

  /** media is the address of the gateway that answers WebRTC. */
  constructor(media: string) {
    this.#media = media;
  }

  /** Serves the service at target with this voice gateway on its own origin, and returns the port. */
  async host(target: string): Promise<number> {
    const { hostname, port } = new URL(target);
    const server = http.createServer((request, response) => {
      const manifest = request.url === "/.well-known/gomode.json";
      if (request.url?.startsWith(`${GATEWAY}/choices`)) {
        response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(CHOICES));
        return;
      }
      // The manifest and the events are rewritten, so the service must not compress them.
      const headers = { ...request.headers };
      delete headers["accept-encoding"];
      const upstream = http.request(
        { hostname, port, path: request.url, method: request.method, headers },
        (answer) => {
          if (!manifest) {
            // eslint-disable-next-line @typescript-eslint/no-non-null-assertion -- A received response has a status.
            response.writeHead(answer.statusCode!, answer.headers);
            response.flushHeaders();
            const events = answer.headers["content-type"]?.startsWith("text/event-stream");
            (events ? Readable.from(withoutAlarms(answer)).on("error", () => response.destroy()) : answer).pipe(
              response,
            );
            return;
          }
          void json(answer).then((body) => {
            const settings = body as { webShell: { voiceGateway: object } };
            settings.webShell.voiceGateway = { required: false, url: "/", authRequired: false };
            response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(settings));
          });
        },
      );
      upstream.on("error", () => response.destroy());
      response.on("close", () => upstream.destroy());
      request.pipe(upstream);
    });
    const sessions = new WebSocketServer({ noServer: true });
    server.on("upgrade", (request, socket, head) => {
      if (!request.url?.startsWith(`${GATEWAY}/session`)) {
        socket.destroy();
        return;
      }
      sessions.handleUpgrade(request, socket, head, (app) => {
        const media = new WebSocket(`ws://${this.#media}${request.url}`, app.protocol);
        this.#calls.push(new Call(app, media));
      });
    });
    server.listen(0, "127.0.0.1");
    await once(server, "listening");
    this.#servers.push(server);
    return (server.address() as AddressInfo).port;
  }

  /** The tour's only call, once its media connects. */
  async call(): Promise<Call> {
    const call = await waitFor("the call", () => this.#calls.find(({ ready }) => ready));
    if (this.#calls.length !== 1) throw new Error(`The app opened ${this.#calls.length} voice sessions`);
    return call;
  }

  close(): void {
    for (const call of this.#calls) call.close();
    for (const server of this.#servers) {
      server.closeAllConnections();
      server.close();
    }
  }
}
