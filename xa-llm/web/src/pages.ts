export const pagePaths = {
  models: "/llm/",
  chat: "/llm/playground",
  usage: "/llm/usage",
  guide: "/llm/guide",
  members: "/llm/members",
  providers: "/llm/providers",
  scheduling: "/llm/scheduling",
  configuration: "/llm/configuration",
  login: "/llm/login"
} as const;
export type Page = keyof typeof pagePaths;
export const oldPaths = ["/llm", "/chat", "/chat/"];
export const sitePaths = [...Object.values(pagePaths), ...oldPaths] as string[];
export const resourceTabs = {
  overview: "资源总览",
  models: "模型供给",
  channels: "API 渠道",
  instances: "Provider 实例",
  hosts: "Hosts"
} as const;
export type Tab = keyof typeof resourceTabs;
export function resourceTab(value: unknown): Tab {
  return typeof value === "string" && Object.hasOwn(resourceTabs, value)
    ? (value as Tab)
    : "instances";
}
export function resourceLink(tab: Tab, host?: string, id?: string) {
  const query: Record<string, string> = { tab };
  if (host) query.host = host;
  if (id)
    query[tab === "models" ? "model" : tab === "channels" ? "channel" : "instance"] =
      id;
  return { path: pagePaths.providers, query };
}
