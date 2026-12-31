<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import { useWorkspaceApi } from "../shared/api";
import { management, reasons, type Management } from "../shared/invitations";
import CopyValue from "../shared/CopyValue.vue";

const props = defineProps<{ base: string; direct: boolean }>();
const { request } = useWorkspaceApi();
const open = ref(false),
  busy = ref(false),
  edit = ref(false),
  error = ref("");
const value = shallowRef<Management>();
const link = computed(() => value.value?.invitation);
const group = ref(""),
  gift = ref("0"),
  budget = ref(""),
  max = ref("");
const choice = computed(() => value.value?.options.find((x) => x.id === group.value));
const url = computed(
  () => location.origin + "/llm/invite#" + (link.value?.token ?? "")
);
let life: AbortController | undefined;
function startEdit() {
  const prior = link.value;
  group.value =
    prior?.group ??
    (value.value?.options.length === 1 ? value.value.options[0].id : "");
  gift.value = prior?.giftPoints ?? "0";
  budget.value = prior?.budgetPoints ?? "";
  max.value = prior?.maxEnrollments?.toString() ?? "";
  edit.value = true;
}
async function load(action = "", body?: Record<string, unknown>) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  const local = new AbortController();
  life = local;
  try {
    const result = management.parse(
      await request(props.base, local.signal, "/invitations" + action, body)
    );
    if (local.signal.aborted) return;
    value.value = result;
    edit.value = false;
    if (!result.invitation) startEdit();
  } catch (e) {
    if (!local.signal.aborted)
      error.value = e instanceof Error ? e.message : "请刷新后核对";
  } finally {
    if (life === local) busy.value = false;
  }
}
function begin() {
  value.value = undefined;
  open.value = true;
  void load();
}
function save() {
  if (!choice.value) return;
  void load("", {
    revision: link.value?.revision ?? 0,
    group: choice.value.id,
    authorization: choice.value.authorization,
    giftPoints: props.direct ? "0" : gift.value,
    budgetPoints: props.direct ? null : budget.value || null,
    maxEnrollments: max.value ? Number(max.value) : null
  });
}
function rotate() {
  if (
    link.value &&
    window.confirm(
      "旧邀请链接将立即失效，已开户客户、累计人数与赠送金额保持不变。确认更换？"
    )
  )
    void load("/rotate", { revision: link.value.revision });
}
function close() {
  life?.abort();
  value.value = undefined;
  busy.value = false;
}
onBeforeUnmount(close);
</script>
<template>
  <button class="llm-button primary-action" @click="begin">
    {{ direct ? "直营邀请" : "邀请客户" }}
  </button>
  <ElDialog
    v-model="open"
    :title="direct ? '直营邀请' : '邀请客户'"
    width="min(500px,92vw)"
    :close-on-click-modal="false"
    @close="close"
  >
    <section class="invite" :aria-busy="busy">
      <p v-if="error" role="alert">
        {{ error }} <button class="llm-button" @click="load()">重新读取</button>
      </p>
      <p v-if="!value && busy">正在读取邀请…</p>
      <template v-if="value">
        <p v-if="!value.configured" role="alert">
          请联系管理员启用成员开户、消费授权并配置 GitHub 或 Google 登录。
        </p>
        <p v-if="!direct" class="funds">
          我的平台钱包 · 可用
          <strong>{{
            value.reconciling || value.availablePoints == null
              ? "暂待核对"
              : value.availablePoints + " 积分"
          }}</strong>
        </p>
        <template v-if="link">
          <div class="totals">
            <div>
              已开户<strong
                >{{ link.enrolled }} 人 / {{ link.maxEnrollments ?? "不限" }}</strong
              >
            </div>
            <div v-if="!direct">
              累计赠送<strong
                >{{ link.grantedPoints }} 积分 /
                {{
                  link.budgetPoints == null ? "不限" : link.budgetPoints + " 积分"
                }}</strong
              >
            </div>
          </div>
          <template v-if="!edit">
            <strong role="status">{{
              !value.configured ? "尚未启用" : (reasons[link.status] ?? "邀请中")
            }}</strong>
            <div v-if="value.configured && link.status === 'ready'" class="address">
              <code>{{ url }}</code
              ><CopyValue :value="url" label="邀请链接" caption />
            </div>
            <p>
              {{
                value.options.find((o) => o.id === link?.group)?.name || "方案待核对"
              }}
              <template v-if="!direct">
                · 每位新客户赠送 {{ link.giftPoints }} 积分</template
              >
            </p>
            <footer>
              <button
                class="llm-button"
                :disabled="busy || !value.configured"
                @click="startEdit"
              >
                编辑邀请
              </button>
              <button
                class="llm-button"
                :disabled="busy"
                @click="
                  load('/enabled', { revision: link.revision, enabled: !link.enabled })
                "
              >
                {{ link.enabled ? "暂停邀请" : "恢复邀请" }}
              </button>
              <button class="llm-button" :disabled="busy" @click="rotate">
                更换链接
              </button>
            </footer>
          </template>
        </template>
        <form v-if="edit && value.configured" @submit.prevent="save">
          <label
            >开放方案<select v-model="group" required>
              <option value="" disabled>选择用户组</option>
              <option v-for="o in value.options" :key="o.id" :value="o.id">
                {{ o.name }}
              </option>
            </select></label
          >
          <p v-if="!value.options.length">
            {{
              direct
                ? "请先配置含免费 Playground 模型或仅统计的体验组。"
                : "暂无可发放方案，请联系项目管理员授权。"
            }}
          </p>
          <p v-if="choice">
            {{ choice.models.slice(0, 3).join("、") }} · 共
            {{ choice.models.length }} 个模型<br />{{
              choice.playground ? "支持 Playground" : "仅客户端使用"
            }}
            · {{ choice.chargeCredits ? "按实际用量扣款" : "仅统计，不扣款" }}
          </p>
          <template v-if="!direct">
            <label
              >每位新客户赠送 (积分)<input
                v-model.trim="gift"
                inputmode="decimal"
                required
                pattern="(0|[1-9][0-9]{0,17})([.][0-9]{1,6})?"
            /></label>
            <label
              >累计赠送预算 (积分)<input
                v-model.trim="budget"
                inputmode="decimal"
                placeholder="不限"
                pattern="(0|[1-9][0-9]{0,17})([.][0-9]{1,6})?"
            /></label>
            <p>
              客户首次开通时从你的钱包划拨，可在其他已授权应用中使用。预算留空时可用完全部可用余额。
            </p>
          </template>
          <label
            >累计开户人数上限<input
              v-model.trim="max"
              inputmode="numeric"
              pattern="[1-9][0-9]{0,8}"
              placeholder="不限"
          /></label>
          <p>持有链接的人均可申请开通。编辑或更换链接不会清零累计。</p>
          <footer>
            <button v-if="link" type="button" class="llm-button" @click="edit = false">
              取消
            </button>
            <button
              type="submit"
              class="llm-button primary-action"
              :disabled="busy || !choice"
            >
              {{ link ? "保存邀请" : "创建并启用" }}
            </button>
          </footer>
        </form>
      </template>
    </section>
  </ElDialog>
</template>
<style scoped>
.invite,
form,
label {
  display: grid;
  gap: 14px;
  min-width: 0;
}
label {
  gap: 6px;
  font-weight: 550;
}
input,
select {
  border: 1px solid var(--el-border-color);
  padding: 9px 11px;
  border-radius: 7px;
  color: inherit;
  background: var(--el-bg-color);
  font: inherit;
  min-width: 0;
}
p {
  margin: 0;
  line-height: 1.65;
  color: var(--el-text-color-secondary);
}
[role="alert"] {
  color: var(--el-color-danger);
}
footer,
.address,
.totals {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
footer {
  justify-content: flex-end;
}
.address,
.totals,
.funds {
  padding: 12px;
  background: var(--el-fill-color-light);
  border-radius: 8px;
}
code {
  flex: 1;
  min-width: 12em;
  overflow-wrap: anywhere;
}
.totals div {
  flex: 1;
}
.totals strong {
  display: block;
  margin-top: 6px;
}
strong {
  color: var(--el-text-color-primary);
  font-variant-numeric: tabular-nums;
}
</style>
