// Plays the product tour in the Go Mode app and renders it: one call checks on a coding agent in caic, then edits a page in mddb.
//
// Run through scripts/tour_video.py, which prepares the emulator and the servers and encodes the frames.
import { deepStrictEqual, ok } from "node:assert/strict";
import { setTimeout as sleep } from "node:timers/promises";
import { parseArgs } from "node:util";
import { Device } from "./android.ts";
import { type Beat, render, type Theme } from "./compositor.ts";
import { createAccount, createLaunchPlan, createTasks } from "./demo.ts";
import { ScriptedGateway } from "./gateway.ts";

const {
  values: { draft, ...values },
} = parseArgs({
  options: {
    adb: { type: "string" },
    serial: { type: "string" },
    caic: { type: "string" },
    mddb: { type: "string" },
    media: { type: "string" },
    theme: { type: "string" },
    "frame-rate": { type: "string" },
    directory: { type: "string" },
    draft: { type: "boolean", default: false },
  },
});
// scripts/tour_video.py passes every option.
const options = values as Required<typeof values>;
const { adb, serial, caic, mddb, media, theme, directory } = options;

// The app applies a message, and its page a change, within this.
const SETTLE_MS = 200;

interface Page {
  title: string;
  content: string;
  revision: string;
}

const openItems = ({ content }: Page) => [...content.matchAll(/^- \[ \] (.+)$/gm)].map(([, item]) => item);

const device = new Device(adb, serial);
const gateway = new ScriptedGateway(media);
const beats: Beat[] = [];
try {
  await createTasks(caic);
  const account = await createAccount(mddb);
  const ports = { caic: await gateway.host(caic), mddb: await gateway.host(mddb) };
  for (const port of Object.values(ports)) await device.reverse(port);
  // Cookies ignore the port: a second host name keeps mddb's sign-in away from caic.
  const origins = { caic: `http://127.0.0.1:${ports.caic}`, mddb: `http://localhost:${ports.mddb}` };

  await device.addService("mddb", origins.mddb);
  const editor = await device.page(origins.mddb);
  await editor.waitFor(`document.querySelector("input[type=password]")`);
  await editor.evaluate(`(() => {
    for (const [type, value] of ${JSON.stringify([
      ["email", account.email],
      ["password", account.password],
    ])}) {
      const input = document.querySelector("input[type=" + type + "]");
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value").set.call(input, value);
      input.dispatchEvent(new Event("input", { bubbles: true }));
    }
    document.querySelector("button[type=submit]").click();
  })()`);
  await editor.waitFor(`/^\\/w\\/@[^/+]+/.test(location.pathname)`);
  const workspace = /^\/w\/@([^/+]+)/.exec(String(await editor.evaluate("location.pathname")))?.[1];
  ok(workspace);
  const plan = await createLaunchPlan(mddb, account, workspace);
  await editor.evaluate(`location.assign("/w/@${workspace}/@${plan}")`);
  await editor.waitFor(`document.body?.innerText.includes("Update the help center")`);

  await device.tap("Settings");
  await device.tap("gomode-add-service");
  await device.addService("caic", origins.caic);
  const tasks = await device.page(origins.caic);
  await tasks.waitFor(
    `document.querySelectorAll("[data-task-id]").length === 4 && document.body.innerText.includes("$13.37")`,
  );

  await device.present(tasks);

  const show = async (seconds: number, caption: string, cut: boolean) => {
    const beat: Beat = { still: await device.screenshot(), seconds, caption, cut };
    beats.push(beat);
    return beat;
  };

  await show(2, "Your web apps in one place", false);
  const start = "Start one call";
  const idle = await show(1, start, false);
  idle.tap = await device.tap("Connect voice");
  const call = await gateway.call();
  await device.find("End voice");
  await show(1, start, false);

  // Words arrive a few at a time, as in a real call.
  const say = async (speaker: "user" | "assistant", text: string, caption: string) => {
    const words = text.split(" ");
    for (let index = 0; index < words.length; index += 3) {
      const separator = index === 0 ? "" : " ";
      call.send({ kind: "transcript.delta", speaker, text: separator + words.slice(index, index + 3).join(" ") });
      await sleep(SETTLE_MS);
      await show(index + 3 < words.length ? 0.3 : 1.2, caption, index > 0);
    }
  };
  const request = async (text: string, caption: string) => {
    await say("user", text, caption);
    call.send({ kind: "turn.status", state: "thinking" });
    await sleep(SETTLE_MS);
    await show(0.6, caption, true);
  };
  const reply = async (text: string, caption: string) => {
    call.send({ kind: "speech.started", speaker: "assistant" });
    await say("assistant", text, caption);
    call.send({ kind: "speech.ended", speaker: "assistant" });
    call.send({ kind: "turn.status", state: "idle" });
  };

  const ask = "Ask about your coding agents";
  await request("Is the rate limiting done?", ask);
  const { tasks: listed } = (await call.serviceTool("tasks_list", {})) as {
    tasks: { title: string; state: string; ciStatus?: string }[];
  };
  const limiter = listed.find(({ title }) => title === "Add rate limiting to the API");
  ok(limiter?.state === "waiting" && limiter.ciStatus === "success", JSON.stringify(listed));
  ok(listed.filter(({ state }) => state === "running").length === 2);
  await reply("Yes, its checks passed and it's waiting for your review. Two other tasks are still running.", ask);

  const move = "Switch apps in the same call";
  await request("Open mddb. What's left before the launch?", move);
  await call.switchTo("mddb");
  await editor.waitFor(`document.visibilityState === "visible"`);
  await device.present(editor);
  await show(0.9, move, false);
  const page = ((await call.serviceTool("node_read", { nodeId: plan })) as { node: Page }).node;
  deepStrictEqual(openItems(page), ["Record the product walkthrough", "Update the help center"]);
  await reply("You still need to record the product walkthrough and update the help center.", move);

  const edit = "Ask for a change and watch it happen";
  await request("Mark the walkthrough as done.", edit);
  const updated = (await call.serviceTool("node_update", {
    nodeId: plan,
    expectedRevision: page.revision,
    title: page.title,
    content: page.content.replace("- [ ] Record the product", "- [x] Record the product"),
  })) as { node: Page };
  deepStrictEqual(openItems(updated.node), ["Update the help center"]);
  await editor.waitFor(`document.querySelectorAll('.block-row[data-checked="true"]').length === 3`);
  await device.present(editor);
  await show(0.9, edit, false);
  await reply("Done. Only the help center is left.", edit);
  await show(2.5, "Your web apps, hands free", false);
} finally {
  gateway.close();
  device.close();
}
await render(beats, {
  theme: theme as Theme,
  framesPerSecond: Number(options["frame-rate"]),
  draft,
  directory,
});
