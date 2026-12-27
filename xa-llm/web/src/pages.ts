export const pagePaths = {
  models: "/llm/",
  chat: "/llm/playground",
  usage: "/llm/usage",
  guide: "/llm/guide",
  keys: "/llm/keys",
  members: "/llm/members",
  agents: "/llm/agents",
  customers: "/llm/customers",
  providers: "/llm/providers",
  scheduling: "/llm/scheduling",
  configuration: "/llm/configuration",
  login: "/llm/login"
} as const;
export type Page = keyof typeof pagePaths;
export const customerTabs = {
  overview: "客户概览",
  list: "客户列表",
  history: "消费明细"
} as const;
export function customerTab(tab: unknown): keyof typeof customerTabs {
  return tab === "list" || tab === "history" ? tab : "overview";
}
export const oldPaths = ["/llm", "/chat", "/chat/"];
export const sitePaths = [...Object.values(pagePaths), ...oldPaths] as string[];
export const definitionTabs = {
  "model-providers": "模型厂商",
  "actual-models": "实际模型",
  "api-providers": "API 渠道"
} as const;
export type DefinitionTab = keyof typeof definitionTabs;
export const isDefinitionTab = (key: string): key is DefinitionTab =>
  Object.hasOwn(definitionTabs, key);
export const resourceTabs = {
  ...definitionTabs,
  "actual-models": "模型库",
  "model-groups": "用户组",
  "consumer-grants": "成员分组",
  "remote-approvals": "远程渠道审批",
  services: "模型服务",
  overview: "资源总览",
  models: "模型供给",
  channels: "Host 渠道",
  instances: "Provider 实例",
  hosts: "Hosts"
} as const;
export type Tab = keyof typeof resourceTabs;
export const executionSections = {
  overview: "资源总览",
  instances: "模型服务"
} as const;
export function executionSection(tab: Tab) {
  switch (tab) {
    case "overview":
    case "models":
      return "overview";
    case "services":
    case "instances":
    case "hosts":
    case "channels":
      return "instances";
  }
}
export function resourceTab(value: unknown): Tab {
  return typeof value === "string" && Object.hasOwn(resourceTabs, value)
    ? (value as Tab)
    : "instances";
}
export function resourceLink(tab: Tab, host?: string, id?: string) {
  const query: Record<string, string> = { tab };
  if (host) query.host = host;
  if (id)
    query[
      isDefinitionTab(tab)
        ? "definition"
        : tab === "models"
          ? "model"
          : tab === "channels"
            ? "channel"
            : "instance"
    ] = id;
  return { path: pagePaths.providers, query };
}
export function desktopLink(channel?: string) {
  const link = resourceLink("api-providers", undefined, channel);
  link.query.action = "desktop";
  return link;
}
