<script setup lang="ts">
import type { Login } from "@/access-session";
import LoginMethods from "@/LoginMethods.vue";
import { inject, ref, onMounted, onBeforeUnmount } from "vue";
import { useRoute, useRouter } from "vue-router";
import { demoLogins, resetDemo } from "@/demo-directory";
import Enroll from "./Enroll.vue";
import { demoApplication, type DemoApplication } from "./pending";
import { View, Hide, Moon, Sunny, Key, Right } from "@element-plus/icons-vue";
import { useThemeStore } from "@/stores/theme";
import { isAccessKey } from "@/access-session";
import { llmIdentity, loginError, storedKey } from "../identity";
import { destination } from "../router";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { useWorkspaceApi } from "../shared/api";
const previewMode = __LLM_DEMO__;
const root =
  (inject(runtimeViewerConfigKey, undefined)?.apiBaseUrl ?? "/api").replace(/\/$/, "") +
  "/v1/llm";
const { request } = useWorkspaceApi();
const available = ref(false);
const life = new AbortController();
onBeforeUnmount(() => life.abort());
onMounted(async () => {
  try {
    const result = await request(root, life.signal, "/enrollments/availability");
    available.value =
      !!result &&
      typeof result === "object" &&
      "enabled" in result &&
      result.enabled === true;
  } catch {
    available.value = false;
  }
});
const pending = previewMode ? demoApplication : undefined;
const registering = ref(!!pending?.value);
const route = useRoute(),
  router = useRouter(),
  theme = useThemeStore();
const raw = ref(""),
  visible = ref(false),
  busy = ref(false);
const error = ref(llmIdentity.restoreError ? loginError(llmIdentity.restoreError) : "");
llmIdentity.restoreError = undefined;
onMounted(() => (document.title = "登录 · XA LLM"));
async function login(key: Login = raw.value.trim()) {
  if (busy.value) return;
  if (typeof key === "string" && !isAccessKey(key)) {
    error.value = "请输入有效的 Access Key";
    return;
  }
  busy.value = true;
  error.value = "";
  try {
    const target = await llmIdentity.login(key);
    raw.value = "";
    if (target === "workspace") await router.replace(destination(route.query.redirect));
  } catch (e) {
    error.value = loginError(e);
  } finally {
    busy.value = false;
  }
}
async function demoLogin(id: (typeof demoLogins)[number]["id"]) {
  if (__LLM_DEMO__) {
    await login(demoLogins.find((item) => item.id === id)!.key);
  }
}
function handOff(value: DemoApplication) {
  demoApplication.value = value;
  void demoLogin("agent");
}
function back(key?: Login) {
  registering.value = false;
  demoApplication.value = undefined;
  if (key) void login(key);
}
</script>
<template>
  <main class="sign-in">
    <button type="button" class="theme" aria-label="切换主题" @click="theme.toggle">
      <Sunny v-if="theme.dark" /><Moon v-else />
    </button>
    <section>
      <div class="mark">
        <img src="/logo.svg" height="42" width="42" alt="" />XA LLM
      </div>
      <Enroll
        v-if="registering"
        :handoff="pending"
        :demo="previewMode"
        @demonstrate="handOff"
        @close="back()"
        @login="back"
      />
      <template v-else>
        <h1>登录模型工作台</h1>
        <LoginMethods />
        <p>
          {{
            previewMode
              ? "只使用模拟数据，请勿输入真实密钥。选择演示身份即可进入。"
              : "使用团队管理员提供的访问密钥。"
          }}
        </p>
        <form @submit.prevent="login()">
          <label for="key">Access Key</label>
          <div class="field">
            <Key /><input
              id="key"
              v-model="raw"
              :type="visible ? 'text' : 'password'"
              spellcheck="false"
              autocomplete="off"
              autocapitalize="off"
              placeholder="xak_…"
              required
            /><button
              type="button"
              :aria-label="visible ? '隐藏密钥' : '显示密钥'"
              @click="visible = !visible"
            >
              <Hide v-if="visible" /><View v-else />
            </button>
          </div>
          <p v-if="error" role="alert">
            {{ error }}
            <button v-if="storedKey()" type="button" @click="login(storedKey() ?? '')">
              重试
            </button>
          </p>
          <button class="submit" :disabled="busy">
            {{ busy ? "正在验证…" : "登录" }}<Right />
          </button>
        </form>
        <button
          v-if="available"
          class="register"
          type="button"
          @click="registering = true"
        >
          申请开通模型服务
        </button>
        <div v-if="previewMode" class="demo">
          <small>四个账号共享本标签页的模拟业务数据。</small>
          <div>
            <button
              v-for="{ id, label } in demoLogins"
              :key="id"
              :disabled="busy"
              @click="demoLogin(id)"
            >
              {{ label }}
            </button>
          </div>
          <button type="button" class="reset" @click="resetDemo">重置演示数据</button>
        </div>
      </template>
    </section>
  </main>
</template>
<style scoped>
.register {
  width: 100%;
  color: var(--rv-primary);
  margin-top: 18px;
}
.sign-in {
  min-height: 100dvh;
  display: grid;
  place-items: center;
  padding: 32px 16px;
  background:
    radial-gradient(ellipse at 50% -10%, var(--rv-primary-soft), transparent 70%),
    var(--rv-bg);
  color: var(--rv-text);
}
section {
  width: min(430px, 100%);
  padding: clamp(24px, 5vw, 40px);
  border: 1px solid var(--rv-border);
  border-radius: 18px;
  background: var(--rv-surface);
  box-shadow: var(--rv-shadow);
}
.mark,
.field,
button {
  display: flex;
  align-items: center;
  gap: 10px;
}
.mark {
  font-weight: 700;
  font-size: 23px;
  letter-spacing: -0.6px;
  margin-bottom: 30px;
}
h1 {
  font-size: 22px;
  margin: 0;
  font-weight: 600;
}
p,
small {
  color: var(--rv-text-secondary);
  line-height: 1.6;
  font-size: 14px;
  margin: 8px 0 0;
}
label {
  display: block;
  font-size: 14px;
  font-weight: 600;
  margin: 26px 0 9px;
}
.field {
  background: var(--rv-surface-raised);
  border: 1px solid var(--rv-border-strong);
  border-radius: 9px;
  height: 46px;
  padding: 0 12px;
  color: var(--rv-text-secondary);
}
.field:focus-within {
  border-color: var(--rv-primary);
  box-shadow: 0 0 0 3px var(--rv-primary-soft);
}
input {
  background: none;
  color: var(--rv-text);
  border: none;
  outline: none;
  min-width: 0;
  flex: 1;
  font: 15px monospace;
}
button {
  cursor: pointer;
  justify-content: center;
  color: inherit;
  background: none;
  border: none;
  padding: 0;
  font: inherit;
}
button:hover {
  color: var(--rv-primary);
}
button:disabled {
  opacity: 0.65;
}
svg {
  width: 18px;
  height: 18px;
}
.theme {
  position: absolute;
  top: 20px;
  right: 24px;
  padding: 10px;
  color: var(--rv-text-secondary);
}
.submit {
  width: 100%;
  margin-top: 22px;
  height: 44px;
  border-radius: 9px;
  background: var(--rv-primary);
  color: white;
  font-weight: 600;
  font-size: 15px;
}
.submit:hover {
  filter: brightness(0.96);
}
[role="alert"] {
  color: var(--el-color-danger);
}
[role="alert"] button {
  display: inline;
  color: var(--rv-primary);
}
.demo {
  border-top: 1px solid var(--rv-border);
  margin-top: 26px;
  padding-top: 18px;
}
.demo small {
  font-size: 12px;
}
.demo > div {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  margin-top: 10px;
}
.demo > div button {
  min-height: 40px;
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
  border-radius: 7px;
  font-size: 14px;
}
.demo > div button:hover {
  box-shadow: inset 0 0 0 1px var(--rv-primary);
}
.reset {
  margin: 14px auto 0;
  min-height: 32px;
  padding: 0 10px;
  font-size: 12px;
  color: var(--rv-text-secondary);
}
</style>
