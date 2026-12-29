// Build or check the standalone frontend assets and the web modules compiled for Node.
import { brotliCompressSync, constants } from "node:zlib";
import { mkdir, readFile, readdir, rm, writeFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "vite";
import solid from "vite-plugin-solid";
import { compileWebDist } from "./web_dist.mjs";

const usage =
  "Usage: node scripts/build_frontend.mjs [--write | --help]\nCheck embedded frontend assets; --write regenerates them.";
const args = process.argv.slice(2);
if (args.length > 0 && !(args.length === 1 && args[0] === "--write")) {
  const help = args.length === 1 && ["-h", "--help"].includes(args[0]);
  (help ? console.log : console.error)(help ? usage : `Invalid arguments.\n${usage}`);
  process.exit(help ? 0 : 1);
}
const root = fileURLToPath(new URL("../", import.meta.url));
const output = path.join(root, "internal/gatewayfrontend/dist");
const result = await build({
  configFile: false,
  root: path.join(root, "internal/gatewayfrontend"),
  logLevel: "warn",
  plugins: [solid()],
  build: { write: false },
});
const assets = new Map(result.output.map((file) => [file.fileName, file.type === "chunk" ? file.code : file.source]));
const compressed = new Map(
  [...assets].map(([name, body]) => [
    name + ".br",
    brotliCompressSync(body, { params: { [constants.BROTLI_PARAM_QUALITY]: 11 } }),
  ]),
);
if (args[0] === "--write") {
  await rm(output, { recursive: true, force: true });
  for (const [name, body] of compressed) {
    const filename = path.join(output, name);
    await mkdir(path.dirname(filename), { recursive: true });
    await writeFile(filename, body);
  }
} else {
  const existing = new Set();
  for (const file of await readdir(output, { recursive: true, withFileTypes: true })) {
    if (file.isFile())
      existing.add(path.relative(output, path.join(file.parentPath, file.name)).split(path.sep).join("/"));
  }
  for (const [name, body] of compressed) {
    if (!existing.delete(name) || !body.equals(await readFile(path.join(output, name))))
      throw new Error("Embedded frontend is stale; run make fix");
  }
  if (existing.size) throw new Error("Embedded frontend has obsolete files; run make fix");
}

const distRoot = path.join(root, "web/dist");
const distFiles = await compileWebDist(root);
if (args[0] === "--write") {
  await rm(distRoot, { recursive: true, force: true });
  await mkdir(distRoot, { recursive: true });
  for (const [name, body] of distFiles) await writeFile(path.join(distRoot, name), body, "utf8");
} else {
  const existing = new Set(await readdir(distRoot));
  for (const [name, body] of distFiles) {
    if (!existing.delete(name) || (await readFile(path.join(distRoot, name), "utf8")) !== body)
      throw new Error(`web/dist/${name} is stale; run make fix`);
  }
  if (existing.size) throw new Error("web/dist has obsolete files; run make fix");
}
