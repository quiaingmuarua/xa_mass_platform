import { demoKey } from "./preview/key";
import { apiTransportKey } from "./shared/api";
import { previewModeKey } from "./shared/context";
import { createApp } from "vue";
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
  let key = storedKey();
  if (__LLM_DEMO__) {
    const { previewKeys } = await import("./preview");
    const url = new URL(location.href);
    const mode = url.searchParams.get("preview");
    if (mode && Object.hasOwn(previewKeys, mode)) {
      key = previewKeys[mode as keyof typeof previewKeys];
      url.searchParams.delete("preview");
      history.replaceState(history.state, "", url);
    }
  }
  if (key) {
    try {
      await llmIdentity.login(key);
    } catch (e) {
      if (e instanceof TaskApiError && e.status === 401) llmIdentity.logout();
      llmIdentity.restoreError = e;
    }
  }
  const app = createApp(App);
  if (__LLM_DEMO__) {
    const data = (await import("./preview/data")).createDemo({
      strict: true,
      official: new URL(location.href).searchParams.get("quotaDemo") === "1"
    });
    const { previewKeys } = await import("./preview");
    const { createPreviewTransport } = await import("./preview/transport");
    if (key === previewKeys.empty) data.reset(true);
    if (key === previewKeys.fleet) data.reset("fleet");
    app.provide(demoKey, data);
    app.provide(apiTransportKey, createPreviewTransport(data));
    app.provide(previewModeKey, true);
  }
  app.use(createPinia()).use(router);
  await router.isReady();
  app.mount("#app");
}
window.addEventListener("pageshow", (e) => {
  if (e.persisted) location.reload();
});
void start();
