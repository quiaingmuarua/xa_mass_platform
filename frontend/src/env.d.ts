/// <reference types="vite/client" />
declare const __LLM_DEMO__: boolean;
declare const __FRONTEND_REVISION__: string;

interface ImportMetaEnv {
  readonly VITE_RUNTIME_DATA_SOURCE?: string;
  readonly VITE_RUNTIME_API_BASE_URL?: string;
  readonly VITE_RUNTIME_PROXY_TARGET?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
