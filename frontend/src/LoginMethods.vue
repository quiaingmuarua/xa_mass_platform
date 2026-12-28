<script setup lang="ts">
import { onMounted, ref, nextTick } from "vue";
import { z } from "zod";
import {
  activeProviders,
  available,
  bindingHeaders,
  continueBrowser,
  currentLogin,
  externalResult,
  finishLink,
  logoutBrowser,
  sessionAuthHeaders,
  startExternal,
  type Provider
} from "@/access-session";
const props = defineProps<{ userId?: string }>();
const link = z.strictObject({
  provider: z.enum(["github", "google"]),
  displayLabel: z.string(),
  linkedAt: z.number()
});
const schema = z.strictObject({
  hasAccessKey: z.boolean(),
  identities: z.array(link),
  pending: link.nullish()
});
const methods = ref<z.infer<typeof schema>>();
const dialog = ref<HTMLDialogElement>();
const busy = ref(false);
const notices: Record<string, string> = {
  unlinked:
    "该外部账号尚未关联 XA Mass。请先用原方式登录，在「登录方式」中绑定。没有账号时请联系管理员或代理商。",
  failed: "外部登录未完成，请检查账号状态或稍后重试。",
  invalid: "授权已失效，请重新开始。",
  cancelled: "已取消授权。",
  busy: "登录暂时繁忙，请稍后重试。"
};
const error = ref(notices[externalResult] ?? "");
const names = { github: "GitHub", google: "Google" };
const linked = (name: Provider) =>
  methods.value?.identities.find((item) => item.provider === name);
const providers = ["github", "google"] as const;
async function run(
  action: () => Promise<void>,
  failure = "操作未确认，请重新打开登录方式核对。"
) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    await action();
  } catch (e) {
    error.value =
      e instanceof Error && e.message === "conflict"
        ? "绑定存在冲突。请核对当前绑定，解除时需保留至少一种可用登录方式。"
        : failure;
  } finally {
    busy.value = false;
  }
}
async function request(name?: Provider, bind = false) {
  const owner = currentLogin();
  if (!owner) throw new Error();
  const response = await fetch(
    "/api/v1/me/identities" + (name ? "/" + name + (bind ? "/confirm" : "") : ""),
    {
      method: name ? (bind ? "POST" : "DELETE") : "GET",
      cache: "no-store",
      headers: { ...sessionAuthHeaders(), ...bindingHeaders() }
    }
  );
  if (!response.ok)
    throw new Error(response.status === 409 ? "conflict" : "unavailable");
  const result = schema.parse(await response.json());
  if (owner !== currentLogin()) return;
  methods.value = result;
  if (name) {
    finishLink();
    if (!bind && typeof owner !== "string" && owner.provider === name)
      location.reload();
  } else if (externalResult === "confirm" && !result.pending)
    error.value = "待绑定身份已失效，请从原账号重新发起绑定。";
}
async function open() {
  dialog.value?.showModal();
  methods.value = undefined;
  await run(() => request());
  if (notices[externalResult]) error.value = notices[externalResult]!;
}
function unlink(name: Provider) {
  if (
    window.confirm(
      "解除 " + names[name] + " 后，通过它建立的浏览器登录将失效。确定解除？"
    )
  )
    void run(() => request(name));
}
async function signOut() {
  if (
    !window.confirm(
      "退出此账号在所有浏览器中的登录？平台密钥和个人 API Key 将保持有效。"
    )
  )
    return;
  await run(async () => {
    if (await logoutBrowser(true)) location.reload();
    else dialog.value?.close();
  }, "未能确认已退出所有浏览器。请重新登录后再执行。");
}
onMounted(async () => {
  if (props.userId && (externalResult === "confirm" || notices[externalResult])) {
    await nextTick();
    void open();
  }
});
</script>
<template>
  <div
    v-if="!userId && (activeProviders === null || activeProviders.length || error)"
    class="login-choices"
  >
    <p v-if="activeProviders === null" role="alert">
      暂时无法读取外部登录方式，请刷新重试。
    </p>
    <button v-if="available" type="button" @click="continueBrowser">
      继续使用 {{ available.userId }}
    </button>
    <button
      v-for="name in activeProviders"
      :key="name"
      type="button"
      :disabled="busy"
      @click="run(() => startExternal(name, false))"
    >
      使用 {{ names[name] }} 登录
    </button>
    <p v-if="error" role="alert">{{ error }}</p>
  </div>
  <template v-else-if="userId && activeProviders?.length">
    <button type="button" class="methods-trigger" @click="open">登录方式</button>
    <Teleport to="body"
      ><dialog ref="dialog" class="login-methods" aria-label="登录方式">
        <header>
          <strong>登录方式</strong
          ><button type="button" @click="dialog?.close()">关闭</button>
        </header>
        <p>平台账号 · {{ userId }}</p>
        <p v-if="error" role="alert">{{ error }}</p>
        <p v-if="busy">正在核对登录方式…</p>
        <template v-if="methods">
          <section v-if="methods.pending">
            <p>
              将 {{ names[methods.pending.provider] }} 账号
              <b>{{ methods.pending.displayLabel }}</b> 绑定到 <b>{{ userId }}</b
              >？
            </p>
            <button
              type="button"
              :disabled="busy"
              @click="run(() => request(methods?.pending?.provider, true))"
            >
              确认绑定
            </button>
            <button
              type="button"
              @click="
                finishLink();
                dialog?.close();
              "
            >
              取消
            </button>
          </section>
          <div>
            <span>平台密钥</span>{{ methods.hasAccessKey ? "已签发" : "未签发" }}
          </div>
          <div v-for="name in providers" :key="name">
            <span
              >{{ names[name] }} · {{ linked(name)?.displayLabel ?? "未绑定" }}
              {{ activeProviders.includes(name) ? "" : "（未开放）" }}</span
            >
            <button
              v-if="linked(name)"
              type="button"
              :disabled="busy"
              @click="unlink(name)"
            >
              解除绑定
            </button>
            <button
              v-else-if="activeProviders.includes(name)"
              type="button"
              :disabled="busy"
              @click="run(() => startExternal(name, true))"
            >
              绑定 {{ names[name] }}
            </button>
          </div>
          <footer>
            <button type="button" :disabled="busy" @click="signOut">
              退出所有浏览器登录
            </button>
          </footer>
        </template>
      </dialog></Teleport
    >
  </template>
</template>
<style scoped>
.login-choices {
  display: grid;
  gap: 8px;
  margin: 14px 0;
}
.login-choices button,
.login-methods button,
.methods-trigger {
  font: inherit;
  font-size: 13px;
  border: 1px solid var(--el-border-color, #cbd5e1);
  color: inherit;
  background: transparent;
  border-radius: 7px;
  cursor: pointer;
  padding: 7px 12px;
  white-space: nowrap;
}
.login-choices button:hover,
.login-methods button:hover,
.methods-trigger:hover {
  border-color: #5274f6;
  color: #5274f6;
}
.login-methods {
  border: 0;
  border-radius: 16px;
  width: min(420px, 92vw);
  padding: 24px;
  margin: auto;
  color: var(--el-text-color-primary, #172340);
  background: var(--el-bg-color, #fff);
  font-size: 14px;
  overflow-wrap: anywhere;
}
.login-methods::backdrop {
  background: #101a344d;
}
.login-methods header,
.login-methods div {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.login-methods div,
.login-methods footer {
  border-top: 1px solid #9099aa40;
  padding: 14px 0;
}
.login-methods section {
  padding: 14px;
  border-radius: 8px;
  margin: 12px 0;
  background: #5274f615;
}
.login-methods section button:first-of-type {
  background: #395ada;
  color: white;
  margin-right: 8px;
}
.login-methods p {
  margin: 12px 0;
}
[role="alert"] {
  color: var(--el-color-danger, #b64436);
  line-height: 1.6;
}
</style>
