import { build } from "esbuild";
import { copyFileSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const outDir = resolve(process.argv[2] || resolve(here, "../app/src/main/assets/viewer"));

mkdirSync(outDir, { recursive: true });

await build({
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

await build({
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
