// Compile the web/src modules that package.json exports from web/dist, for Node consumers.
import { readFile } from "node:fs/promises";
import path from "node:path";
import ts from "typescript";
import { build } from "vite";

const HEADER = "// Code generated from web/src by scripts/build_frontend.mjs. DO NOT EDIT.\n\n";

/**
 * Returns the files of root's web/dist by name: each web/src module whose export in root's package.json names a
 * web/dist/<name>.mjs, such as the Playwright helpers and the error model, so a host's Node tests can import it
 * from node_modules, where Node refuses to strip types. Vite bundles them together, so a module that two of
 * them import lands once in a shared chunk; a dist <name>.d.ts that an export names comes from tsc.
 */
export async function compileWebDist(root) {
  const packageJson = JSON.parse(await readFile(path.join(root, "package.json"), "utf8"));
  const targets = Object.values(packageJson.exports).flatMap((target) =>
    typeof target === "string" ? [target] : Object.values(target),
  );
  const names = (pattern) => [...new Set(targets.flatMap((target) => pattern.exec(target)?.[1] ?? []))].sort();
  const modules = names(/^\.\/web\/dist\/(\w+)\.mjs$/);
  const declarations = names(/^\.\/web\/dist\/(\w+)\.d\.ts$/);
  const files = new Map();
  const [bundled] = await build({
    configFile: false,
    root,
    logLevel: "warn",
    build: {
      write: false,
      minify: false,
      target: "es2022",
      lib: {
        entry: Object.fromEntries(modules.map((name) => [name, path.join(root, `web/src/${name}.ts`)])),
        formats: ["es"],
      },
      rolldownOptions: {
        output: { entryFileNames: "[name].mjs", chunkFileNames: "chunk-[hash].mjs" },
      },
    },
  });
  for (const file of bundled.output) files.set(file.fileName, HEADER + file.code);
  const program = ts.createProgram(
    declarations.map((name) => path.join(root, `web/src/${name}.ts`)),
    {
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.ESNext,
      moduleResolution: ts.ModuleResolutionKind.Bundler,
      declaration: true,
      emitDeclarationOnly: true,
      strict: true,
      skipLibCheck: true,
      noEmitOnError: true,
    },
  );
  const emitted = program.emit(undefined, (fileName, text) => {
    const name = path.basename(fileName);
    if (declarations.includes(name.replace(/\.d\.ts$/, ""))) files.set(name, HEADER + text);
  });
  const diagnostics = ts.getPreEmitDiagnostics(program).concat(emitted.diagnostics);
  if (emitted.emitSkipped || diagnostics.length)
    throw new Error(
      `Could not declare web/dist: ${diagnostics.map((d) => ts.flattenDiagnosticMessageText(d.messageText, "\n")).join("; ")}`,
    );
  const missing = [...modules.map((name) => `${name}.mjs`), ...declarations.map((name) => `${name}.d.ts`)].filter(
    (name) => !files.has(name),
  );
  if (missing.length) throw new Error(`web/dist lacks ${missing.join(", ")}`);
  return files;
}
