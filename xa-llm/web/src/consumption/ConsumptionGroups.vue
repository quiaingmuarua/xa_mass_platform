<script setup lang="ts">
import { ref, shallowRef, computed, onMounted, onBeforeUnmount } from "vue";
import { ElDrawer } from "element-plus";
import { Plus, Refresh } from "@element-plus/icons-vue";

import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { useJourney } from "../shared/journey";
import { captions, multiplierSchema, trim, priceSchema } from "../shared/pricing";
import { modelIds } from "../shared/protocols";
import { llmIdentity } from "../identity";

import { parseDirectory } from "./policy";
import {
  fixedGrants,
  groupProblem,
  makerRoutes,
  targetRoutes,
  type FixedGroup,
  type GroupEdit,
  type GroupReview,
  type GroupDirectory,
  type GroupSettings,
  type GroupStart
} from "./groups";
import GroupRules from "./GroupRules.vue";
import "../shared/consumer-panel.css";

const props = defineProps<{ base: string; start?: GroupStart; members: boolean }>();
const emit = defineEmits<{
  saved: [member?: string, start?: GroupStart];
  consumed: [];
}>();
const { request } = useWorkspaceApi(),
  journey = useJourney();
const me = llmIdentity.requireCurrent().userId;
const path = "/consumption/groups",
  controller = new AbortController();
const policy = shallowRef<GroupDirectory>(),
  directory = shallowRef<ReturnType<typeof parseDirectory>>();
const busy = ref(false),
  error = ref(""),
  notice = ref(""),
  query = ref("");
const state = ref<GroupEdit>(),
  review = ref<GroupReview>(),
  open = ref(false);
const handoff = props.start;
const groups = computed(() => policy.value?.groups ?? []),
  accounts = computed(() => policy.value?.users ?? []);
const search = computed(() => query.value.trim().toLowerCase());
const group = (id: string) => groups.value.find((g) => g.groupIdentity === id);
const user = (id: string) => accounts.value.find((u) => u.id === id);
const membersOf = (g: FixedGroup) =>
  accounts.value.filter((u) => u.groups.includes(g.groupIdentity));
const countKeys = (g: FixedGroup) =>
  accounts.value.reduce((n, u) => n + (u.keys[g.groupIdentity] ?? 0), 0);
const ids = (g: FixedGroup) =>
  Object.values(fixedGrants(g.routes, g.multiplier, directory.value!)).flatMap(
    (c) => c.models
  );
const matches = (...values: string[]) =>
  values.join(" ").toLowerCase().includes(search.value);
const source = async (suffix: string, body?: Record<string, unknown>) => {
  const value = await request(props.base, controller.signal, suffix, body);
  controller.signal.throwIfAborted();
  return value;
};
async function run(fn: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  notice.value = "";
  try {
    await fn();
  } catch (e) {
    error.value =
      e instanceof WorkspaceApiError ? e.message : "操作未确认，请刷新核对。";
    review.value = undefined;
  } finally {
    busy.value = false;
  }
}
async function load() {
  const [list, definitions] = await Promise.all([
    source(path),
    source("/supply/definitions")
  ]);
  const d = parseDirectory(definitions),
    current = list as GroupDirectory;
  if (d.revision !== current.definitionRevision)
    throw new WorkspaceApiError("revision_conflict");
  policy.value = current;
  directory.value = d;
}
function begin(change: GroupEdit) {
  state.value = change;
  review.value = undefined;
  open.value = true;
  error.value = "";
  notice.value = "";
}
function settings(g?: FixedGroup, copy = false): GroupSettings {
  return {
    id: g && !copy ? g.id : "g-" + crypto.randomUUID().slice(0, 12),
    revision: g && !copy ? g.revision : 0,
    name: (g?.name ?? "") + (copy ? " 副本" : ""),
    description: g?.description ?? "",
    chargeCredits: g?.chargeCredits ?? true,
    enabled: g?.enabled ?? true,
    userConcurrency: g?.userConcurrency ?? 4,
    multiplier: g?.multiplier ?? "1",
    routes: JSON.parse(JSON.stringify(g?.routes ?? {}))
  };
}
function edit(g?: FixedGroup, copy = false) {
  begin({ action: "save", draft: settings(g, copy) });
}
function member(id: string, add?: string) {
  const current = user(id);
  if (!current) return;
  begin({
    action: "member",
    user: id,
    groups: [...new Set([...current.groups, ...(add ? [add] : [])])]
  });
}
function team(g: FixedGroup) {
  begin({
    action: "members",
    identity: g.groupIdentity,
    users: membersOf(g).map((u) => u.id)
  });
}
function price(channel?: string, model?: string) {
  const [first] = Object.keys(policy.value!.prices);
  if (!first) return;
  const chosen = channel ?? first.split("/")[0];
  const id = model ?? priceModels(chosen)[0];
  const rates = policy.value!.prices[chosen + "/" + id]?.rates;
  begin({
    action: "price",
    channel: chosen,
    model: id,
    rates: {
      input: rates?.input ?? "",
      output: rates?.output ?? "",
      cacheRead: rates?.cacheRead ?? "",
      cacheWrite: rates?.cacheWrite ?? ""
    }
  });
}
function priceModels(channel: string) {
  return modelIds(directory.value!.apiProviders[channel]).filter(
    (id) => directory.value!.actualModels[id]?.kind !== "video"
  );
}
const title = computed(() => {
  const v = state.value;
  if (!v) return "";
  if (v.action === "price") return "渠道型号基价";
  if (v.action === "member") return "授权给 " + user(v.user)?.name;
  if (v.action === "members") return group(v.identity)?.name + " · 管理成员";
  if (v.action === "delete") return "删除消费组";
  return v.draft.revision ? "编辑消费组" : "创建消费组";
});
function preview() {
  const change = state.value!;
  if (change.action === "save") {
    const d = change.draft;
    const dir = directory.value!;
    const settings = (g: GroupSettings) => ({
      ...g,
      channels: fixedGrants(g.routes, g.multiplier, dir),
      defaults: {},
      recommended: false
    });
    const problem = groupProblem(
      settings(d),
      groups.value.map(settings),
      makerRoutes(dir)
    );
    error.value = !multiplierSchema.safeParse(d.multiplier).success
      ? "消费倍率需为 0 至 100，最多四位小数。"
      : !Number.isInteger(d.userConcurrency) ||
          d.userConcurrency < 1 ||
          d.userConcurrency > 1024
        ? "每用户并发需为 1 至 1024 的整数。"
        : problem;
    if (error.value) return;
  }
  if (
    change.action === "price" &&
    !priceSchema.safeParse({ revision: 0, rates: change.rates }).success
  ) {
    error.value = "请填写四项非负价格，最多六位小数。";
    return;
  }
  void run(async () => {
    review.value = (await source(path + "/review", command(change))) as GroupReview;
  });
}
function command(change: GroupEdit) {
  return {
    change,
    revision: policy.value!.revision,
    definitionRevision: policy.value!.definitionRevision
  };
}
function commit() {
  const v = state.value!;
  const confirmation = review.value!.confirmation;
  void run(async () => {
    await source(path, { ...command(v), confirmation });
    open.value = false;
    const self =
      (v.action === "member" && v.user === me) ||
      (v.action === "members" && v.users.includes(me));
    emit("saved", self ? me : undefined, v.action === "member" ? handoff : undefined);
    await load();
    notice.value = "已保存，后续请求使用最新授权和价格。";
    if (v.action === "save" && handoff?.user && handoff.create) {
      const created = groups.value.find((g) => g.id === v.draft.id)!;
      journey.openGroups?.({ ...handoff, group: created.id, create: false });
    }
  });
}
function openHandoff() {
  emit("consumed");
  if (!handoff) return;
  const g = groups.value.find((g) => g.id === handoff.group);
  if (handoff.create || handoff.extend) {
    const draft = settings(g),
      d = directory.value!;
    const targets = handoff.service ? [handoff.service] : targetRoutes(d, handoff.goal);
    if (targets.length === 1) {
      const { channel, models } = targets[0];
      for (const id of models) {
        const maker = d.actualModels[id]?.modelProvider;
        if (!maker || (draft.routes[maker] && draft.routes[maker].channel !== channel))
          continue;
        const route = (draft.routes[maker] ??= {
          channel,
          models: [],
          scope: "selected",
          videoEnabled: false
        });
        if (route.scope === "selected" && !route.models.includes(id))
          route.models.push(id);
      }
    }
    begin({ action: "save", draft });
  } else if (handoff.user) member(handoff.user, g?.groupIdentity);
  else if (g) team(g);
}
onMounted(() =>
  run(async () => {
    await load();
    openHandoff();
  })
);
onBeforeUnmount(() => controller.abort());
</script>
<template>
  <section class="consumer administration">
    <header>
      <div>
        <h2>{{ props.members ? "成员授权" : "消费组" }}</h2>
        <p>
          {{
            props.members
              ? "一个成员可以加入多个消费组，每把 Key 只使用所属组的权益。"
              : "每个厂商固定一个渠道，统一设置组内价格和并发。"
          }}
        </p>
      </div>
      <button :disabled="busy" aria-label="刷新" @click="run(load)"><Refresh /></button>
      <template v-if="policy">
        <button v-if="!props.members" :disabled="busy" @click="price()">
          渠道基价
        </button>
        <button v-if="!props.members" class="primary" :disabled="busy" @click="edit()">
          <Plus />创建消费组
        </button>
        <button
          v-else-if="user(me)"
          class="primary"
          :disabled="busy"
          @click="member(me)"
        >
          管理本人授权
        </button>
      </template>
    </header>
    <p v-if="error && !open" role="alert" class="llm-warning">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <input
      v-if="props.members || groups.length > 6"
      v-model="query"
      type="search"
      :placeholder="props.members ? '搜索成员姓名或账号' : '搜索消费组或厂商'"
    />
    <template v-if="policy && directory">
      <div v-if="props.members" class="people">
        <div
          v-for="u in accounts.filter((v) => matches(v.name, v.id))"
          :key="u.id"
          class="person"
        >
          <div>
            <strong>{{ u.name }} {{ u.id === me ? "· 本人" : "" }}</strong
            ><small>{{ u.id }}{{ u.eligible ? "" : " · 暂无消费资格" }}</small>
          </div>
          <div class="tags">
            <span v-for="id in u.groups" :key="id"
              >{{ group(id)?.name }} {{ group(id)?.enabled ? "" : "· 停用" }}</span
            ><small v-if="!u.groups.length">尚未授权</small>
          </div>
          <button :disabled="busy" @click="member(u.id)">编辑授权</button>
        </div>
      </div>
      <div v-else class="group-grid">
        <article
          v-for="g in groups.filter((item) =>
            matches(item.name, ...Object.keys(item.routes))
          )"
          :key="g.groupIdentity"
        >
          <header>
            <div>
              <h3>{{ g.name }}</h3>
              <small>{{
                g.description ||
                Object.keys(g.routes).length + " 个厂商 · " + ids(g).length + " 个型号"
              }}</small>
            </div>
            <span :class="{ enabled: g.enabled }">{{
              g.enabled ? "已启用" : "已停用"
            }}</span>
          </header>
          <div class="figures">
            <div>
              <small>消费倍率</small><b>{{ trim(g.multiplier) }} ×</b>
            </div>
            <div>
              <small>计费方式</small
              ><b>{{ g.chargeCredits ? "钱包扣款" : "仅统计" }}</b>
            </div>
            <div>
              <small>每用户并发</small><b>{{ g.userConcurrency }}</b>
            </div>
            <div>
              <small>成员 / Key</small
              ><b>{{ membersOf(g).length }} / {{ countKeys(g) }}</b>
            </div>
          </div>
          <div class="tags">
            <span v-for="(r, maker) in g.routes" :key="maker"
              >{{ maker }} ·
              {{ directory.apiProviders[r.channel]?.displayName || r.channel }}</span
            >
          </div>
          <footer>
            <button @click="team(g)">管理成员</button
            ><button @click="edit(g)">编辑</button
            ><button @click="edit(g, true)">复制</button>
            <button
              @click="
                begin({
                  action: 'save',
                  draft: { ...settings(g), enabled: !g.enabled }
                });
                preview();
              "
            >
              {{ g.enabled ? "停用" : "启用" }}
            </button>
            <button
              class="danger"
              :title="
                membersOf(g).length || countKeys(g)
                  ? '需先移出所有成员并撤销所有绑定的 Key'
                  : ''
              "
              :disabled="!!membersOf(g).length || !!countKeys(g)"
              @click="
                begin({ action: 'delete', identity: g.groupIdentity });
                preview();
              "
            >
              删除
            </button>
          </footer>
        </article>
      </div>
    </template>
    <ElDrawer
      v-model="open"
      :title="review ? '核对变更' : title"
      size="min(660px,100%)"
      :close-on-click-modal="false"
      :show-close="!busy"
      :close-on-press-escape="!busy"
    >
      <div v-if="state && directory && policy" class="consumer administration">
        <section v-if="review" class="review">
          <h3>{{ review.title }}</h3>
          <p>涉及 {{ review.users }} 名成员 · {{ review.keys }} 把 Key</p>
          <p v-if="review.added.length">
            新增 {{ review.added.length }} · {{ review.added.join("、") }}
          </p>
          <p v-if="review.removed.length">
            移除 {{ review.removed.length }} · {{ review.removed.join("、") }}
          </p>
          <p v-for="s in review.switches" :key="s.maker">
            {{ s.maker }} · {{ s.from }} → {{ s.to }}
          </p>
          <p v-if="review.switches.length">
            {{ review.confirmations }}
            人需要确认新去向。确认前该厂商在组内暂停使用，其他厂商不受影响。
          </p>
          <p v-if="review.prices.length">核对价格 · {{ review.prices.join("、") }}</p>
          <p v-if="state.action === 'save'">
            {{ state.draft.enabled ? "启用" : "停用" }} · {{ state.draft.multiplier }} ×
            · {{ state.draft.chargeCredits ? "钱包扣款" : "仅统计" }} · 每用户并发
            {{ state.draft.userConcurrency }}
          </p>
          <p v-if="state.action === 'price'">
            输入 {{ state.rates.input }} · 输出 {{ state.rates.output }} · 读取
            {{ state.rates.cacheRead }} · 写入 {{ state.rates.cacheWrite }}
          </p>
          <p v-if="state.action === 'member' || state.action === 'members'">
            移出后，本组 Key 暂停消费。再次加入需要本人逐把确认恢复。
          </p>
          <p>变更仅对后续调用生效，已开始的请求和历史账单保留原始价格。</p>
        </section>
        <GroupRules
          v-else-if="state.action === 'save'"
          v-model="state.draft"
          :prices="policy.prices"
          :directory="directory"
        />
        <template v-else-if="state.action === 'member'">
          <label v-for="g in groups" :key="g.groupIdentity" class="check-row">
            <input
              v-model="state.groups"
              type="checkbox"
              :disabled="
                !user(state.user)?.groups.includes(g.groupIdentity) &&
                (!g.enabled || !user(state.user)?.eligible)
              "
              :value="g.groupIdentity"
            />
            <div>
              <b>{{ g.name }} {{ g.enabled ? "" : "· 停用" }}</b
              ><small
                >{{ ids(g).length }} 个型号 · {{ g.multiplier }} × · 每用户并发
                {{ g.userConcurrency }} ·
                {{ user(state.user)?.keys[g.groupIdentity] }} 把 Key</small
              >
            </div>
          </label>
          <p v-if="!groups.length">请先创建消费组。</p>
        </template>
        <template v-else-if="state.action === 'members'">
          <label v-for="u in accounts" :key="u.id" class="check-row">
            <input
              v-model="state.users"
              type="checkbox"
              :value="u.id"
              :disabled="
                !u.groups.includes(state.identity) &&
                (!u.eligible || !group(state.identity)?.enabled)
              "
            />
            <div>
              <b>{{ u.name }} · {{ u.id }}</b
              ><small
                >{{ u.keys[state.identity] }} 把 Key
                {{ u.eligible ? "" : "· 暂无消费资格" }}</small
              >
            </div>
          </label>
        </template>
        <template v-else-if="state.action === 'price'">
          <label
            >API 渠道<select
              :value="state.channel"
              @change="price(($event.target as HTMLSelectElement).value)"
            >
              <option
                v-for="c in Object.keys(directory.apiProviders).filter(
                  (c) => priceModels(c).length
                )"
                :key="c"
                :value="c"
              >
                {{ directory.apiProviders[c].displayName }} · {{ c }}
              </option>
            </select></label
          >
          <label
            >实际型号<select
              :value="state.model"
              @change="price(state.channel, ($event.target as HTMLSelectElement).value)"
            >
              <option v-for="m in priceModels(state.channel)" :key="m">{{ m }}</option>
            </select></label
          >
          <p>
            积分 / 百万
            Token。适用于所有使用这条渠道的消费组，不改变模型库的官方参考价。
          </p>
          <label v-for="(caption, k) in captions" :key="k"
            >{{ caption
            }}<input
              v-model.trim="state.rates[k]"
              inputmode="decimal"
              :aria-label="caption"
          /></label>
          <button
            @click="
              state.rates = { input: '0', output: '0', cacheRead: '0', cacheWrite: '0' }
            "
          >
            将此型号设为免费
          </button>
        </template>
      </div>
      <template #footer
        ><div class="consumer">
          <p v-if="error" role="alert" class="llm-warning">{{ error }}</p>
          <header class="end">
            <button
              :disabled="busy"
              @click="
                review && state?.action !== 'delete'
                  ? (review = undefined)
                  : (open = false)
              "
            >
              {{ review && state?.action !== "delete" ? "返回修改" : "取消" }}
            </button>
            <button v-if="review" class="primary" :disabled="busy" @click="commit">
              确认保存
            </button>
            <button v-else class="primary" :disabled="busy" @click="preview">
              核对变更
            </button>
          </header>
        </div>
      </template>
    </ElDrawer>
  </section>
</template>
<style scoped>
.administration {
  max-width: none;
  min-width: 0;
}
.group-grid {
  display: grid;
  gap: 16px;
  grid-template-columns: repeat(auto-fit, minmax(min(420px, 100%), 1fr));
}
.consumer article {
  display: flex;
  flex-direction: column;
  gap: 17px;
  min-width: 0;
}
article header span {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
article .enabled {
  color: var(--rv-success, #199c81);
}
.figures {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  font-variant-numeric: tabular-nums;
}
small {
  display: block;
  font-size: 12px;
}
.tags {
  display: flex;
  gap: 5px;
  flex-wrap: wrap;
}
.tags span {
  padding: 5px 9px;
  font-size: 12px;
  color: var(--rv-text-secondary);
  background: var(--rv-bg);
  border-radius: 6px;
}
.consumer footer {
  gap: 8px;
  margin-top: auto;
}
.consumer footer button {
  min-height: 32px;
  padding: 6px 10px;
}
.consumer .danger {
  color: var(--rv-danger, #d96262);
  border: 0;
  margin-left: auto;
}
.people {
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 14px;
}
.person {
  display: grid;
  gap: 18px;
  align-items: center;
  padding: 18px;
  grid-template-columns: minmax(160px, 1fr) 3fr auto;
}
.person + .person {
  border-top: 1px solid var(--rv-border);
}
.consumer .check-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  cursor: pointer;
}
.check-row:has(input:checked) {
  border-color: var(--rv-primary);
  background: color-mix(in srgb, var(--rv-primary) 6%, transparent);
}
.check-row input {
  accent-color: var(--rv-primary);
  width: 16px;
  height: 16px;
}
.end {
  justify-content: flex-end;
}
.review {
  display: grid;
  gap: 10px;
}
@media (max-width: 620px) {
  .person {
    grid-template-columns: 1fr auto;
  }
  .person .tags {
    grid-row: 2;
    grid-column: 1/-1;
  }
  .figures {
    grid-template-columns: 1fr 1fr;
  }
}
</style>
