import { sitePaths } from "../xa-llm/web/src/pages";
import { normalizePath } from "vite";
import { readFile } from "node:fs/promises";
import { fileURLToPath, URL } from "node:url";

import vue from "@vitejs/plugin-vue";
import { defineConfig, loadEnv, type Connect, type Plugin } from "vite";
import { docsDeliveryPlugin } from "./docs/delivery";
import { developmentWatchExcludes, git } from "./docs/site.mjs";

const diagnosticCodesPath = "/reference/platform-diagnostic-codes.json";
const chatWeb = fileURLToPath(new URL("../xa-llm/web/", import.meta.url));
const diagnosticCodesFile = fileURLToPath(
  new URL(
    "../distribution/server/build/generated/reference/" +
      "platform-diagnostic-codes.json",
    import.meta.url
  )
);

// A root-relative HTML input lets Vite emit llm/index.html without copying the app into Console.
const llmHtml = normalizePath(
  fileURLToPath(new URL("./llm/index.html", import.meta.url))
);
const readLlm = () => readFile(chatWeb + "index.html", "utf8");
function independentSite(): Plugin {
  return {
    name: "xa-llm-entry",
    enforce: "pre",
    resolveId(id) {
      if (normalizePath(id) === llmHtml) return llmHtml;
    },
    load(id) {
      if (normalizePath(id) === llmHtml) {
        this.addWatchFile(chatWeb + "index.html");
        return readLlm();
      }
    },
    configureServer(server) {
      server.middlewares.use(async (req, res, next) => {
        const path = req.url?.split("?")[0] ?? "";
        if (!sitePaths.includes(path)) {
          if (path.startsWith("/llm/") || path.startsWith("/chat/")) {
            res.statusCode = 404;
            res.end();
            return;
          }
          return next();
        }
        try {
          const html = await server.transformIndexHtml(
            "/llm/index.html",
            await readLlm()
          );
          res.setHeader("Content-Type", "text/html; charset=utf-8");
          res.end(html);
        } catch (e) {
          next(e);
        }
      });
    },
    configurePreviewServer(server) {
      server.middlewares.use((req, res, next) => {
        const path = req.url?.split("?")[0] ?? "";
        if (sitePaths.includes(path)) req.url = "/llm/index.html";
        else if (path.startsWith("/llm/") || path.startsWith("/chat/")) {
          res.statusCode = 404;
          res.end();
          return;
        }
        next();
      });
    }
  };
}
function diagnosticCodesMiddleware(): Connect.NextHandleFunction {
  return async (request, response, next) => {
    const requestPath = (request.url ?? "").split("?", 1)[0];
    if (requestPath !== diagnosticCodesPath) {
      next();
      return;
    }
    if (request.method !== "GET" && request.method !== "HEAD") {
      response.statusCode = 405;
      response.setHeader("Allow", "GET, HEAD");
      response.end();
      return;
    }
    try {
      const payload = await readFile(diagnosticCodesFile);
      response.statusCode = 200;
      response.setHeader("Content-Type", "application/json; charset=utf-8");
      response.setHeader("Cache-Control", "no-store");
      response.end(request.method === "HEAD" ? undefined : payload);
    } catch (error) {
      if (error instanceof Error && "code" in error && error.code === "ENOENT") {
        response.statusCode = 404;
        response.setHeader("Content-Type", "text/plain; charset=utf-8");
        response.end(
          "Generate the dictionary with " +
            ".\\gradlew.bat " +
            ":distribution:server:generatePlatformDiagnosticCodes"
        );
        return;
      }
      next(error);
    }
  };
}

function platformDiagnosticCodesPlugin(): Plugin {
  const install = (middlewares: Connect.Server) => {
    middlewares.use(diagnosticCodesMiddleware());
  };
  return {
    name: "xa-mass-platform-diagnostic-codes",
    configureServer(server) {
      install(server.middlewares);
    },
    configurePreviewServer(server) {
      install(server.middlewares);
    }
  };
}

function proxyFor(target: string, docs = false) {
  return {
    ...(docs
      ? {
          "/docs": {
            target: "http://127.0.0.1:5174",
            changeOrigin: false,
            ws: true
          }
        }
      : {}),
    "^/api(?:/|$)": {
      target,
      changeOrigin: false
    }
  };
}

function frontendRevision() {
  const sha = process.env.VERCEL_GIT_COMMIT_SHA;
  if (sha && /^[0-9a-f]{40}$/i.test(sha)) return sha.slice(0, 9);
  try {
    return git("rev-parse", "HEAD").slice(0, 9);
  } catch {
    return "未提供";
  }
}

export default defineConfig(({ mode, command }) => {
  if (mode === "llm-preview" && command !== "serve")
    throw new Error("llm-preview is development only");
  // Both explicit demos use the same fixtures. Never enable them from a URL or stored setting.
  const demo = mode === "llm-preview" || mode === "mock";
  const skipDocs = mode === "lab" || process.env.VITE_SKIP_DOCS === "1";
  if (demo) process.env.VITE_RUNTIME_DATA_SOURCE = "mock";
  const env = loadEnv(mode, process.cwd(), "");
  const proxyTarget = env.VITE_RUNTIME_PROXY_TARGET || "http://127.0.0.1:18082";

  return {
    define: {
      __LLM_DEMO__: JSON.stringify(demo),
      __FRONTEND_REVISION__: JSON.stringify(frontendRevision())
    },
    plugins: [
      independentSite(),
      {
        name: "entry-recovery",
        apply: "build",
        async transformIndexHtml() {
          // The failure UI must be executable even if no external module loads.
          const file = new URL("./entry-recovery.js", import.meta.url);
          return [
            {
              tag: "script",
              injectTo: "head",
              children: await readFile(file, "utf8")
            }
          ];
        }
      },
      vue(),
      platformDiagnosticCodesPlugin(),
      ...(skipDocs ? [] : [docsDeliveryPlugin()])
    ],
    resolve: {
      alias: {
        "/llm-entry.ts": chatWeb + "src/main.ts",
        "@/llm": fileURLToPath(new URL("../xa-llm/web/src", import.meta.url)),
        "@": fileURLToPath(new URL("./src", import.meta.url))
      },
      dedupe: [
        "vue",
        "pinia",
        "vue-router",
        "zod",
        "ai",
        "@ai-sdk/anthropic",
        "@ai-sdk/openai",
        "element-plus",
        "@element-plus/icons-vue",
        "vitest"
      ]
    },
    // The SDKs are loaded on the first send. Discovering them then makes
    // the dev server reload the page in the middle of that request.
    optimizeDeps: {
      include: ["ai", "@ai-sdk/anthropic", "@ai-sdk/openai"]
    },
    server: {
      host: "127.0.0.1",
      port: 5173,
      strictPort: true,
      fs: {
        allow: [
          fileURLToPath(new URL(".", import.meta.url)),
          chatWeb,
          ...(demo
            ? [
                fileURLToPath(
                  new URL("../xa-llm/provider-simulator/web/demo.mp4", import.meta.url)
                )
              ]
            : [])
        ]
      },
      watch: { ignored: developmentWatchExcludes() },
      proxy: mode === "chat-mock" || demo ? undefined : proxyFor(proxyTarget, true)
    },
    preview: {
      host: "127.0.0.1",
      port: 4173,
      strictPort: true,
      proxy: demo ? undefined : proxyFor(proxyTarget)
    },
    build: {
      outDir: mode === "mock" ? "dist-demo" : "dist",
      emptyOutDir: true,
      target: "es2022",
      sourcemap: false,
      rollupOptions: {
        input: {
          console: fileURLToPath(new URL("./index.html", import.meta.url)),
          llm: llmHtml
        },
        output: {
          chunkFileNames: "static/js/[name]-[hash].js",
          entryFileNames: "static/js/[name]-[hash].js",
          assetFileNames: "static/[ext]/[name]-[hash][extname]"
        }
      }
    },
    test: {
      server: { deps: { inline: ["element-plus"] } },
      environment: "jsdom",
      include: ["tests/**/*.test.ts", "../xa-llm/web/tests/**/*.test.ts"],
      setupFiles: ["./tests/setup.ts"],
      coverage: {
        provider: "v8",
        reporter: ["text", "html"]
      }
    }
  };
});
