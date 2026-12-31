<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { withAccessKey, type TaskCaller } from "@/task-caller";
import {
  activeProviders,
  available,
  externalResult,
  invitedSession,
  restoreBrowser,
  startExternal,
  takeInvitation,
  type Login,
  type Provider
} from "@/access-session";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { pagePaths } from "../pages";
import { llmIdentity, resolveAccount, storedKey } from "../identity";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import {
  review,
  activated,
  receipt,
  reasons,
  type Review,
  type Receipt
} from "../shared/invitations";

const token = takeInvitation();
const root =
  (inject(runtimeViewerConfigKey, undefined)?.apiBaseUrl ?? "/api").replace(/\/$/, "") +
  "/v1/llm";
const { request } = useWorkspaceApi();
const life = new AbortController();
const page = shallowRef<Review>();
const plan = computed(() => page.value?.invitation);
const done = shallowRef<Receipt>();
const error = ref(""),
  name = ref(""),
  key = ref(""),
  busy = ref(false),
  uncertain = ref(false),
  signedIn = ref(false);
const requestId = crypto.randomUUID();
let login: Login | undefined;
let actor: TaskCaller | undefined;

function post(action: string, data: Record<string, unknown>) {
  return request(root, life.signal, "/invitations/" + action, data, actor);
}
async function run(fn: () => Promise<void>) {
  if (busy.value || life.signal.aborted) return;
  busy.value = true;
  error.value = "";
  try {
    await fn();
  } catch (e) {
    error.value =
      e instanceof WorkspaceApiError
        ? e.message
        : "暂时无法完成操作，请检查登录方式后重试。";
  } finally {
    busy.value = false;
  }
}
async function identify(value: Login) {
  const { user, role } = await resolveAccount(value);
  if (life.signal.aborted) return;
  actor = withAccessKey({ userId: user.userId, role: role.id, access: role }, value);
  login = value;
  key.value = "";
}
async function load() {
  page.value = undefined;
  if (!token) {
    error.value = "请从邀请人分享的完整链接打开此页面。";
    return;
  }
  page.value = review.parse(await post("preview", { token }));
  name.value = page.value.displayName?.slice(0, 80) ?? "";
}
async function use(value: Login) {
  await identify(value);
  await load();
}
function provider(id: Provider) {
  if (token) void run(() => startExternal(id, false, token));
}
async function accept() {
  const current = page.value;
  if (!current?.userId || !token || uncertain.value || done.value) return;
  let result;
  try {
    result = activated.parse(
      await post("activate", {
        token,
        revision: current.invitation.revision,
        requestId,
        userId: current.userId,
        displayName: name.value
      })
    );
  } catch (e) {
    if (e instanceof WorkspaceApiError && e.status && e.status < 500) {
      if (e.code === "invitation_changed") await load();
      throw e;
    }
    uncertain.value = true;
    return;
  }
  done.value = result.receipt;
  if (result.signedIn && !login) login = await invitedSession(current.userId);
  signedIn.value = !!login;
}
async function check() {
  if (!login) {
    const session = await invitedSession(page.value!.userId!);
    await identify(session);
  }
  done.value = receipt.parse(await post("status", { requestId }));
  uncertain.value = false;
  signedIn.value = true;
}
async function enter(welcome: boolean) {
  if (!login || !done.value) return;
  const { user } = await resolveAccount(login);
  if (user.userId !== done.value.userId) throw new Error();
  await llmIdentity.login(login);
  if (!life.signal.aborted)
    location.replace(welcome ? `${pagePaths.keys}?welcome=1` : pagePaths.models);
}
function clear() {
  life.abort();
  actor = undefined;
  login = undefined;
  key.value = "";
}
onBeforeUnmount(clear);
window.addEventListener("pagehide", clear, { once: true });
onMounted(() => {
  document.title = "开通模型服务 · XA LLM";
  void run(async () => {
    const existing =
      externalResult === "invited" ? undefined : (storedKey() ?? restoreBrowser());
    if (existing) await identify(existing);
    await load();
  });
});
</script>
<template>
  <main class="invited">
    <section>
      <div class="brand"><span>XA</span> XA LLM</div>
      <h1>{{ done ? "开通成功" : uncertain ? "核对开户结果" : "开通模型服务" }}</h1>
      <template v-if="done">
        <p>
          已加入 {{ plan?.group }}。<template v-if="done.giftPoints !== '0'"
            >已获得
            <strong>{{ done.giftPoints }} 积分</strong>
            Credits，存入你的平台钱包。</template
          >
        </p>
        <template v-if="signedIn">
          <p>
            {{
              plan?.playground
                ? "创建一把个人 Key，即可进入 Playground 试用模型。"
                : "创建个人 Key 后，请按照接入指引配置编程客户端。"
            }}
          </p>
          <button class="primary" :disabled="busy" @click="run(() => enter(true))">
            创建第一把个人 Key
          </button>
          <button :disabled="busy" @click="run(() => enter(false))">
            稍后创建，进入工作台
          </button>
        </template>
        <template v-else
          ><p>开户已完成，请使用刚才的登录方式进入工作台。</p>
          <a href="/llm/login">重新登录</a></template
        >
      </template>
      <template v-else-if="uncertain">
        <p>
          开户结果尚未确认。请先核对原请求，或重新登录查看已开通的服务。不要重复提交。
        </p>
        <button class="primary" :disabled="busy" @click="run(check)">
          核对开户结果
        </button>
      </template>
      <template v-else-if="plan">
        <p>
          {{ plan.direct ? "官方直营" : plan.sponsor + " 邀请你加入" }} ·
          {{ plan.group }}
        </p>
        <div class="terms">
          <strong>{{ plan.models.length }} 个可用模型</strong>
          <p>
            {{ plan.models.slice(0, 5).join(" · ")
            }}{{ plan.models.length > 5 ? " 等" : "" }}
          </p>
          <small
            >{{ plan.playground ? "支持 Playground" : "仅支持客户端接入" }} ·
            {{ plan.chargeCredits ? "按实际使用扣款" : "仅统计，不扣款" }}</small
          >
          <div v-if="plan.giftPoints !== '0'" class="gift">
            首次开通赠送 {{ plan.giftPoints }} 积分
          </div>
          <small v-else-if="plan.chargeCredits">付费模型需要钱包有可用余额。</small>
        </div>
        <p v-if="plan.status !== 'ready'" role="alert">
          {{ reasons[plan.status] ?? "邀请暂不可用" }}
        </p>
        <template v-else-if="page?.userId">
          <p v-if="page.existing">
            当前账号 · {{ page.displayName }}（{{ page.userId }}）
          </p>
          <label v-else
            >显示名称<input v-model.trim="name" maxlength="80" autocomplete="nickname"
          /></label>
          <p v-if="!plan.direct">
            开通后，你将归属 {{ plan.sponsor }}。邀请方可以查看你在 XA LLM 的消费记录。
          </p>
          <button :disabled="busy || !name" class="primary" @click="run(accept)">
            确认开通
          </button>
        </template>
        <template v-else>
          <p v-if="!activeProviders?.length">外部登录暂不可用，请联系邀请人。</p>
          <button
            v-for="id in activeProviders"
            :key="id"
            :disabled="busy"
            @click="provider(id)"
          >
            使用 {{ id === "github" ? "GitHub" : "Google" }} 继续
          </button>
          <button v-if="available" :disabled="busy" @click="run(() => use(available!))">
            使用当前账号 {{ available.userId }}
          </button>
          <details>
            <summary>已有平台访问密钥？登录后加入</summary>
            <form @submit.prevent="run(() => use(key.trim()))">
              <input
                v-model="key"
                type="password"
                autocomplete="off"
                placeholder="平台访问密钥 xak_"
                required
              /><button :disabled="busy">核对账号</button>
            </form>
          </details>
        </template>
      </template>
      <p v-else-if="busy" role="status">正在核对邀请…</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <a v-if="!done" href="/llm/">已有模型服务？进入工作台</a>
    </section>
  </main>
</template>
<style scoped>
.invited {
  display: grid;
  place-items: center;
  min-height: 100dvh;
  background: var(--el-bg-color-page);
  padding: 24px;
  color: var(--el-text-color-primary);
}
section {
  box-sizing: border-box;
  width: min(430px, 100%);
  padding: clamp(20px, 4vw, 36px);
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
  border-radius: 18px;
  box-shadow: 0 16px 52px #2734810a;
  display: grid;
  gap: 16px;
  line-height: 1.6;
  overflow-wrap: anywhere;
  min-width: 0;
}
.brand {
  font-weight: 700;
  display: flex;
  align-items: center;
  gap: 10px;
}
.brand span {
  background: #425de6;
  color: white;
  font-size: 13px;
  border-radius: 10px;
  padding: 6px 8px;
}
h1,
p {
  margin: 0;
}
h1 {
  font-weight: 650;
  font-size: 24px;
}
p,
small,
summary {
  font-size: 14px;
  color: var(--el-text-color-regular);
}
.terms {
  background: var(--el-fill-color-light);
  padding: 16px;
  border-radius: 12px;
  display: grid;
  gap: 6px;
}
button,
input {
  border: 1px solid var(--el-border-color);
  border-radius: 9px;
  min-height: 43px;
  background: var(--el-bg-color);
  color: inherit;
  font-weight: 550;
  box-sizing: border-box;
  width: 100%;
  padding: 8px 14px;
}
button,
summary {
  cursor: pointer;
}
input,
form button {
  margin-top: 8px;
}
button:hover {
  border-color: var(--el-color-primary);
}
button:disabled {
  opacity: 0.6;
  cursor: default;
}
button.primary {
  background: #405ce2;
  color: white;
  border-color: transparent;
}
.gift {
  color: var(--el-color-primary);
  font-weight: 600;
  border-top: 1px solid var(--el-border-color);
  padding-top: 10px;
  margin-top: 6px;
}
[role="alert"] {
  color: var(--el-color-danger);
}
a {
  font-size: 14px;
  text-align: center;
  color: var(--el-color-primary);
}
</style>
