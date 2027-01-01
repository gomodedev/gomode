// Drives the Go Mode app on an emulator through adb: taps native controls, types, and reaches the hosted pages.
import { execFile, execFileSync } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
import { promisify } from "node:util";

const PACKAGE = "com.fghbuild.gomode";
const WAIT_SECONDS = 15;
const run = promisify(execFile);

export interface Point {
  x: number;
  y: number;
}

/** Polls until read returns a value, and fails with what it waited for. */
export async function waitFor<T>(what: string, read: () => T | undefined | Promise<T | undefined>): Promise<T> {
  const deadline = Date.now() + WAIT_SECONDS * 1000;
  while (Date.now() < deadline) {
    const value = await read();
    if (value !== undefined) return value;
    await sleep(100);
  }
  throw new Error(`Timed out waiting for ${what}`);
}

export class Device {
  readonly #adb: string;
  readonly #serial: string;
  readonly #sockets: WebSocket[] = [];

  constructor(adb: string, serial: string) {
    this.#adb = adb;
    this.#serial = serial;
  }

  async shell(...command: string[]): Promise<string> {
    const { stdout } = await run(this.#adb, ["-s", this.#serial, "exec-out", ...command], { maxBuffer: 1 << 26 });
    return stdout;
  }

  /** Lets the device reach a host port at the same port on its own loopback. */
  async reverse(port: number): Promise<void> {
    await run(this.#adb, ["-s", this.#serial, "reverse", `tcp:${port}`, `tcp:${port}`]);
  }

  /** The center of a native control, by its test tag or accessible name, in device pixels, once it stops moving. */
  async find(name: string): Promise<Point> {
    let previous: Point | undefined;
    return waitFor(`the control ${name}`, async () => {
      const tree = await this.shell("uiautomator", "dump", "--compressed", "/dev/tty");
      for (const [node] of tree.matchAll(/<node [^>]*>/g)) {
        if (!node.includes(`resource-id="${name}"`) && !node.includes(`content-desc="${name}"`)) continue;
        if (!node.includes('enabled="true"')) continue;
        const bounds = /bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"/.exec(node);
        if (!bounds) continue;
        const [left, top, right, bottom] = bounds.slice(1).map(Number) as [number, number, number, number];
        const point = { x: (left + right) / 2, y: (top + bottom) / 2 };
        if (previous?.x === point.x && previous.y === point.y) return point;
        previous = point;
        return undefined;
      }
      return undefined;
    });
  }

  async tap(name: string): Promise<Point> {
    const point = await this.find(name);
    await this.shell("input", "tap", String(point.x), String(point.y));
    return point;
  }

  /** Saves a service from the service editor. */
  async addService(label: string, url: string): Promise<void> {
    for (const [tag, text] of [
      ["gomode-service-label", label],
      ["gomode-service-url", url],
    ] as const) {
      await this.tap(tag);
      await sleep(300);
      await this.shell("input", "keycombination", "113", "29");
      await this.shell("input", "text", text);
    }
    await this.shell("input", "keyevent", "KEYCODE_BACK");
    await sleep(300);
    await this.tap("gomode-create-service");
  }

  #capture(...format: string[]): Buffer {
    return execFileSync(this.#adb, ["-s", this.#serial, "exec-out", "screencap", ...format], { maxBuffer: 1 << 26 });
  }

  /** A screen capture, once two in a row match. */
  async screenshot(): Promise<Buffer> {
    let previous: Buffer | undefined;
    return waitFor("a still screen", () => {
      const capture = this.#capture("-p");
      if (previous?.equals(capture)) return capture;
      previous = capture;
      return undefined;
    });
  }

  /**
   * Waits until the screen shows the page on it as it is now. The emulator can show an older frame for a while after
   * the page paints, so cover the page in a color, and wait for the color to come and go.
   */
  async present(page: HostedPage): Promise<void> {
    const covered = () => {
      // Raw captures are a header and four bytes per pixel. Nothing in the demo services is magenta.
      const capture = this.#capture();
      const [width, height] = [capture.readUInt32LE(0), capture.readUInt32LE(4)];
      // High on the screen, above the app's voice panel.
      const inPage = capture.length - 4 * width * height + 4 * (width * (height >> 2) + (width >> 1));
      return capture.readUIntBE(inPage, 3) === 0xff00ff;
    };
    await page.evaluate(`document.documentElement.append(Object.assign(document.createElement("div"), {
      id: "tour-cover", style: "position: fixed; inset: 0; z-index: 2147483647; background: #f0f" }))`);
    await waitFor("the page's cover to show", () => covered() || undefined);
    await page.evaluate(`document.getElementById("tour-cover").remove()`);
    await waitFor("the page's cover to go", () => !covered() || undefined);
  }

  /** Attaches to the hosted page of a service. A debug build opens its WebViews to DevTools. */
  async page(origin: string): Promise<HostedPage> {
    const pid = (await this.shell("pidof", PACKAGE)).trim();
    const { stdout } = await run(this.#adb, [
      ...["-s", this.#serial, "forward", "tcp:0", `localabstract:webview_devtools_remote_${pid}`],
    ]);
    const debuggerURL = await waitFor(`the page of ${origin}`, async () => {
      // The app opens DevTools with its first page.
      const response = await fetch(`http://127.0.0.1:${stdout.trim()}/json`).catch(() => undefined);
      if (!response) return undefined;
      const targets = (await response.json()) as { url: string; webSocketDebuggerUrl: string }[];
      return targets.find((target) => target.url.startsWith(origin))?.webSocketDebuggerUrl;
    });
    const socket = new WebSocket(debuggerURL);
    this.#sockets.push(socket);
    await new Promise((resolve, reject) => {
      socket.addEventListener("open", resolve);
      socket.addEventListener("error", reject);
    });
    return new HostedPage(socket);
  }

  /** Detaches from the hosted pages. */
  close(): void {
    for (const socket of this.#sockets) socket.close();
  }
}

/** A web page in the app, over the DevTools protocol. */
export class HostedPage {
  readonly #socket: WebSocket;
  #calls = 0;

  constructor(socket: WebSocket) {
    this.#socket = socket;
  }

  /** The value of a JavaScript expression in the page, or undefined when the page navigates away. */
  async evaluate(expression: string): Promise<unknown> {
    const id = ++this.#calls;
    const message = await new Promise<Record<string, unknown>>((resolve, reject) => {
      const answered = new AbortController();
      const settle = (act: () => void) => {
        answered.abort();
        act();
      };
      const receive = (event: MessageEvent) => {
        const received = JSON.parse(String(event.data)) as Record<string, unknown>;
        if (received.id === id) settle(() => resolve(received));
      };
      const lose = () => settle(() => reject(new Error("The app closed the page")));
      this.#socket.addEventListener("message", receive, { signal: answered.signal });
      this.#socket.addEventListener("close", lose, { signal: answered.signal });
      if (this.#socket.readyState !== WebSocket.OPEN) lose();
      const params = { expression, awaitPromise: true, returnByValue: true };
      this.#socket.send(JSON.stringify({ id, method: "Runtime.evaluate", params }));
    });
    if (message.error) return undefined;
    const { result, exceptionDetails } = message.result as {
      result: { value?: unknown };
      exceptionDetails?: { exception?: { description?: string } };
    };
    if (exceptionDetails) throw new Error(`${expression}: ${exceptionDetails.exception?.description}`);
    return result.value;
  }

  /** Waits for a JavaScript condition. */
  async waitFor(condition: string): Promise<void> {
    await waitFor(condition, async () => ((await this.evaluate(`Boolean(${condition})`)) ? true : undefined));
  }
}
