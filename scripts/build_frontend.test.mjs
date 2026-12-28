// Verify embedded production HTML references its assets, and Node loads the web modules compiled for it.
import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { mkdir, mkdtemp, readdir, readFile, rm, symlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import { promisify } from "node:util";
import { fileURLToPath } from "node:url";
import { brotliDecompressSync } from "node:zlib";
import { test } from "node:test";
import { JSDOM } from "jsdom";
import { compileWebDist } from "./web_dist.mjs";

const run = promisify(execFile);
const root = fileURLToPath(new URL("../", import.meta.url));

const dist = fileURLToPath(new URL("../internal/gatewayfrontend/dist/", import.meta.url));
test("production HTML loads entry JS and all extracted CSS, including lazy voice controls", async () => {
  const html = brotliDecompressSync(await readFile(path.join(dist, "index.html.br"))).toString();
  const dom = new JSDOM(html);
  const scripts = [...dom.window.document.querySelectorAll('script[type="module"][src]')].map((script) =>
    script.getAttribute("src"),
  );
  assert.equal(scripts.length, 1);
  const styles = [...dom.window.document.querySelectorAll('link[rel="stylesheet"]')].map((link) =>
    link.getAttribute("href"),
  );
  const files = await readdir(path.join(dist, "assets"));
  assert.deepEqual(
    styles.sort(),
    files
      .filter((name) => name.endsWith(".css.br"))
      .map((name) => "/assets/" + name.slice(0, -3))
      .sort(),
  );
  for (const url of [...styles, ...scripts]) {
    assert.ok(url.startsWith("/assets/"));
    const contents = brotliDecompressSync(await readFile(path.join(dist, url.slice(1) + ".br")));
    assert.ok(contents.length > 0);
  }
  dom.window.close();
});

// A host's Node tests, such as Playwright's, import Go Mode from node_modules, where Node does not strip types.
test("Node imports the compiled error model from node_modules and classifies an invalid answer", async () => {
  const consumer = await mkdtemp(path.join(tmpdir(), "gomode-consumer-"));
  try {
    await mkdir(path.join(consumer, "node_modules/@gomodedev"), { recursive: true });
    await symlink(root, path.join(consumer, "node_modules/@gomodedev/gomode"), "dir");
    await writeFile(
      path.join(consumer, "consumer.mjs"),
      `import { describeError, errorMessage, InvalidResponseError, validatedClient } from "@gomodedev/gomode/web/Errors";
import { defaultErrorMessages } from "@gomodedev/gomode/web/ErrorMessages";
const create = (fetchFn) => ({
  register: async () => {
    const answer = await (await fetchFn("/register")).json();
    if (typeof answer.token !== "string") throw new TypeError("AuthResponse.token: expected string");
    return answer;
  },
});
const failure = await validatedClient(create, async () => Response.json({})).register().catch((e) => e);
if (!(failure instanceof InvalidResponseError)) throw new Error("not an InvalidResponseError: " + failure);
console.log(errorMessage("Could not register.", describeError(failure, null), defaultErrorMessages, null).text);
`,
    );
    // --preserve-symlinks keeps the package's path under node_modules, as an installed package's is.
    const { stdout } = await run(process.execPath, ["--preserve-symlinks", "consumer.mjs"], { cwd: consumer });
    assert.equal(stdout.trim(), "Could not register. The server sent an unexpected answer.");
  } finally {
    await rm(consumer, { recursive: true, force: true });
  }
});

test("modules that share a source module compile with it in one shared chunk", async () => {
  const project = await mkdtemp(path.join(tmpdir(), "gomode-dist-"));
  try {
    await mkdir(path.join(project, "web/src"), { recursive: true });
    await writeFile(
      path.join(project, "package.json"),
      JSON.stringify({
        exports: {
          "./web/A": { types: "./web/dist/A.d.ts", default: "./web/dist/A.mjs" },
          "./web/B": { node: "./web/dist/B.mjs", default: "./web/src/B.ts" },
        },
      }),
    );
    await writeFile(path.join(project, "web/src/Shared.ts"), "export class Shared {}\n");
    await writeFile(path.join(project, "web/src/A.ts"), 'export { Shared as A } from "./Shared";\n');
    await writeFile(path.join(project, "web/src/B.ts"), 'export { Shared as B } from "./Shared";\n');
    const files = await compileWebDist(project);
    const chunks = [...files.keys()].filter((name) => /^chunk-\w+\.mjs$/.test(name));
    assert.deepEqual([...files.keys()].sort(), ["A.d.ts", "A.mjs", "B.mjs", ...chunks].sort());
    assert.equal(chunks.length, 1);
  } finally {
    await rm(project, { recursive: true, force: true });
  }
});
