// Builds the extension into dist/ (load that folder in chrome://extensions).
// Firebase is bundled in, because Manifest V3 extensions can't load remote code.
import * as esbuild from "esbuild";
import fs from "node:fs";
import path from "node:path";

const root = path.dirname(new URL(import.meta.url).pathname);
const dist = path.join(root, "dist");
fs.rmSync(dist, { recursive: true, force: true });
fs.mkdirSync(dist, { recursive: true });

await esbuild.build({
  entryPoints: {
    background: path.join(root, "src/background.js"),
    offscreen: path.join(root, "src/offscreen.js"),
    popup: path.join(root, "src/popup.js"),
  },
  outdir: dist,
  bundle: true,
  format: "esm",
  minify: true,
  target: "chrome116",
  legalComments: "none",
  logLevel: "warning",
});

for (const file of ["manifest.json"]) fs.copyFileSync(path.join(root, file), path.join(dist, file));
for (const file of ["popup.html", "popup.css", "offscreen.html"]) fs.copyFileSync(path.join(root, "src", file), path.join(dist, file));
fs.cpSync(path.join(root, "icons"), path.join(dist, "icons"), { recursive: true });
console.log("Built", dist);
