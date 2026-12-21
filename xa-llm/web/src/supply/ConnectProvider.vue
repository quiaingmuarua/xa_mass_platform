<script setup lang="ts">
import { computed, ref, shallowRef, reactive, inject, watch } from "vue";
import { ElDrawer } from "element-plus";
import { useRouter } from "vue-router";
import { useJourney } from "../shared/journey";
import { resourceLink } from "../pages";
import { llmIdentity } from "../identity";
import { demoKey } from "../preview/key";
import {
  grants,
  useKeys,
  eligible,
  requestedAssignments,
  type KeySeed
} from "../consumption/keys";
import { presets, type Preset } from "./references";
import { label, type Start } from "./onboarding";
import { sameMapping, type Directory } from "./definitions";
import { states, type Management, type EditSupply } from "./managed";
import type { Model } from "../shared/observations";
import ServicePicker from "./ServicePicker.vue";
import RegisterService, { type ServiceDraft } from "./RegisterService.vue";
import SupplyEditor, { type AccountDraft } from "./SupplyEditor.vue";
const props = defineProps<{
  directory: Directory;
  view: Management;
  start: Start;
  base: string;
  catalog: Model[];
  personal: boolean;
}>();
const emit = defineEmits<{
  close: [];
  refresh: [];
  changed: [Directory];
  updated: [Management];
  issue: [KeySeed];
  file: [string];
}>();
const router = useRouter();
const demo = inject(demoKey, null);
const { busy, error, keys, choices, request, load, run } = useKeys(props.base);
const stage = ref<"pick" | "register" | "status" | "link" | "account">("pick");
const target = shallowRef<{ local?: string; definition?: string; preset?: Preset }>({});
const picker = reactive({ query: "", top: 0 });
const drafts = new Map<string, ServiceDraft>();
const accounts = new Map<string, AccountDraft>();
const selected = new Map<string, string[]>();
const draftId = computed(() =>
  JSON.stringify([target.value.preset?.id, target.value.local, target.value.definition])
);
const action = shallowRef<EditSupply>();
const channel = ref("");
const id = ref("");
const route = computed(() => props.view.apiProviders[channel.value]);
const defId = computed(() => route.value?.definitionId);
const def = computed(() =>
  defId.value ? props.directory.apiProviders[defId.value] : undefined
);
const instance = computed(() => props.view.providers[id.value]);
const name = computed(() => label(def.value?.displayName, channel.value));
const candidates = computed(() =>
  Object.keys(route.value.modelMapping).filter(
    (m) => !props.personal || (def.value && Object.hasOwn(def.value.modelMapping, m))
  )
);
const versionDiff = computed(
  () => !!def.value && route.value.definitionRevision !== def.value.definitionRevision
);
const seed = computed(() => ({
  channel: defId.value ?? "",
  models: instance.value?.models ?? []
}));
const canIssue = computed(
  () => Object.keys(requestedAssignments(seed.value, choices.value)).length > 0
);
const matches = computed(() =>
  keys.value.flatMap((key) => {
    const offered = seed.value.models.filter(
      (m) => eligible(key, choices.value, m) === defId.value
    );
    const byMaker = new Map<string, string>();
    for (const model of offered) {
      const maker = choices.value[defId.value!]?.models[model];
      if (maker && !byMaker.has(maker)) byMaker.set(maker, model);
    }
    return byMaker.size ? [{ key, byMaker }] : [];
  })
);
const journey = useJourney();
const models = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
const linkOptions = computed(() =>
  Object.entries(props.directory.apiProviders).filter(
    ([, d]) =>
      d.endpoint === route.value.endpoint &&
      d.authentication === route.value.authentication &&
      sameMapping(d.modelMapping, route.value.modelMapping)
  )
);
function pick() {
  stage.value = "pick";
  action.value = undefined;
  channel.value = "";
  target.value = {};
  id.value = "";
}
function register(opts: typeof target.value) {
  target.value = opts;
  stage.value = "register";
}
function local(key: string) {
  channel.value = key;
  const c = route.value;
  if (props.personal && !c.definitionId) {
    stage.value = "link";
    return;
  }
  if (
    props.personal &&
    c.definitionId &&
    def.value &&
    candidates.value.some((m) => !props.directory.actualModels[m]?.modelProvider)
  ) {
    register({ local: key, definition: c.definitionId });
    return;
  }
  stage.value = "account";
}
function global(id: string) {
  const installed = Object.entries(props.view.apiProviders).filter(
    ([, c]) => c.definitionId === id
  );
  if (installed.length === 1) local(installed[0][0]);
  else if (!installed.length) register({ definition: id });
  else pick();
}
if (props.start.channel) local(props.start.channel);
else if (props.start.definition) global(props.start.definition);
function saved(v: Management, key: string, kind: string, models: string[] = []) {
  emit("updated", v);
  if (kind === "channels") {
    drafts.delete(draftId.value);
    if (models.length) selected.set(key, models);
    channel.value = key;
    stage.value = "account";
    return;
  }
  id.value = key;
  action.value = undefined;
  stage.value = "status";
}
const verified = ref<boolean>();
function anotherAccount() {
  accounts.delete(channel.value);
  selected.delete(channel.value);
  verified.value = undefined;
  id.value = "";
  local(channel.value);
}
const grantPath =
  "/consumption/grants/" + encodeURIComponent(llmIdentity.requireCurrent().userId);
const granted = ref<boolean>();
function refresh() {
  granted.value = undefined;
  void run(async () => {
    const current = grants.parse(await request(grantPath));
    await load();
    granted.value = current.channels.includes(defId.value!);
  });
}
watch(
  stage,
  () => {
    if (stage.value === "status" && props.personal && defId.value) refresh();
  },
  { flush: "post" }
);
function grant() {
  void run(async () => {
    const current = grants.parse(await request(grantPath));
    const key = defId.value!;
    if (!current.channels.includes(key)) {
      if (
        !confirm(
          [
            "为本人 " + llmIdentity.requireCurrent().userId + " 新增渠道授权？",
            "已授权：" + (current.channels.join("、") || "无"),
            "新增：" + label(def.value?.displayName, key),
            "覆盖该渠道下本人获准使用的全部模型，已有 Key 的对应分配也可能重新生效。"
          ].join("\n")
        )
      )
        return;
      grants.parse(
        await request(grantPath, {
          revision: current.revision,
          channels: [...current.channels, key]
        })
      );
    }
    await load();
    granted.value = true;
  });
}
function details(tab: "instances" | "channels") {
  void router.push(
    resourceLink(tab, props.view.hostKey, tab === "channels" ? channel.value : id.value)
  );
  emit("close");
}
</script>
<template>
  <ServicePicker
    v-if="stage === 'pick'"
    :memory="picker"
    :view="view"
    :directory="directory"
    :model="start.model"
    @remember="Object.assign(picker, $event)"
    @create="register({ preset: $event })"
    @local="local"
    @global="global"
    @file="emit('file', $event)"
    @close="emit('close')"
  />
  <RegisterService
    v-else-if="stage === 'register'"
    v-bind="target"
    :draft="drafts.get(draftId)"
    :base="base"
    :view="view"
    :directory="directory"
    :model="start.model"
    :catalog="catalog"
    :personal="personal"
    @changed="emit('changed', $event)"
    @ready="(v, key, models) => saved(v, key, 'channels', models)"
    @back="
      (draft) => {
        drafts.set(draftId, draft);
        pick();
      }
    "
    @close="emit('close')"
    @refresh="emit('refresh')"
  />
  <SupplyEditor
    v-else-if="action || (stage === 'account' && candidates.length)"
    :key="action?.action ?? 'create'"
    :base="base"
    :view="view"
    :directory="directory"
    :catalog="catalog"
    :edit="action ?? { action: 'create', channel }"
    :adding="
      action
        ? undefined
        : {
            name,
            model: start.model,
            models: selected.get(channel),
            draft: accounts.get(channel),
            candidates,
            usage: presets.find(
              (p) => p.endpoint === route.endpoint && p.auth === route.authentication
            )?.usage
          }
    "
    :back="!action"
    guided
    :version-diff="versionDiff"
    :definition-link="
      defId ? resourceLink('api-providers', undefined, defId) : undefined
    "
    @saved="saved"
    @previous="
      (draft) => {
        accounts.set(channel, draft);
        pick();
      }
    "
    @verified="verified = $event"
    @close="action ? (action = undefined) : emit('close')"
    @refresh="emit('refresh')"
  />
  <ElDrawer
    v-else
    :model-value="true"
    class="xa-detail"
    size="min(590px,100%)"
    :title="
      stage !== 'status'
        ? '核对渠道'
        : instance?.state === 'enabled'
          ? '账号已启用'
          : instance?.state === 'disabled'
            ? '已保存，等待启用'
            : '接入进度'
    "
    :before-close="() => emit('close')"
  >
    <div class="llm connect-form">
      <div class="connect-crumb">
        {{ demo ? "本地模拟 · " : "" }}{{ view.hostKey }} / {{ name }}
      </div>
      <template v-if="stage === 'link'">
        <p>
          此本机渠道尚未关联全局定义。个人 Key
          需要全局渠道资格，关联前请停用并排空相关实例。
        </p>
        <button
          v-for="[k, d] in linkOptions"
          :key="k"
          class="llm-button"
          @click="register({ local: channel, definition: k })"
        >
          核对并关联 {{ label(d.displayName, k) }}
        </button>
        <button class="solid-action" @click="register({ local: channel })">
          登记为新全局渠道并关联
        </button>
        <button class="llm-text" @click="pick">返回服务选择</button>
      </template>
      <template v-else-if="stage === 'status' && instance">
        <section class="connect-block">
          <strong>{{ name }} · {{ states[instance.state] }}</strong>
          <small>{{ id }} · {{ instance.models.length }} 个模型</small>
          <span
            >✓ 已保存账号 · 共享预算 {{ instance.maxParallel }} · 已安装
            {{ instance.installedWorkers }} 条执行路由</span
          >
          <details>
            <summary>查看目标与验证状态</summary>
            <span
              >✓ 已引用 {{ defId || "本机渠道" }}
              <template v-if="versionDiff"> · 与全局定义版本不同</template></span
            >
            <code>{{ route.endpoint }}</code>
            <small
              >上游验证 ·
              {{
                verified == null ? "未在本次流程验证" : verified ? "通过" : "未通过"
              }}。安装路由无法证明当前空闲或真实请求已成功。</small
            >
          </details>
          <div v-if="instance.state === 'disabled'" class="connect-row">
            <button
              v-if="
                instance.models.some(
                  (m) => models.get(m)?.allowed && !models.get(m)?.codingOnly
                )
              "
              class="llm-button"
              @click="action = { action: 'verify', id }"
            >
              验证上游（可选，可能计费）
            </button>
            <button class="solid-action" @click="action = { action: 'enable', id }">
              启用实例
            </button>
          </div>
          <button class="llm-text" @click="details('instances')">
            查看实例与运行观察 →
          </button>
        </section>
        <p v-if="instance.state === 'failed'" class="llm-warning">
          执行路由安装失败，请查看实例状态并核对配置。
        </p>
        <p v-else-if="!instance.models.some((m) => models.has(m))">
          已保留供给。请在部署目录上架对应模型。
        </p>
        <p v-else-if="!instance.models.some((m) => models.get(m)?.allowed)">
          本人暂无这些模型的使用资格，请联系管理员。
        </p>
        <details :open="instance.state !== 'enabled'">
          <summary>模型服务与上架条件</summary>
          <div v-for="m in instance.models" :key="m" class="connect-row">
            <b>{{ m }}</b
            ><small
              >{{
                !models.has(m)
                  ? "未上架 · 核对部署目录并重启"
                  : !models.get(m)?.allowed
                    ? "本人未获准，联系管理员"
                    : !directory.actualModels[m]?.modelProvider && personal
                      ? "请在实际模型中补齐厂商"
                      : models.get(m)?.codingOnly
                        ? "仅编码 · 请使用 Claude Code"
                        : "已上架 · 通用"
              }}{{
                def && !Object.hasOwn(def.modelMapping, m) ? " · 最新渠道已不支持" : ""
              }}</small
            >
          </div>
          <small
            v-if="
              !instance.models.some(
                (m) => models.get(m)?.allowed && !models.get(m)?.codingOnly
              )
            "
            >没有本人可验证的普通模型。仅编码模型需要通过合规编码客户端验收。</small
          >
        </details>
        <template
          v-if="
            personal &&
            defId &&
            instance.state === 'enabled' &&
            instance.models.some((m) => models.get(m)?.allowed)
          "
        >
          <h3>个人消费</h3>
          <p v-if="error" role="alert" class="llm-warning">
            {{ error }} <button class="llm-text" @click="refresh">刷新核对</button>
          </p>
          <small v-else-if="busy || granted === undefined">正在核对授权…</small>
          <template v-else-if="!granted">
            <span>本人尚未获得 {{ defId }} 的渠道授权。</span
            ><button class="solid-action" :disabled="busy" @click="grant">
              为本人授权
            </button>
          </template>
          <template v-else>
            <span>✓ 本人已获渠道授权 · {{ matches.length }} 把 Key 可用于所选模型</span>
            <template v-for="{ key, byMaker } in matches" :key="key.keyId">
              <div v-for="[maker, model] in byMaker" :key="maker" class="connect-row">
                <button
                  v-if="!models.get(model)?.codingOnly"
                  class="solid-action"
                  @click="journey.play({ model, keyId: key.keyId, channel: defId })"
                >
                  试用 {{ model }}
                </button>
                <router-link
                  :to="{
                    path: '/llm/guide',
                    query: {
                      keyId: key.keyId,
                      maker,
                      client: models.get(model)?.codingOnly ? 'claude' : undefined
                    }
                  }"
                  >{{ key.name }} · {{ maker }} → 接入指南</router-link
                >
              </div></template
            >
            <button
              v-if="canIssue"
              :class="matches.length ? 'llm-button' : 'solid-action'"
              @click="emit('issue', seed)"
            >
              为此服务创建个人 API Key
            </button>
            <small v-else>尚无可分配模型，请核对上架、厂商归属及模型授权。</small>
          </template>
        </template>
        <router-link v-if="instance.enabled" :to="{ path: '/llm/usage' }"
          >查看 Usage 核对实际调用 →</router-link
        >
      </template>
      <template v-else
        >当前引用与全局渠道没有共同支持的模型，请核对定义版本。<button
          class="llm-button"
          @click="details('channels')"
        >
          查看渠道
        </button></template
      >
    </div>
    <template v-if="stage === 'status' && instance?.state === 'enabled'" #footer>
      <div class="detail-actions">
        <button class="llm-button" :disabled="busy" @click="anotherAccount">
          继续添加账号
        </button>
        <button class="solid-action" @click="emit('close')">完成</button>
      </div>
    </template>
  </ElDrawer>
</template>
