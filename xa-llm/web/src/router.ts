import { createRouter, createWebHistory, type RouteRecordRaw } from "vue-router";
import {
  isDefinitionTab,
  desktopLink,
  resourceTab,
  resourceLink,
  pagePaths,
  type Page
} from "./pages";
import { llmIdentity } from "./identity";
import { keyId, usageSelection } from "./usage/selection";
import { canUseConsole } from "@/access-policy";
import type { LocationQuery } from "vue-router";
const Login = () => import("./login/Login.vue");
const LlmWorkspace = () => import("./LlmWorkspace.vue");

function fields(page: Page, query: LocationQuery) {
  const values: Record<string, string> = {};
  function take(key: string, rule: RegExp) {
    const value = query[key];
    if (typeof value === "string" && !/^(?:xak|xllm)_/.test(value) && rule.test(value))
      values[key] = value;
  }
  if (page === "customers" || page === "members") {
    take("agentId", /^[1-9a-z][a-z0-9]{3,8}$/);
    if (page === "customers") {
      take("tab", /^(overview|list|history)$/);
      take("user", /^[1-9a-z][a-z0-9]{3,8}$/);
      take("customerKind", /^(direct|managed)$/);
      take("model", /^[\w./-]{1,128}$/);
      take("period", /^(today|yesterday|7d|30d|month|previous)$/);
      take("from", /^\d{4}-\d{2}-\d{2}$/);
      take("to", /^\d{4}-\d{2}-\d{2}$/);
    }
    return values;
  }
  if (page === "providers") {
    if (query.tab === "desktop") return desktopLink().query;
    const tab = resourceTab(query.tab);
    if (query.tab) values.tab = tab;
    if (isDefinitionTab(tab))
      take(
        "definition",
        tab === "actual-models" ? /^[\w./-]{1,128}$/ : /^[\w-]{1,64}$/
      );
    if (tab === "hosts" || tab === "services") take("action", /^configure$/);
    if (tab === "api-providers") take("action", /^desktop$/);
    if (tab === "channels" || tab === "instances" || tab === "hosts")
      take("host", /^[^/\p{Cc}]{1,128}$/u);
    if (values.host && tab === "instances") take("instance", /^[\w-]{1,64}$/);
    if (values.host && tab === "channels") take("channel", /^[\w-]{1,64}$/);
    if (tab !== "models") return values;
  } else if (!["guide", "models", "scheduling", "usage", "chat"].includes(page))
    return values;
  if (page === "guide") {
    take("native", /^1$/);
    // An explicit empty maker widens a focused model link to all makers.
    take("maker", /^[a-zA-Z0-9_-]{0,64}$/);
    take("client", /^(claude|codex|desktop|sdk|http|pi)$/);
    if (values.client === "http") take("protocol", /^(responses|messages)$/);
    take("channel", /^[a-zA-Z0-9_-]{1,64}$/);
  }
  if (page === "guide" || page === "models") {
    take("keyId", keyId);
    take("group", keyId);
  }
  if (page === "usage") {
    Object.assign(values, usageSelection(query));
    take("view", /^(history|overview)$/);
    take("consumptionGroup", keyId);
    take("kind", /^video$/);
    if (values.kind) {
      take("videoTask", /^cgt-[a-f0-9]{32}$/);
      take(
        "billing",
        /^(reserved|settled|released|waived|review|free|observation_only|legacy)$/
      );
      take(
        "status",
        /^(submitting|uncertain|rejected|queued|running|succeeded|expired|failed|cancelled)$/
      );
    } else take("window", /^runtime$/);
  }
  if (page === "scheduling") take("tab", /^traces$/);
  if (values.tab === "traces") take("messageId", /^[a-zA-Z0-9_.:-]{1,128}$/);
  if (page !== "usage" && !values.messageId) take("model", /^[a-zA-Z0-9_./-]{1,128}$/);
  return values;
}
export const siteRoutes: RouteRecordRaw[] = [
  {
    path: "/llm/invite",
    name: "invite",
    component: () => import("./login/Invitation.vue")
  },
  { path: "/chat", alias: "/chat/", redirect: pagePaths.chat },
  {
    path: "/llm",
    redirect: (to) => {
      const old = String(to.query.view);
      const page =
        Object.hasOwn(pagePaths, old) && old !== "login" ? (old as Page) : "models";
      return {
        path: pagePaths[page],
        query: fields(page, to.query)
      };
    }
  },
  ...Object.entries(pagePaths).map(([name, path]) => ({
    name,
    path,
    component: name === "login" ? Login : LlmWorkspace
  })),
  { path: "/:pathMatch(.*)*", redirect: pagePaths.models }
];
export const router = createRouter({
  history: createWebHistory(),
  strict: true,
  routes: siteRoutes
});
export function destination(value: unknown) {
  if (
    value == null &&
    llmIdentity.current.value &&
    (canUseConsole(llmIdentity.current.value, "runtime.view") ||
      canUseConsole(llmIdentity.current.value, "projects.observe"))
  )
    return resourceLink(
      canUseConsole(llmIdentity.current.value, "projects.manage") &&
        canUseConsole(llmIdentity.current.value, "chat.use")
        ? "services"
        : "overview"
    );
  if (typeof value !== "string" || !value.startsWith("/llm/")) return pagePaths.models;
  const target = router.resolve(value);
  return target.name && target.name !== "login"
    ? {
        path: target.path,
        query: fields(target.name as Page, target.query)
      }
    : pagePaths.models;
}
router.beforeEach((to) => {
  if (to.name === "invite") return;
  if (!llmIdentity.current.value && to.name !== "login")
    return {
      path: pagePaths.login,
      query: {
        redirect: router.resolve({
          path: to.path,
          query: fields(to.name as Page, to.query)
        }).fullPath
      },
      replace: true
    };
  if (llmIdentity.current.value && to.name === "login")
    return destination(to.query.redirect);
  if (canUseConsole(llmIdentity.current.value ?? null, "chat.customers.view")) {
    if (to.name !== "customers") return { path: pagePaths.customers, replace: true };
    if ("agentId" in to.query || "customerKind" in to.query) {
      const query = fields("customers", to.query);
      delete query.agentId;
      delete query.customerKind;
      return { path: pagePaths.customers, query, replace: true };
    }
  }
  if (to.name === "providers" && to.query.tab === "desktop")
    return { ...desktopLink(), replace: true };
});
