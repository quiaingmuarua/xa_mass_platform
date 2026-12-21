<script setup lang="ts">
import { ref, inject, onMounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import type { previewKeys } from "../preview";
import { demoKey } from "../preview/key";
import { View, Hide, Moon, Sunny, Key, Right } from "@element-plus/icons-vue";
import { useThemeStore } from "@/stores/theme";
import { isAccessKey } from "@/access-session";
import { llmIdentity, loginError, storedKey } from "../identity";
const previewMode = __LLM_DEMO__;

import { destination } from "../router";
const scenario = inject(demoKey, null);
const route = useRoute(),
  router = useRouter(),
  theme = useThemeStore();
const raw = ref(""),
  visible = ref(false),
  busy = ref(false);
const error = ref(llmIdentity.restoreError ? loginError(llmIdentity.restoreError) : "");
llmIdentity.restoreError = undefined;
onMounted(() => (document.title = "登录 · XA LLM"));
async function login(key = raw.value.trim(), scenarioId?: keyof typeof previewKeys) {
  if (busy.value) return;
  if (!isAccessKey(key)) {
    error.value = "请输入有效的 Access Key";
    return;
  }
  busy.value = true;
  error.value = "";
  try {
    await llmIdentity.login(key);
    raw.value = "";
    await router.replace(
      scenarioId === "fleet" && !route.query.redirect
        ? { path: "/llm/providers", query: { tab: "hosts" } }
        : scenarioId === "guide" && !route.query.redirect
          ? { path: "/llm/guide", query: { client: "pi" } }
          : destination(route.query.redirect)
    );
  } catch (e) {
    error.value = loginError(e);
  } finally {
    busy.value = false;
  }
}
async function demoLogin(id: keyof typeof previewKeys) {
  if (__LLM_DEMO__) {
    if (id === "empty") scenario?.reset(true);
    if (id === "fleet") scenario?.reset("fleet");
    if (id === "consumer") scenario?.resetConsumer();
    if (id === "guide") scenario?.resetConsumer("guide");
    await login((await import("../preview")).previewKeys[id], id);
  }
}
const demo = [
  ["admin", "平台管理员"],
  ["viewer", "资源观察员"],
  ["llm-admin", "应用管理员"],
  ["member", "普通成员"],
  ["empty", "空受管 Host"],
  ["fleet", "30 台远程 Host"],
  ["consumer", "新消费者"],
  ["guide", "多渠道接入"]
] as const;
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
      <h1>登录模型工作台</h1>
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
      <div v-if="previewMode" class="demo">
        <small>演示数据 · 空 Host 重置演示配置，新消费者重置个人 Key</small>
        <div>
          <button
            v-for="[id, label] in demo"
            :key="id"
            :disabled="busy"
            @click="demoLogin(id)"
          >
            {{ label }}
          </button>
        </div>
      </div>
    </section>
  </main>
</template>
<style scoped>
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
button,
.demo div {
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
.demo div {
  justify-content: space-between;
  gap: 6px;
  margin-top: 10px;
}
.demo button {
  font-size: 13px;
  flex: 1;
  height: 34px;
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
  border-radius: 7px;
}
.demo > div {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}
.demo button {
  min-height: 36px;
}
</style>
