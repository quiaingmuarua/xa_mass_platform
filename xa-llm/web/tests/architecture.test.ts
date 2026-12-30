import fs from "node:fs";
import path from "node:path";
import { describe, expect, it } from "vitest";

const repoRoot = fs.existsSync(path.resolve(process.cwd(), "xa-llm/web/src"))
  ? process.cwd()
  : path.resolve(process.cwd(), "..");
const srcRoot = path.join(repoRoot, "xa-llm/web/src");

function walkSourceFiles(dir: string, acc: string[] = []): string[] {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) walkSourceFiles(full, acc);
    else if (/\.(ts|vue)$/.test(entry.name)) acc.push(full);
  }
  return acc;
}

function extractScript(rel: string, content: string): string {
  if (!rel.endsWith(".vue")) return content;
  return [...content.matchAll(/<script\b[^>]*>([\s\S]*?)<\/script>/g)]
    .map((m) => m[1])
    .join("\n");
}

function domainOf(rel: string): string {
  const parts = rel.split("/");
  return parts.length > 1 ? parts[0] : "(root)";
}

function isTypeOnlyClause(clause: string): boolean {
  const trimmed = clause.trim();
  if (trimmed.startsWith("type ")) return true;
  const brace = trimmed.match(/^\{([\s\S]*)\}$/);
  if (brace) {
    const specifiers = brace[1]
      .split(",")
      .map((s) => s.trim())
      .filter(Boolean);
    return specifiers.length > 0 && specifiers.every((s) => s.startsWith("type "));
  }
  return false;
}

interface SourceFile {
  rel: string;
  domain: string;
  script: string;
  runtimeImports: string[];
  allImports: string[];
  consoleImports: string[];
}

function loadSourceGraph(): SourceFile[] {
  const fullPaths = walkSourceFiles(srcRoot);
  const relPaths = fullPaths
    .map((f) => path.relative(srcRoot, f).replace(/\\/g, "/"))
    .sort();
  const fileSet = new Set(relPaths);

  function resolveRelative(fromRel: string, specifier: string): string | null {
    if (!specifier.startsWith(".")) return null;
    const base = path.posix.normalize(
      path.posix.join(path.posix.dirname(fromRel), specifier)
    );
    return (
      [base, `${base}.ts`, `${base}.vue`, `${base}/index.ts`].find((c) =>
        fileSet.has(c)
      ) ?? null
    );
  }

  return relPaths.map((rel) => {
    const raw = fs.readFileSync(path.join(srcRoot, rel), "utf8");
    const script = extractScript(rel, raw);
    const runtimeImports: string[] = [];
    const allImports: string[] = [];
    const consoleImports: string[] = [];

    const staticRe = /(?:^|\n)\s*import\s+([\s\S]*?)\s+from\s+["']([^"']+)["']/g;
    for (const match of script.matchAll(staticRe)) {
      const specifier = match[2];
      if (specifier.startsWith("@/") && !specifier.startsWith("@/llm/")) {
        consoleImports.push(specifier);
        continue;
      }
      const resolved = resolveRelative(rel, specifier);
      if (!resolved) continue;
      allImports.push(resolved);
      if (!isTypeOnlyClause(match[1])) runtimeImports.push(resolved);
    }

    for (const match of script.matchAll(/import\(\s*["']([^"']+)["']\s*\)/g)) {
      const specifier = match[1];
      if (specifier.startsWith("@/") && !specifier.startsWith("@/llm/")) {
        consoleImports.push(specifier);
        continue;
      }
      const resolved = resolveRelative(rel, specifier);
      if (resolved) allImports.push(resolved);
    }

    return {
      rel,
      domain: domainOf(rel),
      script,
      runtimeImports,
      allImports,
      consoleImports
    };
  });
}

const files = loadSourceGraph();

// Explicit shrink-only allowlists for legacy cross-domain runtime imports.
// Never add new entries casually; shrink these sets as legacy edges are retired.
const SHARED_RUNTIME_ALLOWLIST = new Set<string>([
  "shared/observations.ts -> supply/summary.ts"
]);

const CONSUMPTION_TO_SUPPLY_ALLOWLIST = new Set<string>([
  "consumption/KeyPanel.vue -> supply/onboarding.ts",
  "consumption/keys.ts -> supply/summary.ts",
  "consumption/policy.ts -> supply/definitions.ts",
  "consumption/policy.ts -> supply/summary.ts"
]);

const LEAF_DOMAINS = new Set([
  "chat",
  "configuration",
  "login",
  "members",
  "scheduling",
  "usage"
]);

const LEAF_CROSS_DOMAIN_ALLOWLIST = new Set<string>([
  "chat/ChatPage.vue -> consumption/access.ts",
  "chat/ChatPage.vue -> consumption/keys.ts",
  "configuration/TaskLifecycle.vue -> usage/usage.ts",
  "usage/CallDetail.vue -> supply/summary.ts"
]);

// Business domains must consume /api/v1/llm/* via shared/api.ts (apiTransportKey),
// never branching on preview/data or demoKey. Only explicit preview-only UI chrome
// controls remain in this shrink-only allowlist.
const PREVIEW_UI_CHROME_ALLOWLIST = new Set<string>([
  "chat/ChatSessionProvider.vue -> preview/key.ts",
  "configuration/TaskLifecycle.vue -> preview/key.ts",
  "resources/ResourceDetail.vue -> preview/edit.ts",
  "resources/ResourceDetail.vue -> preview/key.ts",
  "resources/Resources.vue -> preview/Editor.vue",
  "resources/Resources.vue -> preview/edit.ts",
  "supply/InstanceCooldown.vue -> preview/key.ts"
]);

// Explicit shrink-only allowlist of main Console (@/) foundation modules
// that xa-llm/web/src may import. Prevents coupling to Console business views.
const CONSOLE_SHARED_ALLOWLIST = new Set<string>([
  "@/access-policy",
  "@/access-session",
  "@/LoginMethods.vue",
  "@/current-user",
  "@/development-users",
  "@/demo-directory",
  "@/layouts/AppSwitch.vue",
  "@/layouts/BuildInfo.vue",
  // Shared pure calendar formatting for the two reporting surfaces.
  "@/report-calendar",
  "@/runtime-context",
  "@/runtime-viewer/config",
  "@/runtime-viewer/data-source",
  "@/runtime-viewer/types",
  "@/runtime-viewer/worker-group-bindings",
  "@/runtime-viewer/worker-pool-observation",
  "@/stores/theme",
  "@/task-caller",
  "@/worker-status/data-source",
  "@/worker-status/presentation",
  "@/worker-status/types"
]);

function assertMatchesShrinkOnlyAllowlist(
  actualEdges: string[],
  allowlist: Set<string>,
  ruleHint: string
) {
  const actualSet = new Set(actualEdges);
  const unexpected = [...actualSet].filter((e) => !allowlist.has(e)).sort();
  const stale = [...allowlist].filter((e) => !actualSet.has(e)).sort();

  expect(
    unexpected,
    `Unexpected cross-domain runtime import(s) violating "${ruleHint}":\n${unexpected.join("\n")}`
  ).toEqual([]);
  expect(
    stale,
    `Stale entry/entries in shrink-only allowlist for "${ruleHint}" (please remove them):\n${stale.join("\n")}`
  ).toEqual([]);
}

describe("xa-llm/web architecture boundaries", () => {
  it("forbids untyped string provide()/inject() keys (use typed InjectionKey)", () => {
    const violations: string[] = [];
    for (const file of files) {
      for (const m of file.script.matchAll(
        /\b(provide|inject)\s*\(\s*["'`][^"'`]+["'`]/g
      )) {
        violations.push(`${file.rel}: ${m[0]}`);
      }
    }
    expect(
      violations,
      "Use a typed InjectionKey (e.g. from shared/context.ts) instead of raw string provide/inject keys."
    ).toEqual([]);
  });

  it("forbids mid-file static import statements", () => {
    const violations: string[] = [];
    for (const file of files) {
      const lines = file.script.split(/\r?\n/);
      let seenStatement = false;
      let inImport = false;
      let inBlockComment = false;
      for (let i = 0; i < lines.length; i++) {
        const line = lines[i].trim();
        if (!line) continue;
        if (inBlockComment) {
          if (line.includes("*/")) inBlockComment = false;
          continue;
        }
        if (line.startsWith("/*")) {
          if (!line.includes("*/")) inBlockComment = true;
          continue;
        }
        if (line.startsWith("//")) continue;
        if (inImport) {
          if (line.includes(";") || /from\s+["'][^"']+["']/.test(line))
            inImport = false;
          continue;
        }
        if (/^import\b/.test(line) && !/^import\s*\(/.test(line)) {
          if (seenStatement) {
            violations.push(`${file.rel}:L${i + 1}: ${line}`);
          }
          if (
            !line.includes(";") &&
            !/from\s+["'][^"']+["']/.test(line) &&
            !/^import\s+["']/.test(line)
          ) {
            inImport = true;
          }
          continue;
        }
        seenStatement = true;
      }
    }
    expect(
      violations,
      "Keep all static import statements at the top of each file or <script> block."
    ).toEqual([]);
  });

  it("forbids static runtime circular dependencies", () => {
    const graph = new Map(files.map((f) => [f.rel, f.runtimeImports]));
    const state = new Map<string, 0 | 1 | 2>();
    const stack: string[] = [];
    const cycles: string[] = [];

    function dfs(node: string) {
      state.set(node, 1);
      stack.push(node);
      for (const next of graph.get(node) ?? []) {
        const st = state.get(next) ?? 0;
        if (st === 1) {
          cycles.push([...stack.slice(stack.indexOf(next)), next].join(" -> "));
        } else if (st === 0) {
          dfs(next);
        }
      }
      stack.pop();
      state.set(node, 2);
    }

    for (const file of files) {
      if ((state.get(file.rel) ?? 0) === 0) dfs(file.rel);
    }

    expect(
      cycles,
      "Break static runtime circular dependencies by extracting shared primitives to shared/ or using import type."
    ).toEqual([]);
  });

  it("keeps shared/ independent of business domains", () => {
    const edges = files
      .filter((f) => f.domain === "shared")
      .flatMap((f) =>
        f.runtimeImports
          .filter((target) => {
            const targetDomain = domainOf(target);
            return targetDomain !== "shared" && targetDomain !== "(root)";
          })
          .map((target) => `${f.rel} -> ${target}`)
      );

    assertMatchesShrinkOnlyAllowlist(
      edges,
      SHARED_RUNTIME_ALLOWLIST,
      "shared/ must not depend on business domains at runtime"
    );
  });

  it("enforces boundaries between consumption/ and supply/", () => {
    const consumptionToSupplyManaged = files
      .filter((f) => f.domain === "consumption")
      .flatMap((f) =>
        f.runtimeImports
          .filter((t) => t === "supply/managed.ts")
          .map((t) => `${f.rel} -> ${t}`)
      );
    expect(
      consumptionToSupplyManaged,
      "consumption/ must use shared/api.ts instead of importing supply/managed.ts."
    ).toEqual([]);

    const consumptionToSupply = files
      .filter((f) => f.domain === "consumption")
      .flatMap((f) =>
        f.runtimeImports
          .filter((t) => domainOf(t) === "supply")
          .map((t) => `${f.rel} -> ${t}`)
      );
    assertMatchesShrinkOnlyAllowlist(
      consumptionToSupply,
      CONSUMPTION_TO_SUPPLY_ALLOWLIST,
      "consumption/ -> supply/ runtime dependency"
    );

    const supplyToConsumption = files
      .filter((f) => f.domain === "supply")
      .flatMap((f) =>
        f.runtimeImports
          .filter((t) => domainOf(t) === "consumption")
          .map((t) => `${f.rel} -> ${t}`)
      );
    expect(
      supplyToConsumption,
      "Compose access actions at the workspace, outside the supply editor."
    ).toEqual([]);

    const supplyToResources = files
      .filter((f) => f.domain === "supply")
      .flatMap((f) =>
        f.runtimeImports
          .filter((t) => domainOf(t) === "resources")
          .map((t) => `${f.rel} -> ${t}`)
      );
    expect(
      supplyToResources,
      "supply/ must not import runtime code from resources/ (type-only imports are allowed)."
    ).toEqual([]);
  });

  it("prevents leaf feature domains from accumulating new cross-domain runtime coupling", () => {
    const allowedTargets = new Set(["(root)", "shared", "preview"]);
    const edges = files
      .filter((f) => LEAF_DOMAINS.has(f.domain))
      .flatMap((f) =>
        f.runtimeImports
          .filter((target) => {
            const targetDomain = domainOf(target);
            return targetDomain !== f.domain && !allowedTargets.has(targetDomain);
          })
          .map((target) => `${f.rel} -> ${target}`)
      );

    assertMatchesShrinkOnlyAllowlist(
      edges,
      LEAF_CROSS_DOMAIN_ALLOWLIST,
      "leaf feature domain cross-domain runtime import"
    );
  });

  it("isolates preview/ behind the HTTP transport boundary and forbids business-domain preview imports", () => {
    const edges = files
      .filter((f) => f.domain !== "(root)" && f.domain !== "preview")
      .flatMap((f) =>
        f.allImports
          .filter((target) => domainOf(target) === "preview" || target === "preview.ts")
          .map((target) => `${f.rel} -> ${target}`)
      );

    assertMatchesShrinkOnlyAllowlist(
      edges,
      PREVIEW_UI_CHROME_ALLOWLIST,
      "business domains must use useWorkspaceApi()/previewModeKey instead of importing preview/"
    );
  });

  it("keeps the shared report calendar independent of both applications", () => {
    const calendar = fs.readFileSync(
      path.join(repoRoot, "frontend/src/report-calendar.ts"),
      "utf8"
    );
    expect(calendar).not.toMatch(/\bimport\b|\bfrom\s*["']/);
  });

  it("restricts main Console (@/) imports to approved shared foundation modules", () => {
    const used = files.flatMap((f) => f.consoleImports);
    assertMatchesShrinkOnlyAllowlist(
      used,
      CONSOLE_SHARED_ALLOWLIST,
      "xa-llm/web/src may only import approved shared Console foundation modules (@/)"
    );
  });
});
