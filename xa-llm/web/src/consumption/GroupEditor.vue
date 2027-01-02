<script setup lang="ts">
import type { ConnectionIntent } from "./access";
import { modelIds, nativeName } from "../shared/protocols";
import { computed, ref, shallowRef } from "vue";
import { ElDialog } from "element-plus";
import { onBeforeRouteUpdate, onBeforeRouteLeave } from "vue-router";
import { policyError, type LivePolicy } from "./policy";
import {
  multiplierLabel,
  multiplierSchema,
  standardMultiplier
} from "../shared/pricing";
import { useReference } from "../reference/catalog";
import { suggestions, suggested } from "../reference/pricing";
import PriceTable from "../shared/PriceTable.vue";
import {
  groupProblem,
  targetRoutes,
  optionsFor,
  type GroupDraft,
  type MakerRoutes,
  type ModelGroup
} from "./groups";

const props = defineProps<{
  initial: GroupDraft;
  live: LivePolicy;
  routes: MakerRoutes;
  confirmOnly: boolean;
  removing?: boolean;
  self?: boolean;
  goal?: ConnectionIntent;
}>();
const emit = defineEmits<{
  saved: [group: ModelGroup, joinSelf: boolean];
  removed: [];
  close: [];
}>();
const draft = ref<GroupDraft>(JSON.parse(JSON.stringify(props.initial)));
const groups = props.live.groups;
const recommended = props.live.recommended;
const prior = groups.find((g) => g.id === draft.value.id);
const directory = props.live.directory;
const targets = targetRoutes(directory, props.goal);
const { snapshot, failed } = useReference();
const examples = ref<Record<string, string>>({});
const isVideo = (id: string) => directory.actualModels[id]?.kind === "video";
const isText = (id: string) => !isVideo(id);
function modelsFor(c: { id: string; models: string[] }) {
  const grant = draft.value.channels[c.id];
  return grant.scope === "all" ? c.models : grant.models;
}
function example(c: { id: string; models: string[] }) {
  const models = modelsFor(c).filter(isText);
  if (models.includes(examples.value[c.id])) return examples.value[c.id];
  return models.find((id) => rates(id)) ?? models[0];
}
function rates(model: string) {
  return suggested(
    suggestions(snapshot.value, directory.actualModels[model]?.modelProvider, model)
  );
}
const defaultGroup = groups.find((g) => g.id === recommended);
const error = ref("");
const busy = ref(false);
type PolicyInspection = Awaited<ReturnType<LivePolicy["inspect"]>>;
const review = shallowRef<PolicyInspection>();
const makerTitle = (maker: string) =>
  directory.modelProviders[maker]?.displayName || maker;
const channelTitle = (id?: string) =>
  id ? directory.apiProviders[id]?.displayName || id : "未分配";
const query = ref("");
const titleOf = (id: string) => directory.actualModels[id]?.displayName || id;
const channels = Object.entries(directory.apiProviders).map(([id, provider]) => ({
  id,
  name:
    (provider.displayName || id) +
    (provider.protocols
      ? " · " + Object.keys(provider.protocols).map(nativeName).join(" · ")
      : provider.protocol === "openai_responses"
        ? " · Responses"
        : ""),
  video: !!provider.protocols?.seedance || provider.protocol === "seedance",
  models: modelIds(provider).filter((m) => !!directory.actualModels[m]?.modelProvider)
}));
const videoPrices = shallowRef<Awaited<ReturnType<LivePolicy["videoPrices"]>>>();
const priceError = ref(false);
if (!props.removing && channels.some((c) => c.video))
  void props.live
    .videoPrices()
    .then((p) => (videoPrices.value = p))
    .catch(() => (priceError.value = true));
const videoGrants = computed(() =>
  channels.filter((c) => c.video && draft.value.channels[c.id])
);
function tariff(channel: string, model: string) {
  return videoPrices.value?.channels[channel]?.[model];
}
const pricing = computed(() => {
  const entries = channels.filter((c) => Object.hasOwn(draft.value.channels, c.id));
  const paid = new Set(
    entries
      .filter((c) => Number(draft.value.channels[c.id].multiplier) > 0)
      .flatMap(modelsFor)
      .filter(isText)
  );
  const missing = [...paid].filter((m) => !rates(m));
  return {
    total: paid.size,
    missing,
    free: entries.filter((c) => Number(draft.value.channels[c.id].multiplier) === 0)
      .length
  };
});
const filtered = computed(() =>
  channels.filter((c) =>
    [c.id, c.name, ...c.models, ...c.models.map(titleOf)]
      .join(" ")
      .toLowerCase()
      .includes(query.value.trim().toLowerCase())
  )
);
const conflicts = computed(() =>
  [...optionsFor(draft.value.channels, props.routes)].filter(
    ([, options]) => options.length > 1
  )
);
function prune() {
  const current = optionsFor(draft.value.channels, props.routes);
  for (const [maker, id] of Object.entries(draft.value.defaults))
    if ((current.get(maker)?.length ?? 0) < 2 || !current.get(maker)?.includes(id))
      delete draft.value.defaults[maker];
}
function setDefault(maker: string, id: string) {
  if (id) draft.value.defaults[maker] = id;
  else delete draft.value.defaults[maker];
}
function choose(id: string, enabled: boolean) {
  const target = targets.find((t) => t.channel === id);
  if (enabled)
    draft.value.channels[id] = {
      scope: target ? "selected" : "all",
      models: target ? [...target.models] : [],
      multiplier: standardMultiplier
    };
  else delete draft.value.channels[id];
  prune();
}
function setScope(id: string, models: string[], limited: boolean) {
  const grant = draft.value.channels[id];
  grant.scope = limited ? "selected" : "all";
  grant.models = limited ? [...models] : [];
  prune();
}
const problem = computed(() =>
  props.removing ? "" : groupProblem(draft.value, groups, props.routes)
);
const title = computed(() =>
  props.removing
    ? "删除分组"
    : props.confirmOnly
      ? draft.value.enabled
        ? "恢复分组"
        : "停用分组"
      : prior
        ? "编辑分组"
        : props.self
          ? "创建自用分组"
          : "创建分组"
);
const dirty = computed(
  () => JSON.stringify(draft.value) !== JSON.stringify(props.initial)
);
const unchanged = computed(
  () =>
    !!prior &&
    !props.confirmOnly &&
    !dirty.value &&
    JSON.stringify(prior.channels) === JSON.stringify(draft.value.channels)
);
async function check() {
  if (busy.value) return;
  error.value = "";
  const limit = draft.value.userConcurrency ?? 4;
  if (!Number.isInteger(limit) || limit < 1 || limit > 1024) {
    error.value = "每用户并发须是 1 至 1024 的整数";
    return;
  }
  if (problem.value) {
    error.value = problem.value;
    return;
  }
  busy.value = true;
  try {
    const group = JSON.parse(JSON.stringify(draft.value)) as GroupDraft;
    review.value = await props.live.inspect(
      props.removing ? { deleteGroupId: group.id } : { group }
    );
  } catch (e) {
    error.value = policyError(e);
  } finally {
    busy.value = false;
  }
}
async function commit(joinSelf = false) {
  if (!review.value || busy.value) return;
  busy.value = true;
  try {
    await review.value.commit();
    if (props.removing) emit("removed");
    else emit("saved", draft.value, joinSelf);
  } catch (e) {
    review.value = undefined;
    error.value = policyError(e);
  } finally {
    busy.value = false;
  }
}
function leave() {
  return !busy.value && (!dirty.value || window.confirm("放弃尚未保存的分组修改？"));
}
function close() {
  if (leave()) emit("close");
}
onBeforeRouteUpdate(leave);
onBeforeRouteLeave(leave);
if (props.confirmOnly) check();
</script>
<template>
  <ElDialog
    :model-value="true"
    width="min(780px,95vw)"
    align-center
    :title="review ? '确认' + title : title"
    :close-on-click-modal="false"
    :before-close="close"
    class="access-group-editor"
  >
    <div class="editor-body">
      <template v-if="review">
        <h3>{{ draft.name }}</h3>
        <p v-if="!removing">
          {{
            draft.chargeCredits
              ? "从平台钱包扣款，每用户并发 " + draft.userConcurrency
              : "仅统计消费价值"
          }}
          · {{ review.bound }} 位成员 · {{ review.boundKeys }} 把 Key
        </p>
        <div v-if="!removing && videoGrants.length" class="impact">
          <strong>视频生成 · 保存后对本组生效</strong>
          <div v-for="c in videoGrants" :key="c.id">
            <b
              >{{ c.name }} ·
              {{ draft.enabled && draft.channels[c.id].videoEnabled ? "开放" : "暂停" }}
              · {{ multiplierLabel(draft.channels[c.id].multiplier) }}</b
            >
            <small>{{ modelsFor(c).filter(isVideo).map(titleOf).join("、") }}</small>
          </div>
          <small
            >钱包扣款设置同时适用于本组的对话和视频。暂停仅限制新提交，已受理任务沿用原价。</small
          >
        </div>
        <p v-if="removing">
          此组没有成员。删除后将移除分组及其授权配置，无法恢复。原有 API
          渠道和模型保留。
        </p>
        <p v-if="review.recommended !== recommended">
          默认推荐 · {{ defaultGroup?.name || "未设置" }} →
          {{ review.recommended ? draft.name : "未设置" }}
        </p>
        <div v-if="review.multipliers.length" class="prices">
          <strong>消费价格变化</strong>
          <div
            v-for="change in review.multipliers"
            :key="change.channel"
            class="change"
          >
            <span>{{ channelTitle(change.channel) }}</span>
            <b
              >{{ change.from ? multiplierLabel(change.from) : "新增" }} →
              {{ multiplierLabel(change.to) }}</b
            >
          </div>
          <p>
            {{ review.bound }} 位成员 · {{ review.priceKeys }} 把 Key 的适用价格变化
          </p>
          <small>新倍率用于后续请求。已准入的请求和历史金额保持原价。</small>
        </div>
        <strong v-if="!removing"
          >模型授权变化{{ review.changes.length ? "" : " · 无" }} · 需重新配置
          {{ review.reconfigureKeys }} 把 Key</strong
        >
        <div v-for="c in review.changes" :key="c.model + c.from + c.to" class="change">
          <strong>{{ titleOf(c.model) }}</strong>
          <span
            >{{ c.from ? channelTitle(c.from) : "未开放" }} →
            {{ c.to ? channelTitle(c.to) : "移除" }}</span
          >
          <small>{{ c.model }} · {{ c.from || "—" }} → {{ c.to || "—" }}</small>
        </div>
        <p v-if="removing">分组 ID · {{ draft.id }}</p>
        <p v-else-if="!review.bound">当前没有成员使用此组。推荐不会自动授权。</p>
        <div v-else-if="review.changes.length" class="impact">
          <strong
            >{{ review.bound }} 位组内成员 · {{ review.boundKeys }} 把 Key · 当前影响
            {{ review.users.length }} 位成员、{{ review.keys }} 把 Key</strong
          >
          <p v-if="review.users.length">{{ review.users.join("、") }}</p>
          <p>
            移除渠道后需本人重新选择。暂停视频保留原设置，重新开放后原 Key 继续生效。
          </p>
          <p v-if="review.changes.some((c) => c.to && c.from)">
            外部客户端可能再次发送历史消息，请提醒成员在切换后新建会话。
          </p>
        </div>
        <p v-else>本次操作不改变当前成员的使用范围。</p>
      </template>
      <template v-else-if="!confirmOnly && !busy">
        <label
          >分组名称<input
            v-model="draft.name"
            maxlength="64"
            placeholder="例如 开发团队"
            autocomplete="off"
            autofocus
            @keydown.enter.prevent
        /></label>
        <label
          >说明（可选）<input
            v-model="draft.description"
            maxlength="180"
            placeholder="哪些场景需要使用这些渠道？"
            @keydown.enter.prevent
        /></label>
        <fieldset class="billing-choice">
          <legend>消费结算</legend>
          <label
            ><input v-model="draft.chargeCredits" type="checkbox" />
            从平台钱包扣款</label
          >
          <label v-if="draft.chargeCredits || videoGrants.length"
            >每用户最大并发
            <input
              v-model.number="draft.userConcurrency"
              type="number"
              min="1"
              max="1024"
              step="1"
          /></label>
          <small v-if="videoGrants.length"
            >同一用户的多把 Key
            共享并发上限。视频提交后，在途任务数也受这一上限约束，等待成片不占用对话席位。</small
          >
          <template v-if="draft.chargeCredits">
            <small
              >所有 Key
              共享余额。视频创建时预留积分，已受理的服务按实际用量结算，余额可能为负。</small
            >
            <small
              >正倍率对话模型 {{ pricing.total }} 个 · 有参考价
              {{ pricing.total - pricing.missing.length }} 个 · 零倍率渠道
              {{ pricing.free }} 个</small
            >
            <p v-if="pricing.missing.length" class="llm-warning">
              缺价的付费模型将无法调用 · {{ pricing.missing.join("、") }}
            </p>
          </template>
          <small v-else>只统计消费价值，余额不受影响。</small>
        </fieldset>
        <div class="picker">
          <div class="model-head">
            <strong>授权 API 渠道</strong
            ><small>已选 {{ Object.keys(draft.channels).length }} 个渠道</small>
          </div>
          <input v-model="query" type="search" placeholder="搜索渠道或型号" />
          <small
            >选择整个渠道后，后续新增型号会自动开放。需要固定范围时请选择指定型号。</small
          >
          <small>消费单价 = 模型标准单价 × 渠道倍率。1 倍按标准价，0 倍免费。</small>
          <p v-if="!filtered.length">没有匹配的渠道，请先在 API 渠道登记型号。</p>
          <section v-for="c in filtered" :key="c.id" class="maker">
            <div class="model-head">
              <label class="pick"
                ><input
                  type="checkbox"
                  :checked="Object.hasOwn(draft.channels, c.id)"
                  :disabled="!c.models.length"
                  @change="choose(c.id, ($event.target as HTMLInputElement).checked)"
                />
                <span
                  >{{ c.name }} <small>· {{ c.models.length }} 个型号</small></span
                >
              </label>
              <select
                v-if="Object.hasOwn(draft.channels, c.id)"
                :aria-label="c.name + ' 的授权范围'"
                :value="draft.channels[c.id].scope"
                @change="
                  setScope(
                    c.id,
                    c.models,
                    ($event.target as HTMLSelectElement).value === 'selected'
                  )
                "
              >
                <option value="all">整个渠道</option>
                <option value="selected">指定型号</option>
              </select>
            </div>
            <template v-if="Object.hasOwn(draft.channels, c.id)">
              <div v-if="c.video" class="impact">
                <label class="pick"
                  ><input
                    v-model="draft.channels[c.id].videoEnabled"
                    type="checkbox"
                  />允许本组提交视频任务</label
                >
                <small v-if="!draft.channels[c.id].videoEnabled"
                  >当前暂停视频新提交，保留原有型号选择与任务记录。</small
                >
                <small v-if="priceError" role="alert"
                  >无法取得视频价卡，请刷新后核对渠道与映射。</small
                >
                <small v-else-if="!videoPrices">正在读取视频价卡…</small>
                <template v-else>
                  <small
                    >{{ videoPrices.version }} · 每百万生成 Token
                    的标准积分，依次为无参考视频 / 有参考视频。缺档不接付费。</small
                  >
                  <div v-for="m in modelsFor(c).filter(isVideo)" :key="m">
                    <b>{{ titleOf(m) }}</b>
                    <template v-if="tariff(c.id, m)">
                      <small
                        >{{ tariff(c.id, m)?.upstreamModel
                        }}{{ tariff(c.id, m)?.draft ? " · 支持 480p 样片" : "" }}</small
                      >
                      <small
                        >480p / 720p · {{ tariff(c.id, m)?.standard.base }} /
                        {{ tariff(c.id, m)?.standard.reference }}
                        <template v-if="tariff(c.id, m)?.fullHd">
                          · 1080p · {{ tariff(c.id, m)?.fullHd?.base }} /
                          {{ tariff(c.id, m)?.fullHd?.reference }}</template
                        >
                        <template v-if="tariff(c.id, m)?.ultraHd">
                          · 4K · {{ tariff(c.id, m)?.ultraHd?.base }} /
                          {{ tariff(c.id, m)?.ultraHd?.reference }}</template
                        >
                      </small>
                    </template>
                    <small v-else class="llm-warning">无适用价卡，无法付费生成</small>
                  </div>
                </template>
              </div>
              <div class="multiplier-editor">
                <label
                  >消费倍率
                  <input
                    v-model="draft.channels[c.id].multiplier"
                    inputmode="decimal"
                    :aria-label="c.name + ' 的消费倍率'"
                    maxlength="12"
                    :aria-invalid="
                      !multiplierSchema.safeParse(draft.channels[c.id].multiplier)
                        .success
                    "
                    @keydown.enter.prevent
                  />
                  ×
                </label>
                <button
                  type="button"
                  class="llm-text"
                  @click="draft.channels[c.id].multiplier = standardMultiplier"
                >
                  恢复 1 倍
                </button>
                <strong
                  v-if="
                    !multiplierSchema.safeParse(draft.channels[c.id].multiplier).success
                  "
                  class="problem"
                  >请输入 0–100，最多 4 位小数</strong
                >
                <strong
                  v-else-if="
                    multiplierLabel(draft.channels[c.id].multiplier) === '免费'
                  "
                  >免费</strong
                >
              </div>
              <details
                v-if="
                  example(c) &&
                  multiplierSchema.safeParse(draft.channels[c.id].multiplier).success
                "
                class="quote"
              >
                <summary>核对适用单价</summary>
                <select
                  :aria-label="c.name + ' 的报价示例'"
                  :value="example(c)"
                  @change="examples[c.id] = ($event.target as HTMLSelectElement).value"
                >
                  <option v-for="m in modelsFor(c).filter(isText)" :key="m" :value="m">
                    {{ titleOf(m) }}
                  </option>
                </select>
                <small v-if="failed">参考字典读取失败，可稍后重新核对。</small>
                <small v-else-if="!snapshot">正在读取参考价…</small>
                <PriceTable
                  v-else
                  :rates="rates(example(c))"
                  :multiplier="draft.channels[c.id].multiplier"
                />
              </details>
            </template>
            <div v-if="draft.channels[c.id]?.scope === 'selected'" class="model-grid">
              <label
                v-for="id in c.models"
                :key="id"
                class="pick model"
                :class="{ chosen: draft.channels[c.id].models.includes(id) }"
              >
                <input
                  v-model="draft.channels[c.id].models"
                  type="checkbox"
                  :value="id"
                  @change="prune"
                />
                <span
                  >{{ titleOf(id)
                  }}<small v-if="titleOf(id) !== id">{{ id }}</small></span
                >
              </label>
            </div>
            <details v-else-if="Object.hasOwn(draft.channels, c.id)">
              <summary>查看全部型号</summary>
              {{ c.models.map(titleOf).join(" · ") }}
            </details>
          </section>
          <template v-if="conflicts.length">
            <strong>新建 Key 的默认渠道</strong>
            <small>只用于预选，已有 Key 的去向保持不变。</small>
            <div v-for="[maker, options] in conflicts" :key="maker" class="model-head">
              <span>{{ makerTitle(maker) }}</span>
              <select
                :aria-label="makerTitle(maker) + ' 默认渠道'"
                :value="draft.defaults[maker] ?? ''"
                @change="setDefault(maker, ($event.target as HTMLSelectElement).value)"
              >
                <option value="">由成员选择</option>
                <option v-for="id in options" :key="id" :value="id">
                  {{ channelTitle(id) }}
                </option>
              </select>
            </div>
          </template>
        </div>
        <small v-if="self && draft.enabled"
          >保存分组后需单独确认本人加入，确认前保留原权限。</small
        >
        <label v-if="draft.enabled" class="default"
          ><input v-model="draft.recommended" type="checkbox" />设为默认推荐分组</label
        >
        <p v-if="draft.recommended">为未分组成员推荐此组，确认分配后才生效。</p>
        <p v-if="!draft.enabled">
          分组已停用。修改后仍保持停用，恢复时再核对生效范围。
        </p>
        <details>
          <summary>技术身份</summary>
          <small
            >{{ draft.id }} ·
            {{ prior ? "修订 " + draft.revision : "保存后固定" }}</small
          >
        </details>
      </template>
    </div>
    <template #footer>
      <p
        v-if="error || (!review && draft.name.trim() && problem)"
        class="problem"
        :role="error ? 'alert' : 'status'"
      >
        {{ error || problem }}
      </p>
      <p v-if="busy" role="status">处理中…</p>
      <div v-else class="editor-actions">
        <button
          v-if="review && !confirmOnly"
          type="button"
          class="llm-button"
          @click="review = undefined"
        >
          返回修改
        </button>
        <button v-else type="button" class="llm-button" @click="close">取消</button>
        <template v-if="review && self && draft.enabled">
          <button type="button" class="llm-button" @click="commit()">仅保存分组</button>
          <button type="button" class="solid-action" @click="commit(true)">
            保存并核对本人授权
          </button>
        </template>
        <button v-else-if="review" type="button" class="solid-action" @click="commit()">
          确认{{ title }}
        </button>
        <button
          v-else-if="!confirmOnly"
          type="button"
          class="solid-action"
          :disabled="!!problem || unchanged"
          @click="check"
        >
          {{
            live || prior || (draft.recommended && defaultGroup)
              ? "核对变更"
              : "创建分组"
          }}
        </button>
      </div>
    </template>
  </ElDialog>
</template>
<style scoped>
.billing-choice {
  display: grid;
  gap: 10px;
  border: 1px solid var(--el-border-color);
  border-radius: 10px;
  padding: 14px;
}
.billing-choice label {
  display: flex;
  align-items: center;
  gap: 8px;
}
.billing-choice input {
  max-width: 92px;
}
.billing-choice input[type="checkbox"] {
  width: 16px;
  height: 16px;
}
.prices {
  display: grid;
  gap: 8px;
  padding: 14px;
  border-radius: 10px;
  background: var(--rv-bg);
}
.prices b,
.multiplier-editor strong:not(.problem) {
  color: var(--rv-primary);
}
.multiplier-editor,
.multiplier-editor label {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.multiplier-editor {
  margin: 12px 14px;
  font-size: 13px;
  gap: 12px;
}
.multiplier-editor input[inputmode] {
  width: 108px;
  font: inherit;
  font-variant-numeric: tabular-nums;
}
.multiplier-editor input[aria-invalid="true"] {
  border-color: var(--el-color-danger);
}
.quote {
  margin: 0 14px 12px;
}
.quote summary {
  color: var(--rv-primary);
  cursor: pointer;
  font-size: 13px;
}
.quote select {
  margin: 10px 0;
}
.editor-body {
  display: grid;
  gap: 18px;
  max-height: min(68vh, calc(100dvh - 200px));
  overflow: auto;
  overscroll-behavior: contain;
  padding: 2px 6px 4px 2px;
  color: var(--rv-text);
  font-size: 14px;
  overflow-wrap: anywhere;
}
label {
  display: grid;
  gap: 8px;
  font-weight: 600;
}
input:not([type="checkbox"]),
select {
  padding: 9px 12px;
  background: var(--rv-surface);
  font: inherit;
  font-weight: 400;
  color: var(--rv-text);
  border-radius: 8px;
  border: 1px solid var(--rv-border);
  max-width: 100%;
  min-width: 0;
  box-sizing: border-box;
}
select:focus,
input:focus {
  outline: 2px solid var(--rv-primary);
}
.editor-actions,
.default {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
.model-head,
.pick {
  display: flex;
  align-items: center;
  gap: 8px;
}
.model-head {
  justify-content: space-between;
  flex-wrap: wrap;
}
.model-head select {
  max-width: min(100%, 320px);
  font-size: 13px;
}
.picker {
  display: grid;
  min-width: 0;
  gap: 10px;
}
.maker {
  min-width: 0;
  border: 1px solid var(--rv-border);
  border-radius: 12px;
  overflow: hidden;
}
.maker .model-head {
  padding: 10px 14px;
  background: var(--rv-bg);
}
.maker .problem {
  margin: 8px 14px;
}
.model-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 245px), 1fr));
  gap: 6px;
  padding: 8px;
}
.pick,
summary {
  cursor: pointer;
}
.model {
  padding: 9px 10px;
  border-radius: 7px;
  font-weight: 500;
  line-height: 1.45;
}
.model small {
  font-size: 12px;
  font-weight: 400;
}
.model:hover,
.model.chosen {
  background: var(--rv-primary-soft);
}
.model.chosen {
  color: var(--rv-primary);
}
.pick:has(input:disabled) {
  cursor: default;
  color: var(--rv-text-secondary);
}
.pick input,
.default input {
  flex-shrink: 0;
  width: 16px;
  height: 16px;
  accent-color: var(--rv-primary);
}
h3,
p {
  margin: 0;
}
p,
small,
summary {
  font-size: 13px;
  color: var(--rv-text-secondary);
  line-height: 1.6;
}
small {
  display: block;
}
.change {
  padding: 10px 0;
  border-bottom: 1px solid var(--rv-border);
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 2fr);
  align-items: center;
  gap: 6px 12px;
}
.change small {
  grid-column: 2;
}
summary {
  color: var(--rv-primary);
}
.impact {
  background: var(--rv-bg);
  border-radius: 12px;
  padding: 14px;
  display: grid;
  gap: 8px;
}
.impact p {
  display: flex;
  justify-content: space-between;
  gap: 8px;
}
.impact strong {
  color: var(--rv-text);
}
.problem {
  text-align: left;
  margin: 0 0 10px;
  color: var(--rv-warning);
}
.editor-actions button:disabled {
  opacity: 0.52;
  cursor: not-allowed;
}
.editor-actions {
  justify-content: flex-end;
}
@media (max-width: 550px) {
  .change {
    grid-template-columns: minmax(0, 1fr);
  }
  .change small {
    grid-column: 1;
  }
}
</style>
