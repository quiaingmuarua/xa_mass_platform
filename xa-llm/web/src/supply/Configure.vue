<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { ElDrawer, ElMessage } from "element-plus";

import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import {
  channelChoices,
  keyRequired,
  selectCapabilities,
  generate,
  newDraft,
  pathFor,
  retarget,
  type InstanceDraft,
  validate,
  type Existing
} from "./draft";
import { channelDraft, downloadJSON, type Directory } from "./definitions";
import { validId, authenticationLabel } from "./summary";
import ProtocolModels from "./ProtocolModels.vue";
import { nativeName } from "../shared/protocols";
import InstanceFields from "./InstanceFields.vue";

const props = defineProps<{
  hosts: Existing[];
  catalog: string[];
  host?: string;
  channel?: string;
  definition?: string;
  deployment?: "built-in" | "remote";
  directory?: Directory;
}>();
const emit = defineEmits<{ close: [] }>();
const d = reactive(newDraft());
if (props.deployment) d.deployment = props.deployment;
const add = ref(!!props.host);
const steps = ["部署方式", "Host", "API 渠道", "Provider 实例", "检查并导出"];
const step = ref(0);
const tab = ref("配置摘要");
const dirty = ref(false);
// Keep the whole inventory for collision checks. Only offer targets from the
// deployment type selected in Provider management.
const destinations = computed(() => new Map(d.channels.map((c) => [c.id, c])));
function resetBindings(previous: string, channel = previous) {
  for (const p of d.instances)
    if (p.channel === previous) retarget(d, p, channel, base.value);
}
const targets = computed(() =>
  props.hosts.filter(
    (h) =>
      !props.deployment ||
      h.id === props.host ||
      (h.declaration
        ? h.declaration.deployment === props.deployment
        : h.sources?.size === 1 &&
          h.sources.has(props.deployment === "remote" ? "远程" : "内置"))
  )
);
const base = computed(() =>
  add.value ? props.hosts.find((h) => h.id === d.host) : undefined
);
const routes = computed(() => channelChoices(d, base.value?.declaration));
const problem = computed(() => validate(d, step.value, props.hosts, add.value));
const result = computed(() =>
  step.value === 4 && !problem.value ? generate(d, props.hosts, add.value) : undefined
);
const allModels = computed(() => new Set(d.instances.flatMap((p) => p.models)));
const total = computed(() => d.instances.reduce((sum, p) => sum + p.count, 0));
const body = ref<HTMLElement>();
watch(step, () => body.value?.scrollIntoView?.({ block: "start" }));
function selectHost(host: string) {
  const previous = d.host;
  d.host = host;
  const h = base.value;
  if (previous !== host) {
    for (const p of d.instances)
      retarget(d, p, routes.value.has(p.channel) ? p.channel : "", h);
  }
  if (props.deployment) d.deployment = props.deployment;
  else if (h)
    d.deployment =
      h.declaration?.deployment ?? (h.sources?.has("内置") ? "built-in" : "remote");
}
function chooseDefinition(index: number, event: Event) {
  const id = (event.target as HTMLSelectElement).value;
  const original = d.channels[index];
  if (id && props.directory) {
    const next = channelDraft(
      id,
      props.directory.apiProviders[id],
      original.customId ? original.id : id
    );
    next.customId = original.customId;
    d.channels[index] = next;
    if (original.id) resetBindings(original.id, next.id);
  }
  dirty.value = true;
}
function moreChannel() {
  d.channels.push({ id: "", auth: "bearer", endpoint: "", pairs: [["", ""]] });
  dirty.value = true;
}
function moreInstance(channel = routes.value.keys().next().value ?? "") {
  const p: InstanceDraft = {
    id: "",
    channel: "",
    models: [],
    count: 1,
    usage: "",
    awaitHealth: false
  };
  retarget(d, p, channel, base.value);
  d.instances.push(p);
  dirty.value = true;
}
if (
  props.definition &&
  props.directory &&
  Object.hasOwn(props.directory.apiProviders, props.definition) &&
  props.directory.apiProviders[props.definition].protocol !== "seedance"
) {
  d.channels.push(
    channelDraft(props.definition, props.directory.apiProviders[props.definition])
  );
}
if (props.host) {
  selectHost(props.host);
  step.value = 2;
  if (props.channel && routes.value.has(props.channel)) {
    moreInstance(props.channel);
    step.value = 3;
    dirty.value = false;
  }
}
function next() {
  if (step.value > 0 && problem.value) return;
  step.value++;
  if (step.value === 2 && !routes.value.size) moreChannel();
  if (step.value === 3 && !d.instances.length && !add.value) moreInstance();
  tab.value = "配置摘要";
}
function close() {
  if (confirmExit()) {
    dirty.value = false;
    emit("close");
  }
}
function confirmExit() {
  return !dirty.value || window.confirm("关闭后会丢弃本页配置草稿，继续吗？");
}
onBeforeRouteLeave(confirmExit);
onBeforeRouteUpdate(confirmExit);
function download() {
  const output = result.value;
  if (!output) return;
  downloadJSON(output.file, output.json);
  dirty.value = false;
}
async function copy() {
  if (!result.value) return;
  try {
    await navigator.clipboard.writeText(result.value.json);
    ElMessage.success("已复制配置");
  } catch {
    ElMessage.error("请在 JSON 配置中手动复制");
  }
}
</script>
<template>
  <ElDrawer
    :model-value="true"
    :title="
      add && d.host
        ? '新增配置片段 · ' + d.host
        : deployment === 'remote'
          ? '生成远程配置'
          : '生成供给配置'
    "
    class="xa-detail"
    size="min(720px,100%)"
    :before-close="close"
  >
    <div
      ref="body"
      class="llm editor draft"
      @input="dirty = true"
      @change="dirty = true"
    >
      <nav aria-label="配置步骤">
        <span v-for="(title, i) in steps" :key="title" :class="{ active: i === step }"
          >{{ i + 1 }} {{ title }}</span
        >
      </nav>
      <small
        >配置草稿仅保留在当前页面。只填写部署地址，真实密钥请在目标主机放置。</small
      >
      <template v-if="step === 0">
        <div class="gateway-tabs">
          <button
            v-for="mode in [false, true]"
            :key="String(mode)"
            :aria-pressed="add === mode"
            :disabled="mode && !targets.length"
            @click="
              add = mode;
              selectHost(mode ? (props.host ?? targets[0].id) : '');
            "
          >
            {{ mode ? "已有 Host · 新增片段" : "新建 Host · 完整配置" }}
          </button>
        </div>
        <template v-if="add">
          <label
            >目标 Host<select
              :value="d.host"
              @change="selectHost(($event.target as HTMLSelectElement).value)"
            >
              <option v-for="h in targets" :key="h.id">{{ h.id }}</option>
            </select></label
          >
          <p>仅导出新对象。手工合并时保留旧身份和部署参数，禁止覆盖原文件。</p>
        </template>
        <p v-else-if="deployment">
          {{
            deployment === "remote"
              ? "独立 Host · worker.json，凭据留在目标主机。"
              : "内置 Host · builtin.json，凭据留在 Runtime 主机。"
          }}
        </p>
        <template v-else>
          <button
            v-for="mode in ['built-in', 'remote'] as const"
            :key="mode"
            class="mode"
            :aria-pressed="d.deployment === mode"
            @click="d.deployment = mode"
          >
            <b>{{ mode === "built-in" ? "内置 Host" : "独立 Host" }}</b
            ><code>{{ mode === "built-in" ? "builtin.json" : "worker.json" }}</code>
            <span>{{
              mode === "built-in"
                ? "与 Runtime 同进程，凭据留在 Runtime 本机。"
                : "独立 Java Worker Host，凭据保留在远程主机。"
            }}</span>
          </button>
        </template>
      </template>
      <template v-else-if="step === 1">
        <label
          >部署标识（hostKey）<input
            v-model.trim="d.host"
            autocomplete="off"
            :readonly="add"
            maxlength="128"
            placeholder="例如 lab-east"
        /></label>
        <small
          >用于区分部署和生成 Worker 注册坐标。请保持名称稳定，切勿填写密钥。</small
        >
        <label
          >部署方式<select
            v-model="d.deployment"
            :disabled="!!deployment || !add || !!base?.declaration"
          >
            <option value="built-in">内置 Host</option>
            <option value="remote">独立 Host</option>
          </select></label
        >
        <template v-if="!add && d.deployment === 'remote'">
          <label
            >Runtime 接入地址<input
              v-model.trim="d.runtime"
              autocomplete="off"
              placeholder="https://workers.example.com"
          /></label>
          <p>Worker 使用供给用户的 Access Key 接入。请在部署机器上单独保存凭据。</p>
        </template>
        <p v-else-if="!add">
          沿用 Runtime 的 Worker Group。每个 Runtime 仅装配一份内置声明。
        </p>
        <p v-if="add && !base?.declaration">
          仅取得样本，请先导入摘要以复用渠道，或手工新增渠道。
        </p>
      </template>
      <template v-else-if="step === 2">
        <p v-if="base?.declaration">已有渠道可直接在下一步选择。这里仅添加新渠道。</p>
        <fieldset v-for="(c, i) in d.channels" :key="i">
          <legend>渠道 {{ i + 1 }}</legend>
          <p v-if="!directory" role="alert">请先读取全局 API 渠道，再生成配置。</p>
          <label v-else
            >渠道来源<select
              :value="c.definitionId ?? ''"
              @change="chooseDefinition(i, $event)"
            >
              <option value="" disabled>选择全局 API 渠道</option>
              <option
                v-for="(def, id) in directory.apiProviders"
                :key="id"
                :disabled="def.protocol === 'seedance'"
                :value="id"
              >
                {{ def.displayName }} · {{ id }} · v{{ def.definitionRevision }}
              </option>
            </select></label
          >
          <small v-if="c.protocols"
            >仅采用模板内的全部文本路由。视频服务请使用受管内置 Host。</small
          >
          <small v-else-if="c.definitionId"
            >使用支持全局引用的新版本 Host。{{
              c.fixed ? "固定目标" : "由部署者核对本机地址"
            }}
            · {{ c.auth }}</small
          >
          <label
            >渠道 ID<input
              v-model.trim="c.id"
              :readonly="d.instances.some((p) => p.channel === c.id)"
              maxlength="64"
              autocomplete="off"
              @input="c.customId = true"
          /></label>
          <template v-if="c.protocols">
            <label v-for="(route, key) in c.protocols" :key="key">
              <template v-if="route"
                >{{ nativeName(key) }} · {{ authenticationLabel(route.authentication) }}
                <input
                  v-model.trim="route.endpoint"
                  :readonly="route.addressMode === 'fixed'"
                  @change="resetBindings(c.id)"
                />
                <small v-for="(m, id) in route.modelMapping" :key="id"
                  >{{ id }} → {{ m }}</small
                ></template
              >
            </label>
          </template>
          <label v-else
            >API 地址<input
              v-model.trim="c.endpoint"
              :readonly="c.fixed"
              autocomplete="off"
              placeholder="https://gateway.example.com/v1/messages"
              @change="resetBindings(c.id)"
          /></label>
          <p v-for="pair in c.definitionId ? c.pairs : []" :key="pair[0]">
            {{ pair[0] }} → {{ pair[1] }}
          </p>
          <button
            class="llm-text"
            :disabled="!!c.id && d.instances.some((p) => p.channel === c.id)"
            @click="
              d.channels.splice(i, 1);
              dirty = true;
            "
          >
            移除渠道
          </button>
        </fieldset>
        <button class="llm-button" @click="moreChannel">添加渠道</button>
      </template>
      <template v-else-if="step === 3">
        <small v-if="add"
          >仅新增账号。下载后将片段合并到
          {{ d.host }} 的原配置，校验并重启后生效。</small
        >
        <fieldset v-for="(p, i) in d.instances" :key="i">
          <legend>实例 {{ i + 1 }}</legend>
          <label
            >实例 ID<input
              v-model.trim="p.id"
              maxlength="64"
              autocomplete="off"
              @input="p.customId = true"
          /></label>
          <label
            >API 渠道<select
              :value="p.channel"
              @change="retarget(d, p, ($event.target as HTMLSelectElement).value, base)"
            >
              <option value="" disabled>请选择渠道</option>
              <option v-for="id in routes.keys()" :key="id">{{ id }}</option>
            </select></label
          >
          <p
            v-if="p.models.some((m) => !routes.get(p.channel)?.models.includes(m))"
            class="llm-warning"
          >
            渠道映射已经变化，请恢复映射或<button
              class="llm-text"
              @click="
                p.models = [];
                dirty = true;
              "
            >
              清空并重新选择模型
            </button>
          </p>
          <label v-if="p.confirmTarget" class="choice"
            ><input type="checkbox" @change="p.confirmTarget = false" /> 保留自定义
            ID，已核对 {{ p.channel }} 的目标和
            {{ keyRequired(routes.get(p.channel), p) ? pathFor(p.id) : "免认证方式" }}
          </label>
          <ProtocolModels
            v-if="routes.get(p.channel)?.scope && p.modelsByProtocol"
            :available="routes.get(p.channel)!.scope!"
            :model-value="p.modelsByProtocol"
            @update:model-value="
              selectCapabilities(p, $event);
              dirty = true;
            "
          />
          <InstanceFields
            v-model:usage="p.usage"
            v-model:count="p.count"
            v-model:models="p.models"
            :scope-selected="!!p.modelsByProtocol"
            :candidates="routes.get(p.channel)?.models ?? []"
          >
            <small v-if="keyRequired(routes.get(p.channel), p) && validId(p.id)"
              >主机凭据文件 · {{ pathFor(p.id) }}</small
            >
          </InstanceFields>
          <label v-if="d.deployment === 'remote' && !p.modelsByProtocol" class="choice"
            ><input v-model="p.awaitHealth" type="checkbox" />等待上游 /health
            就绪（仅限支持此检查的服务）</label
          >
          <button
            class="llm-text"
            @click="
              d.instances.splice(i, 1);
              dirty = true;
            "
          >
            移除实例
          </button>
        </fieldset>
        <button class="llm-button" @click="moreInstance()">添加实例</button>
      </template>
      <template v-else-if="result">
        <div class="gateway-tabs">
          <button
            v-for="t in ['配置摘要', 'JSON 配置', '部署说明']"
            :key="t"
            :aria-pressed="tab === t"
            @click="tab = t"
          >
            {{ t }}
          </button>
        </div>
        <template v-if="tab === '配置摘要'">
          <h3>{{ d.host }} · {{ add ? "增量片段" : "完整配置" }}</h3>
          <div>
            新增 {{ d.channels.length }} 个渠道 · {{ d.instances.length }} 个实例 ·
            {{ allModels.size }} 个实际模型 · 声明并发 {{ total }} ·
            {{ result.files.length }} 份凭据（上游
            {{
              result.files.filter((f) => f.startsWith("credentials/upstream-")).length
            }}
            份）
          </div>
          <div v-for="c in d.channels" :key="c.id">
            <b>{{ c.id }}</b>
            <div v-for="[id, name] in c.pairs" :key="id">
              {{ id }} → {{ name }} {{ catalog.includes(id) ? "" : " · 未登记" }}
            </div>
          </div>
          <fieldset v-for="p in d.instances" :key="p.id">
            <legend>{{ p.id }} · {{ p.count }} 份共享并发</legend>
            <b>{{ p.channel }} · {{ p.models.join("、") }}</b>
            <template
              v-if="p.modelsByProtocol && destinations.get(p.channel)?.protocols"
            >
              <code v-for="(ids, k) in p.modelsByProtocol" :key="k"
                >{{ nativeName(k) }} ·
                {{ destinations.get(p.channel)?.protocols?.[k]?.endpoint }} ·
                {{
                  authenticationLabel(
                    destinations.get(p.channel)?.protocols?.[k]?.authentication
                  )
                }}
                · {{ ids?.join("、") }}</code
              >
            </template>
            <code v-else-if="destinations.has(p.channel)"
              >{{ destinations.get(p.channel)!.endpoint }} ·
              {{ authenticationLabel(destinations.get(p.channel)!.auth) }}</code
            >
            <small v-else
              >复用主机已有配置，请在 {{ d.host }} 核对该渠道的目标和认证方式。</small
            >
            <code>{{
              keyRequired(routes.get(p.channel), p) ? pathFor(p.id) : "无需凭据"
            }}</code>
          </fieldset>
          <small v-if="[...allModels].some((m) => !catalog.includes(m))"
            >未在模型库中找到 ·
            {{ [...allModels].filter((m) => !catalog.includes(m)).join("、") }}</small
          >
          <small
            >同模型跨渠道时请核对使用条件。样本可能不完整，交付前核对主机身份、凭据路径及并发上限。</small
          >
        </template>
        <pre v-else-if="tab === 'JSON 配置'">{{ result.json }}</pre>
        <template v-else>
          <p v-if="add">
            只把新条目分别加入原 apiProviders 和
            providers，保留已有字段、凭据及身份。校验合并后的完整文件。
          </p>
          <p>以下文件相对配置文件放置。凭据文件仅授予运行账号读取权限。</p>
          <pre>{{
            [
              d.deployment === "remote" ? "worker.json" : "builtin.json",
              ...result.files
            ].join("\n")
          }}</pre>
          <p>用目标版本检查，再导出脱敏摘要。先停止接收、排空和停机，再替换并重启。</p>
          <pre
            >{{ result.check }}
{{ result.check }} --supply-summary &gt; supply-summary.json</pre
          >
          <template v-if="d.deployment === 'remote'">
            <p>将渠道摘要交给管理员核准，确认审批生效后启动 Host。</p>
            <pre>{{ result.check }} --channel-review</pre>
            <pre>java -jar llm-worker.jar --config worker.json</pre>
          </template>
          <template v-else
            >配置 Runtime 并按原部署方式启动
            <pre>
xa.mass.scenarios.llm.built-in-host-file: /etc/xa-mass/llm/builtin.json</pre
            >
          </template>
        </template>
        <small
          >文件可能包含私有地址，请妥善保管。{{
            add ? "片段不可覆盖原配置。" : ""
          }}</small
        >
      </template>
    </div>
    <template #footer
      ><small v-if="step === 3 && d.instances.some((p) => !p.models.length)"
        >请为每个账号至少选择一个供给模型。</small
      >
      <div v-else-if="step > 0 && problem" role="alert">{{ problem }}</div>
      <div class="detail-actions">
        <button class="llm-text" @click="close">取消</button>
        <button v-if="step" class="llm-button" @click="step--">上一步</button>
        <button
          v-if="step < 4"
          class="solid-action"
          :disabled="step > 0 && !!problem"
          @click="next"
        >
          下一步
        </button>
        <template v-if="result"
          ><button class="llm-button" @click="copy">复制 JSON</button
          ><button class="solid-action" @click="download">
            下载 {{ result.file }}
          </button></template
        >
      </div></template
    >
  </ElDrawer>
</template>
<style scoped>
.draft,
.draft fieldset,
.mode {
  display: grid;
  gap: 16px;
  overflow-wrap: anywhere;
}
.draft nav {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  border-bottom: 1px solid var(--rv-border);
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.draft nav span {
  padding: 8px 0;
}
.active {
  color: var(--rv-primary);
  box-shadow: inset 0 -2px currentColor;
}
.mode {
  border-radius: 12px;
  text-align: left;
  padding: 18px;
  border: 1px solid var(--rv-border);
  background: var(--rv-surface);
  color: var(--rv-text);
  grid-template-columns: 1fr auto;
  cursor: pointer;
}
.mode[aria-pressed="true"] {
  border-color: var(--rv-primary);
  color: var(--rv-primary);
  background: var(--rv-bg);
}
.mode span {
  grid-column: 1/-1;
  color: var(--rv-text-secondary);
}
pre {
  background: var(--rv-bg);
  border-radius: 8px;
  white-space: pre-wrap;
  padding: 14px;
  line-height: 1.65;
  min-width: 0;
  overflow-wrap: anywhere;
}
</style>
