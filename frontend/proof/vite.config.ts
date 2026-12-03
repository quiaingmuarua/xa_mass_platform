import { fileURLToPath, URL } from "node:url";
import { defineConfig } from "vite";

export default defineConfig({
  resolve: { alias: { "@": fileURLToPath(new URL("../src", import.meta.url)) } },
  build: {
    target: "node22",
    outDir: "../distribution/server/build/preview/proof-tools",
    emptyOutDir: false,
    lib: {
      entry: fileURLToPath(new URL("batch-checks-config.ts", import.meta.url)),
      formats: ["es"],
      fileName: () => "batch-checks-config.mjs"
    },
    rollupOptions: { external: [/^node:/] }
  }
});
