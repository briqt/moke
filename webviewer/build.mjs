import { build } from "esbuild";
import { copyFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const outDir = resolve(process.argv[2] || resolve(here, "../app/src/main/assets/viewer"));

mkdirSync(outDir, { recursive: true });

const script = await build({
  absWorkingDir: here,
  metafile: true,
  entryPoints: [resolve(here, "src/viewer.js")],
  outfile: resolve(outDir, "viewer.js"),
  bundle: true,
  format: "iife",
  platform: "browser",
  target: ["chrome100"],
  minify: true,
  legalComments: "none",
  charset: "utf8",
  logLevel: "warning",
});

const style = await build({
  absWorkingDir: here,
  metafile: true,
  entryPoints: [resolve(here, "src/viewer.css")],
  outfile: resolve(outDir, "viewer.css"),
  bundle: true,
  minify: true,
  legalComments: "none",
  charset: "utf8",
  logLevel: "warning",
  external: ["https://viewer.moke.invalid/*"],
});

const html = readFileSync(resolve(here, "src/viewer.html"), "utf8")
  .replace(/\r\n/g, "\n")
  .trim() + "\n";
writeFileSync(resolve(outDir, "viewer.html"), html, "utf8");

// List the bundled packages for their license notices. A package can be nested below another one.
const inputs = [script, style].flatMap((result) => Object.keys(result.metafile.inputs));
const packages = inputs.map((path) => path.match(/^(?:.*\/)?node_modules\/(?:@[^/]+\/)?[^/]+/)?.[0]);
for (const path of new Set(packages.filter(Boolean))) {
  const { name, version } = JSON.parse(readFileSync(resolve(here, path, "package.json"), "utf8"));
  console.log(`${name} ${version}\t${resolve(here, path)}`);
}
