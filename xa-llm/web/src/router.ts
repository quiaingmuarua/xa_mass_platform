import { createRouter, createWebHistory, type RouteRecordRaw } from "vue-router";
import { pagePaths, type Page } from "./pages";
import { llmIdentity } from "./identity";
import Login from "./login/Login.vue";
const LlmWorkspace = () => import("./LlmWorkspace.vue");

export const siteRoutes: RouteRecordRaw[] = [
  { path: "/chat", alias: "/chat/", redirect: pagePaths.chat },
  {
    path: "/llm",
    redirect: (to) => {
      const old = String(to.query.view);
      const page =
        Object.hasOwn(pagePaths, old) && old !== "login" ? (old as Page) : "models";
      return {
        path: pagePaths[page],
        query: typeof to.query.model === "string" ? { model: to.query.model } : {}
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
  if (typeof value !== "string" || !value.startsWith("/llm/")) return pagePaths.models;
  const target = router.resolve(value);
  return target.name && target.name !== "login"
    ? {
        path: target.path,
        query:
          typeof target.query.model === "string" ? { model: target.query.model } : {}
      }
    : pagePaths.models;
}
router.beforeEach((to) => {
  if (!llmIdentity.current.value && to.name !== "login")
    return { path: pagePaths.login, query: { redirect: to.fullPath }, replace: true };
  if (llmIdentity.current.value && to.name === "login")
    return destination(to.query.redirect);
});
