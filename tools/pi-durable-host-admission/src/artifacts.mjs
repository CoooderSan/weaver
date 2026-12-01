/**
 * Files a Run produced, captured as artifacts.
 *
 * The Run result is a product contract: `artifacts` is required and has been empty for every
 * run so far, which told the platform nothing about what the agent actually wrote. Files are
 * bounded (count, size, depth) and symlinks are skipped, because a runtime that follows a link
 * out of its workspace would publish a file it does not own.
 */
import { createHash } from "node:crypto";
import { lstatSync, readdirSync, readFileSync, statSync } from "node:fs";
import { extname, join, relative, sep } from "node:path";

const MAX_FILES = 32;
const MAX_FILE_BYTES = 8 * 1024 * 1024;
const MAX_TOTAL_BYTES = 32 * 1024 * 1024;
const MEDIA_TYPES = new Map([
  [".json", "application/json"],
  [".md", "text/markdown"],
  [".txt", "text/plain"],
  [".csv", "text/csv"],
  [".html", "text/html"],
  [".js", "text/javascript"],
  [".ts", "text/typescript"],
  [".png", "image/png"],
  [".jpg", "image/jpeg"],
  [".pdf", "application/pdf"],
]);

export function collectArtifacts(root) {
  const artifacts = [];
  let total = 0;
  const walk = (directory, depth) => {
    if (depth > 8 || artifacts.length >= MAX_FILES) return;
    let entries;
    try {
      entries = readdirSync(directory, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries.sort((left, right) => left.name.localeCompare(right.name))) {
      if (artifacts.length >= MAX_FILES) return;
      const path = join(directory, entry.name);
      // Symlinks can point outside the workspace; they are not this Run's output.
      if (entry.isSymbolicLink()) continue;
      if (entry.isDirectory()) { walk(path, depth + 1); continue; }
      if (!entry.isFile()) continue;
      let size;
      try {
        size = statSync(path).size;
      } catch {
        continue;
      }
      if (size === 0 || size > MAX_FILE_BYTES || total + size > MAX_TOTAL_BYTES) continue;
      total += size;
      const bytes = readFileSync(path);
      const digest = `sha256:${createHash("sha256").update(bytes).digest("hex")}`;
      const name = relative(root, path).split(sep).join("/");
      artifacts.push({
        name: name.length <= 255 ? name : name.slice(-255),
        uri: `weaver-artifact:${digest.slice("sha256:".length)}/${encodeURIComponent(name)}`,
        digest,
        mediaType: MEDIA_TYPES.get(extname(name).toLowerCase()) ?? "application/octet-stream",
      });
    }
  };
  walk(root, 0);
  return artifacts;
}

/** True when the file is plain: no device nodes, no links, inside the workspace. */
export function isRegularWorkspaceFile(root, candidate) {
  try {
    const info = lstatSync(candidate);
    if (!info.isFile()) return false;
    return relative(root, candidate).split(sep).every((part) => part !== ".." && part !== ".");
  } catch {
    return false;
  }
}
