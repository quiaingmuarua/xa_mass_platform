import { prepareBrowser, restoreBrowser, type Login } from "@/access-session";
import { demoKey } from "./preview/key";
import { apiTransportKey } from "./shared/api";
import { consumptionGroupsKey, previewModeKey } from "./shared/context";
import { createApp, defineAsyncComponent } from "vue";
import { createPinia } from "pinia";
import "element-plus/es/components/drawer/style/css";
import "element-plus/es/components/message/style/css";
import "element-plus/theme-chalk/dark/css-vars.css";
import "@/styles/index.css";
import App from "./App.vue";
import { router } from "./router";
import { llmIdentity, storedKey } from "./identity";

import { TaskApiError } from "@/task-caller";

async function start() {
  const dev = import.meta.env.DEV;
  await prepareBrowser();
  let key: Login | undefined = storedKey() ?? restoreBrowser();
  if (__LLM_DEMO__) {
    const { previewKeys } = await import("./preview");
    const url = new URL(location.href);
    const mode = dev ? url.searchParams.get("preview") : null;
    if (mode && Object.hasOwn(previewKeys, mode)) {
      key = previewKeys[mode as keyof typeof previewKeys];
      url.searchParams.delete("preview");
      history.replaceState(history.state, "", url);
    }
  }
  if (key && location.pathname !== "/llm/invite") {
    try {
      if ((await llmIdentity.login(key)) === "console") return;
    } catch (e) {
      if (e instanceof TaskApiError && e.status === 401) llmIdentity.logout();
      llmIdentity.restoreError = e;
    }
  }
  const app = createApp(App);
  if (__LLM_DEMO__) {
    const quotaDemo =
      dev && new URL(location.href).searchParams.get("quotaDemo") === "1";
    const data = (await import("./preview/data")).createDemo({
      strict: true,
      fixedGroups: true,
      official: quotaDemo
    });
    const { previewKeys } = await import("./preview");
    const { loadBusinessDemo } = await import("./preview/session");
    const { createPreviewTransport, groupActions } = await import(
      "./preview/transport"
    );
    if (key === previewKeys.empty) data.reset(true);
    if (key === previewKeys.fleet) data.reset("fleet");
    if (key !== previewKeys.empty && key !== previewKeys.fleet && !quotaDemo)
      loadBusinessDemo(data);
    app.provide(demoKey, data);
    app.provide(apiTransportKey, createPreviewTransport(data));
    app.provide(previewModeKey, true);
    app.provide(consumptionGroupsKey, {
      ...groupActions,
      video: defineAsyncComponent(() => import("./chat/VideoPlayground.vue")),
      editor: defineAsyncComponent(() => import("./consumption/ConsumptionGroups.vue")),
      overview: defineAsyncComponent(() => import("./usage/AccountOverview.vue"))
    });
  }
  app.use(createPinia()).use(router);
  await router.isReady();
  app.mount("#app");
}
window.addEventListener("pageshow", (e) => {
  if (e.persisted) location.reload();
});
void start();
