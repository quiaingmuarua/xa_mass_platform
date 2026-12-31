import type { Demo } from "@/llm/preview/data";
import { createPreviewTransport } from "@/llm/preview/transport";
import type { WorkspaceTransport } from "@/llm/shared/api";

// Pure editor tests must explicitly admit a manager. The live demo denies missing identities.
export function asManager(demo: Demo): WorkspaceTransport {
  const transport = createPreviewTransport(demo);
  return (base, signal, path, body, caller, keyId) =>
    transport(
      base,
      signal,
      path,
      body,
      caller ?? { userId: "1000", role: "admin" },
      keyId
    );
}
