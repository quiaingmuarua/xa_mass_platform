// Deployment names and search terms for the supported labs.
export const makers = {
  Google: { name: "Google", aliases: ["Gemini"] },
  OpenAI: { name: "OpenAI", aliases: ["GPT"] },
  Qwen: { name: "Alibaba · Qwen", aliases: ["阿里", "通义千问"] },
  MiniMax: { name: "MiniMax", aliases: [] },
  xAI: { name: "xAI", aliases: ["Grok"] },
  Mistral: { name: "Mistral AI", aliases: [] },
  ByteDance: { name: "ByteDance", aliases: ["豆包", "Doubao", "字节跳动"] },
  DeepSeek: { name: "DeepSeek", aliases: ["深度求索"] },
  Anthropic: { name: "Anthropic", aliases: ["Claude"] },
  Zhipu: { name: "Zhipu", aliases: ["智谱", "智谱 AI", "GLM"] },
  Moonshot: { name: "Moonshot", aliases: ["月之暗面", "Kimi"] }
};
export const presets = [
  {
    id: "opencode-go",
    reviewedAt: "2026-12-19",
    catalog: "opencode-go",
    name: "OpenCode Go",
    description: "编码订阅",
    usage: "subscription",
    auth: "bearer",
    endpoint: "https://opencode.ai/inference/go/anthropic/v1/messages",
    docs: "https://opencode.ai/docs/console/harnesses/claude-code/"
  },
  {
    id: "deepseek-direct",
    reviewedAt: "2026-12-19",
    catalog: "deepseek",
    name: "DeepSeek Official",
    description: "官方 API",
    usage: "pay-as-you-go",
    auth: "bearer",
    endpoint: "https://api.deepseek.com/anthropic/v1/messages",
    docs: "https://api-docs.deepseek.com/guides/anthropic_api",
    responses: "https://api.deepseek.com/responses"
  },
  {
    id: "ark-native",
    catalog: "volcengine",
    name: "火山方舟",
    reviewedAt: "2027-01-02",
    description: "北京区 · 文本与视频",
    usage: "pay-as-you-go",
    auth: "x-api-key",
    endpoint: "https://ark.cn-beijing.volces.com/api/compatible/v1/messages",
    responses: "https://ark.cn-beijing.volces.com/api/v3/responses",
    video: "https://ark.cn-beijing.volces.com/api/v3/contents/generations/tasks",
    docs: "https://console.volcengine.com/ark/region:cn-beijing/docs/choose-api"
  },
  {
    id: "anthropic-direct",
    reviewedAt: "2026-12-19",
    catalog: "anthropic",
    name: "Anthropic Official",
    description: "官方 API",
    usage: "pay-as-you-go",
    auth: "x-api-key",
    endpoint: "https://api.anthropic.com/v1/messages",
    docs: "https://platform.claude.com/docs/en/models/overview"
  }
] as const;
export type Preset = (typeof presets)[number];
