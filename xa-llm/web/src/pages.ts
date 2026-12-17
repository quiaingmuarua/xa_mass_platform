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
