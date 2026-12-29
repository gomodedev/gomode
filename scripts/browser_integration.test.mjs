// Proves the public browser integration keeps voice runtime and overlay code outside its eager production graph.
import assert from "node:assert/strict";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { build } from "vite";
import solid from "vite-plugin-solid";

const root = fileURLToPath(new URL("../", import.meta.url));

/** Returns the modules of one chunk as paths relative to the repository. */
const sources = (chunk) => chunk.moduleIds.map((id) => path.relative(root, id));

/** Bundles entry points and returns every module the bundler loaded, relative to the repository. */
async function loadedModules(input, plugins) {
  const loaded = [];
  await build({
    configFile: false,
    root,
    logLevel: "warn",
    plugins: [
      ...plugins,
      { name: "record-modules", moduleParsed: ({ id }) => void loaded.push(path.relative(root, id)) },
    ],
    build: { write: false, rolldownOptions: { input } },
  });
  return loaded.sort();
}

test("a production consumer loads voice runtime and UI only through its dynamic boundary", async () => {
  const { output } = await build({
    configFile: false,
    root,
    logLevel: "warn",
    plugins: [solid()],
    build: { write: false, rolldownOptions: { input: path.join(root, "web/tests/browser-integration.tsx") } },
  });
  const chunks = new Map(output.filter((file) => file.type === "chunk").map((chunk) => [chunk.fileName, chunk]));
  const entry = [...chunks.values()].find((chunk) => chunk.isEntry);
  assert.ok(entry);
  const eager = new Set();
  const visit = (chunk) => {
    if (eager.has(chunk)) return;
    eager.add(chunk);
    for (const name of chunk.imports) visit(chunks.get(name));
  };
  visit(entry);
  const eagerInputs = [...eager].flatMap(sources);
  assert.ok(eagerInputs.includes("web/src/BrowserVoiceShell.tsx"));
  assert.ok(eagerInputs.includes("web/src/FrontendVoiceTools.ts"));
  // The shell lists setup and context problems before the runtime loads.
  assert.ok(eagerInputs.includes("web/src/VoiceIssues.ts"));
  assert.ok(eagerInputs.includes("web/src/VoiceIssueList.tsx"));
  for (const optional of ["web/src/VoiceSession.ts", "web/src/VoiceOverlay.tsx", "web/src/BrowserVoiceRuntime.tsx"]) {
    assert.ok(!eagerInputs.includes(optional), `${optional} leaked into the eager graph`);
    assert.ok(
      [...chunks.values()].some((chunk) => sources(chunk).includes(optional)),
      `${optional} was missing from production output`,
    );
  }
  const runtime = path.join(root, "web/src/BrowserVoiceRuntime.tsx");
  const dynamic = [...chunks.values()].filter((chunk) => chunk.isDynamicEntry && chunk.facadeModuleId === runtime);
  assert.equal(dynamic.length, 1);
  console.log(
    JSON.stringify({
      eagerJavaScriptBytes: [...eager].reduce((size, chunk) => size + Buffer.byteLength(chunk.code), 0),
      optionalRuntimeBytes: Buffer.byteLength(dynamic[0].code),
    }),
  );
});

test("SDK exports require an explicit protocol version", () => {
  for (const [family, versions] of [
    ["gomode", ["v1"]],
    ["mcp", ["v1"]],
    ["oauth", ["v1"]],
    ["voicegateway", ["v2"]],
  ]) {
    for (const version of versions) {
      const resolved = import.meta.resolve(`@gomodedev/gomode/sdk/${family}/${version}/types.gen`);
      assert.equal(resolved, new URL(`../sdk/${family}/ts/${version}/types.gen`, import.meta.url).href);
    }
    assert.throws(() => import.meta.resolve(`@gomodedev/gomode/sdk/${family}/types.gen`), {
      code: "ERR_PACKAGE_PATH_NOT_EXPORTED",
    });
  }
});

test("shared voice and error catalogs have no runtime or UI dependency", async () => {
  const catalogs = [
    "web/src/ErrorMessages.ts",
    "web/src/VoiceMessages.ts",
    "web/src/errorMessages/de.ts",
    "web/src/errorMessages/es.ts",
    "web/src/errorMessages/fr.ts",
    "web/src/voiceMessages/de.ts",
    "web/src/voiceMessages/es.ts",
    "web/src/voiceMessages/fr.ts",
  ];
  const input = Object.fromEntries(catalogs.map((name) => [name, path.join(root, name)]));
  assert.deepEqual(await loadedModules(input, []), catalogs);
});

test("the public network observer has no voice or UI runtime dependency", async () => {
  const host = path.join(root, "host-network-observer.ts");
  const source = 'export { observeNetworkChanges } from "@gomodedev/gomode/web/NetworkChanges";';
  const plugin = {
    name: "host",
    resolveId: (id) => (id === host ? id : null),
    load: (id) => (id === host ? source : null),
  };
  assert.deepEqual(await loadedModules(host, [plugin]), ["host-network-observer.ts", "web/src/NetworkChanges.ts"]);
});
