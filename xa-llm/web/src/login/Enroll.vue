<script setup lang="ts">
import type { DemoApplication } from "./pending";
import { inject, onBeforeUnmount, ref, shallowRef } from "vue";
import { z } from "zod";
import { runtimeViewerConfigKey } from "@/runtime-context";
import { withAccessKey, type TaskCaller } from "@/task-caller";
import { isAccessKey, available, type Login } from "@/access-session";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { resolveAccount } from "../identity";
import CopyValue from "../shared/CopyValue.vue";

const { request } = useWorkspaceApi();
const root =
  (inject(runtimeViewerConfigKey, undefined)?.apiBaseUrl ?? "/api").replace(/\/$/, "") +
  "/v1/llm";
const props = defineProps<{ demo: boolean; handoff?: DemoApplication }>();
const emit = defineEmits<{
  close: [];
  login: [Login];
  demonstrate: [DemoApplication];
}>();
const startSchema = z.strictObject({
  code: z.string(),
  secret: z.string(),
  expiresAt: z.number()
});
const stateSchema = z.object({
  state: z.enum(["pending", "approved", "activated"]),
  agentId: z.string().nullish(),
  offer: z
    .object({ name: z.string(), models: z.number(), revision: z.string() })
    .nullish()
});
const id = ref(""),
  name = ref(""),
  credential = ref(""),
  login = shallowRef<Login>(""),
  useBrowser = ref(!!available),
  existing = ref(false),
  show = ref(false),
  saved = ref(false);
const code = ref(""),
  expiry = ref(""),
  busy = ref(false),
  error = ref(""),
  unknown = ref(false);
const status = shallowRef<z.infer<typeof stateSchema>>();
let secret = "",
  actor: TaskCaller | undefined;
const life = new AbortController();
if (props.demo && props.handoff) {
  const state = props.handoff;
  code.value = state.code;
  id.value = state.userId;
  name.value = state.displayName;
  secret = state.secret;
  expiry.value = state.expiry;
}
function demonstrate() {
  if (props.demo && !existing.value)
    emit("demonstrate", {
      userId: id.value,
      displayName: name.value,
      code: code.value,
      secret,
      expiry: expiry.value
    });
}
function clear() {
  life.abort();
  secret = "";
  actor = undefined;
  credential.value = login.value = "";
}
window.addEventListener("pagehide", clear);
onBeforeUnmount(() => {
  window.removeEventListener("pagehide", clear);
  clear();
});
async function action(step: "request" | "status" | "claim") {
  if (busy.value || life.signal.aborted) return;
  busy.value = true;
  error.value = "";
  try {
    if (step === "request") {
      actor = undefined;
      if (existing.value) {
        const selected =
          useBrowser.value && available ? available : credential.value.trim();
        const { user, role } = await resolveAccount(selected);
        if (life.signal.aborted) return;
        actor = withAccessKey(
          { userId: user.userId, role: role.id, access: role },
          selected
        );
        id.value = user.userId;
        name.value = user.displayName;
      }
      const data = startSchema.parse(
        await request(
          root,
          life.signal,
          "/enrollments/request",
          { userId: id.value, displayName: name.value },
          actor
        )
      );
      if (life.signal.aborted) return;
      code.value = data.code;
      secret = data.secret;
      expiry.value = new Date(data.expiresAt).toLocaleTimeString();
    } else if (step === "status") {
      const data = stateSchema.parse(
        await request(
          root,
          life.signal,
          "/enrollments/status",
          { code: code.value, secret },
          actor
        )
      );
      if (life.signal.aborted) return;
      status.value = data;
      unknown.value = false;
      if (data.state === "activated" && actor)
        login.value = actor.browser ?? actor.accessKey!;
    } else {
      unknown.value = true;
      const result = z
        .object({
          userId: z.literal(id.value),
          accessKey: z.string().refine(isAccessKey).nullish()
        })
        .parse(
          await request(
            root,
            life.signal,
            "/enrollments/claim",
            { code: code.value, secret, revision: status.value?.offer?.revision },
            actor
          )
        );
      if (life.signal.aborted) return;
      login.value = actor?.browser ?? actor?.accessKey ?? result.accessKey ?? "";
      if (!login.value) throw new Error();
      unknown.value = false;
      secret = "";
    }
  } catch (e) {
    if (!life.signal.aborted)
      error.value =
        e instanceof WorkspaceApiError
          ? e.code === "18010"
            ? "暂时无法核对原有服务记录，请稍后再查。"
            : e.message
          : step === "request"
            ? "请核对账号信息和登录凭据。"
            : "未能确认申请状态，请重新查询。";
  } finally {
    busy.value = false;
  }
}
</script>
<template>
  <div class="enrollment">
    <h1>开通模型服务</h1>
    <template v-if="login">
      <p>
        {{ name }} 已加入 XA LLM。{{
          existing ? "继续使用原登录方式。" : "登录 Key 仅显示这一次，请妥善保存。"
        }}
      </p>
      <template v-if="!existing">
        <code>{{ show ? login : "xak_••••••••••••••••" }}</code>
        <div class="row">
          <button type="button" @click="show = !show">
            {{ show ? "隐藏登录 Key" : "显示登录 Key" }}
          </button>
          <CopyValue
            v-if="show && typeof login === 'string'"
            :value="login"
            label="登录 Key"
            caption
          />
        </div>
        <label><input v-model="saved" type="checkbox" />我已保存登录 Key</label>
      </template>
      <button
        class="primary"
        :disabled="!existing && !saved"
        @click="emit('login', login)"
      >
        登录工作台
      </button>
    </template>
    <template v-else-if="!code">
      <p>提交申请，把编号交给代理商。授权后请回到此窗口，亲自确认并领取登录凭据。</p>
      <form @submit.prevent="action('request')">
        <label><input v-model="existing" type="checkbox" />使用已有 XA Mass 账号</label>
        <label v-if="existing && available"
          ><input v-model="useBrowser" type="checkbox" />使用浏览器登录账号
          {{ available.userId }}</label
        >
        <label v-if="existing && !(available && useBrowser)"
          >平台登录 Key<input
            v-model.trim="credential"
            type="password"
            autocomplete="off"
            required
        /></label>
        <template v-else-if="!existing">
          <label
            >用户 ID<input
              v-model.trim="id"
              required
              pattern="[1-9a-z][0-9a-z]{3,8}"
              placeholder="4～9 位小写字母或数字"
          /></label>
          <label>显示名称<input v-model.trim="name" required maxlength="80" /></label>
        </template>
        <button class="primary" :disabled="busy">获取申请编号</button>
      </form>
    </template>
    <template v-else-if="status?.state === 'activated'">
      <p>账号已激活。若未保存登录 Key，请联系平台管理员重签。请勿重复开户。</p>
    </template>
    <template v-else>
      <p>{{ name }} · {{ id }}</p>
      <div class="row">
        <span>申请编号</span>
        <CopyValue :value="code" label="编号" caption />
      </div>
      <code class="number">{{ code }}</code>
      <p>有效至 {{ expiry }}。请勿刷新或关闭此窗口。代理商只需要编号。</p>
      <p v-if="status?.state === 'pending'" role="status">等待代理商确认</p>
      <template v-if="status?.offer && !unknown">
        <strong>请核对代理商和授权</strong>
        <p>
          代理商 {{ status.agentId }} · {{ status.offer.name }} ·
          {{ status.offer.models }} 个型号
        </p>
        <p>开通后代理商可查看你的消费记录，客户归属不能自行变更。</p>
        <button class="primary" :disabled="busy" @click="action('claim')">
          {{ existing ? "确认加入项目" : "确认并领取登录 Key" }}
        </button>
      </template>
      <template v-else>
        <p v-if="unknown">领取结果待确认。请先查询状态，不要再次提交。</p>
        <button class="primary" :disabled="busy" @click="action('status')">
          查询申请状态
        </button>
        <button v-if="demo && !existing" :disabled="busy" @click="demonstrate">
          演示 · 切换至代理商确认
        </button>
      </template>
    </template>
    <p v-if="error" role="alert">{{ error }}</p>
    <button v-if="!login" :disabled="busy" @click="emit('close')">返回登录</button>
  </div>
</template>
<style scoped>
.enrollment,
form,
label:not(:has(input[type="checkbox"])) {
  display: grid;
  gap: 14px;
}
h1,
p {
  margin: 0;
}
h1 {
  font-size: 22px;
}
p {
  font-size: 14px;
  line-height: 1.6;
  color: var(--rv-text-secondary);
}
code {
  user-select: all;
  overflow-wrap: anywhere;
  padding: 12px;
  background: var(--rv-bg);
  border-radius: 8px;
}
.number {
  font-size: 21px;
  letter-spacing: 1px;
}
input:not([type="checkbox"]) {
  height: 42px;
  border: 1px solid var(--rv-border);
  background: var(--rv-bg);
  color: inherit;
  border-radius: 7px;
  padding: 0 10px;
  min-width: 0;
}
.row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}
label:has(input[type="checkbox"]) {
  display: flex;
  gap: 8px;
  align-items: center;
  font-size: 14px;
}
input[type="checkbox"] {
  accent-color: var(--rv-primary);
  width: 16px;
  height: 16px;
}
button:not(.copy-value) {
  border: 0;
  background: transparent;
  font: inherit;
  min-height: 44px;
  padding: 10px;
  color: var(--rv-primary);
  border-radius: 8px;
  cursor: pointer;
}
button.primary {
  background: var(--rv-primary);
  color: white;
  font-weight: 600;
}
button:disabled {
  opacity: 0.55;
  cursor: default;
}
[role="alert"] {
  color: var(--el-color-danger);
}
</style>
