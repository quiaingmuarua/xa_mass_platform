import { prepareBrowser } from "@/access-session";
import { createApp } from "vue";
import { createPinia } from "pinia";
import {
  ElAlert,
  ElBreadcrumb,
  ElBreadcrumbItem,
  ElButton,
  ElConfigProvider,
  ElDrawer,
  ElIcon,
  ElInput,
  ElOption,
  ElSelect,
  ElTable,
  ElTableColumn,
  ElTabPane,
  ElTabs,
  ElTag
} from "element-plus";
import App from "./App.vue";
import { router } from "./router";
import "element-plus/es/components/alert/style/css";
import "element-plus/es/components/breadcrumb/style/css";
import "element-plus/es/components/breadcrumb-item/style/css";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/config-provider/style/css";
import "element-plus/es/components/drawer/style/css";
import "element-plus/es/components/icon/style/css";
import "element-plus/es/components/input/style/css";
import "element-plus/es/components/message/style/css";
import "element-plus/es/components/option/style/css";
import "element-plus/es/components/select/style/css";
import "element-plus/es/components/table/style/css";
import "element-plus/es/components/table-column/style/css";
import "element-plus/es/components/tab-pane/style/css";
import "element-plus/es/components/tabs/style/css";
import "element-plus/es/components/tag/style/css";
import "element-plus/theme-chalk/dark/css-vars.css";
import "./styles/index.css";

const app = createApp(App);
const pinia = createPinia();

app.use(pinia);
[
  ElAlert,
  ElBreadcrumb,
  ElBreadcrumbItem,
  ElButton,
  ElConfigProvider,
  ElDrawer,
  ElIcon,
  ElInput,
  ElOption,
  ElSelect,
  ElTable,
  ElTableColumn,
  ElTabPane,
  ElTabs,
  ElTag
].forEach((component) => app.use(component));

function start() {
  app.use(router);
  app.mount("#app");
}
if (
  __LLM_DEMO__ &&
  import.meta.env.DEV &&
  import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock"
) {
  void import("@/console-identity").then(async ({ consoleIdentity }) => {
    const url = new URL(location.href);
    const preview = url.searchParams.get("preview");
    if (preview === "admin" || preview === "consumer") {
      const { developmentAccessKey } = await import("@/development-users");
      await consoleIdentity.login(
        developmentAccessKey(preview === "admin" ? "1000" : "1001")
      );
      url.searchParams.delete("preview");
      await router.replace(url.pathname + url.search);
    }
    start();
  });
} else void prepareBrowser().then(start);
