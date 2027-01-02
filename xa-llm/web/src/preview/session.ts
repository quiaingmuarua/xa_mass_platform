import { demoStoragePrefix } from "@/access-session";
import { activeSupplier, resetInProgress, demoDirectory } from "@/demo-directory";
import type { Demo } from "./data";

// Only the isolated demo entry loads this module. No login or chat contents in the saved business state.
const key = demoStoragePrefix + "business";
export function loadBusinessDemo(demo: Demo) {
  const raw = sessionStorage.getItem(key);
  if (raw) {
    const saved = JSON.parse(raw);
    if (demo.fixedGroups && saved.schema !== 2) {
      if (
        !window.confirm(
          "当前标签页的旧版 XA LLM 模拟数据不支持消费组。重置本页的模拟配置、Key 和账单后继续？不会修改正式环境。"
        )
      ) {
        document.body.textContent = "已保留旧版模拟数据。刷新页面后可重新选择。";
        throw new Error("demo_upgrade_cancelled");
      }
      sessionStorage.removeItem(key);
    } else demo.restore(saved);
  }
  const { users } = demoDirectory().snapshot();
  for (const user of users) {
    if (
      (user.allProjects || user.projectIds.includes("chat")) &&
      user.effectivePermissions?.includes("chat.use")
    )
      demo.groups.addMember(user.userId, user.displayName);
  }
  const provider = activeSupplier();
  const host = "supplier-chat";
  const data = demo.data.value;
  const previous = data.instances.find((i) => i.host === host && i.id === provider);
  data.instances = data.instances.filter((i) => i.host !== host);
  data.channels = data.channels.filter((c) => c.host !== host);
  const route = data.channels.find((c) => c.definitionId === "direct");
  if (provider && route) {
    data.channels.push({ ...route, host });
    data.instances.unshift({
      host,
      id: provider,
      channel: route.id,
      models: Object.keys(route.mapping),
      count: 2,
      workerPrefix: previous?.workerPrefix ?? crypto.randomUUID().slice(0, -5),
      credential: "模拟凭据",
      usage: "pay-as-you-go"
    });
  }
  window.addEventListener("pagehide", () => {
    if (!resetInProgress())
      sessionStorage.setItem(key, JSON.stringify(demo.snapshot()));
  });
}
