<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { Link, VideoPlay } from "@element-plus/icons-vue";
import type { Client, GuideModel } from "../consumption/access";
import CopyValue from "../shared/CopyValue.vue";
import { claudeConfig, discovery, messagesExample, piConfig } from "./integration";
const props = defineProps<{
  base: string;
  env: string;
  client: Client;
  models: GuideModel[];
  target: string;
  mapped: boolean;
  busy: boolean;
  preview: boolean;
}>();
defineEmits<{ play: [id: string] }>();
const pi = computed(() => props.client === "pi");
const desktop = computed(() => props.client === "desktop");
const code = computed(() => props.client === "claude");
const sdk = computed(() => props.client === "sdk");
const fragment = ref(false);
const stream = ref(false);
const session = ref(false);
const pick = ref("");
const model = computed(() => props.models.find((m) => m.id === pick.value));
watch(
  () => [props.models, props.target] as const,
  ([models, focus], prior) => {
    if (prior?.[1] === focus && models.some((m) => m.id === pick.value)) return;
    pick.value =
      models.find((m) => m.id === focus)?.id ??
      (models.length === 1 ? models[0].id : "");
  },
  { immediate: true }
);
const targeted = computed(() => !desktop.value && !pi.value && !!model.value);
const title = computed(() => {
  if (pi.value) return fragment.value ? "providers 对象片段" : "models.json";
  if (code.value)
    return targeted.value
      ? "用 " + model.value!.name + " 启动 Claude Code"
      : "Claude Code · 自动发现";
  return (
    (sdk.value ? "Python" : "cURL") +
    (targeted.value ? (stream.value ? " · 流式调用" : " · JSON 调用") : " · 列出模型")
  );
});
const setup = computed(() => {
  const { base, env, models } = props;
  if (pi.value) return piConfig(base, env, models, fragment.value);
  if (code.value) return claudeConfig(base, env, model.value?.id);
  if (model.value)
    return messagesExample(
      base,
      env,
      sdk.value,
      model.value.id,
      stream.value,
      session.value
    );
  return discovery(base, env, sdk.value);
});
const personal = computed(() => props.env === "XA_LLM_API_KEY");
</script>
<template>
  <div class="instructions">
    <div v-if="desktop" class="base">
      <label
        ><Link />Base URL · {{ mapped ? "客户端兼容" : "原生 API" }} · Anthropic
        Messages</label
      >
      <div>
        <code>{{ base }}</code
        ><CopyValue :value="base" label="Base URL" :caption="desktop" />
      </div>
    </div>
    <p class="credential">
      <template v-if="preview">本地示例，请勿向预览地址发送真实凭据。</template>
      <template v-else-if="personal"
        >请使用签发时已保存的个人 Key。明文无法回读，平台登录凭据不能代替它。</template
      >
      <template v-else>请先启用个人 API Key，登录凭据仅供工作台使用。</template>
      <template v-if="!preview && base.startsWith('http://127.0.0.1:')">
        此地址仅供本机开发，远程客户端请使用部署提供的 HTTPS 地址。
      </template>
      <template v-if="!desktop">
        在本机设置环境变量 <code>{{ env }}</code
        >，下方配置会从中读取凭据。</template
      >
    </p>
    <template v-if="desktop">
      <ol>
        <li>
          在 Claude Desktop 的 Developer → Configure Third-Party Inference 中选择
          Gateway 和 Static API key。
        </li>
        <li>
          粘贴完整 Base URL，选择 Bearer，并填写已保存的{{
            personal ? "个人 Key" : "消费凭据"
          }}。
        </li>
        <li>留空手动模型清单，保存后重启，在新会话中确认发现的模型。</li>
      </ol>
      <div v-if="!mapped" class="caution">
        Claude Desktop 可能按名称过滤原生 API 返回的模型。<template
          v-for="m in models"
          :key="m.id"
        >
          <p v-if="m.aliases.length">
            入口别名 {{ m.aliases.join("、") }} 实际调用 {{ m.id }}。
          </p>
        </template>
      </div>
      <p class="caution">
        非 Claude
        目标为实验性兼容。请按实际模型核对能力、费用和输入去向。映射调整后请新建会话。Test
        connection 及辅助请求可能计费。
      </p>
    </template>
    <template v-else>
      <template v-if="pi">
        <div class="choices">
          <b>包含 {{ models.length }} 个模型</b>
          <button :aria-pressed="!fragment" @click="fragment = false">完整配置</button>
          <button :aria-pressed="fragment" @click="fragment = true">仅 Provider</button>
        </div>
        <p>
          将{{
            fragment ? "下方对象中的 xa-llm 条目合入现有 providers" : "配置保存至"
          }}
          <code>~/.pi/agent/models.json</code>。保留已有服务，模型范围变化后请重新生成。
        </p>
      </template>
      <template v-else>
        <label v-if="!target">
          {{ code ? "启动模型" : "调用模型" }}
          <select v-model="pick" aria-label="接入模型">
            <option value="">{{ code ? "自动发现" : "只查询模型列表" }}</option>
            <option v-for="m in models" :key="m.id" :value="m.id">
              {{ m.name }} · {{ m.id }}
            </option>
          </select>
        </label>
        <div v-if="targeted && !code" class="choices">
          <button :aria-pressed="!stream" @click="stream = false">JSON</button>
          <button :aria-pressed="stream" @click="stream = true">Streaming</button>
          <label><input v-model="session" type="checkbox" />使用 Session</label>
        </div>
        <p v-if="targeted && session && !code">
          先设置稳定的 <code>XA_SESSION_ID</code>，普通调用无需 Session。
        </p>
        <p v-if="code && !targeted">
          启动后输入
          <code>/model</code>
          查看候选。自动发现可能缺少编码会话标识，指定模型可直接启动。
        </p>
        <p v-else-if="!targeted">查询模型列表不会发起推理。</p>
        <small v-if="code || targeted"
          >在本机执行可能产生费用，包括客户端辅助请求。工作台不会自动执行命令。</small
        >
      </template>
      <div class="snippet">
        <header>
          {{ title
          }}<CopyValue
            :key="setup"
            :value="setup"
            :label="code ? '启动命令' : targeted ? '调用示例' : '配置'"
            caption
          />
        </header>
        <pre><code>{{setup}}</code></pre>
      </div>
      <p v-if="pi">
        启动 Pi 后使用 <code>/model</code> 选择模型。<a
          href="https://docs.pi.dev/latest/models-configuration"
          target="_blank"
          rel="noreferrer"
          >Pi 配置说明 ↗</a
        >
      </p>
      <p v-if="model?.coding" class="caution">
        仅编码用途，请在新会话中使用支持的客户端。请勿将上游模型名称替换到这份配置中。
      </p>
      <details class="base">
        <summary>网关地址{{ targeted ? "与模型发现" : "" }}</summary>
        <div>
          <code>{{ base }}</code
          ><CopyValue :value="base" label="Base URL" caption />
        </div>
        <template v-if="targeted">
          <p>发现结果取决于客户端身份，列表可能不包含仅编码模型。</p>
          <pre><code>{{code?claudeConfig(base,env):discovery(base,env,sdk)}}</code></pre>
        </template>
      </details>
    </template>
    <div v-if="(pi || desktop) && !target" class="choices">
      <label
        >试用模型<select v-model="pick" aria-label="接入模型">
          <option disabled value="">选择一个模型</option>
          <option v-for="m in models" :key="m.id" :value="m.id">{{ m.name }}</option>
        </select></label
      >
    </div>
    <button
      v-if="model && !model.coding"
      class="llm-button"
      :disabled="busy"
      @click="$emit('play', model.id)"
    >
      <VideoPlay />进入 Playground
    </button>
    <div class="footer">
      <router-link :to="{ path: '/llm/usage', query: { model: model?.id } }"
        >查看使用情况 →</router-link
      >
    </div>
    <details>
      <summary>常见问题</summary>
      <p>
        401 或 403 时检查登录凭据、个人 Key、渠道分配和模型用途。模型未列出时，核对实际
        ID、入口别名及客户端筛选条件。
      </p>
      <p>
        413 时缩短输入，429 时检查频率和在途容量，504
        时核对绑定与执行截止。流中断后，先检查使用情况，避免重复计费。
      </p>
    </details>
  </div>
</template>
<style scoped>
.instructions {
  display: grid;
  gap: 14px;
  grid-template-columns: minmax(0, 1fr);
  min-width: 0;
}
p,
ol {
  margin: 0;
  color: var(--rv-text-secondary);
  font-size: 13px;
  line-height: 1.75;
}
ol {
  padding-left: 20px;
}
li + li {
  margin-top: 8px;
}
a {
  color: var(--rv-primary);
  text-decoration: none;
}
code {
  font-size: 12px;
  color: var(--rv-text);
  overflow-wrap: anywhere;
}
.snippet,
.base {
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  overflow: hidden;
}
.base {
  padding: 12px 14px;
  background: var(--rv-bg);
}
.base label {
  color: var(--rv-text-secondary);
  font-size: 12px;
  display: flex;
  gap: 5px;
  align-items: center;
}
.base > div,
header,
.choices {
  display: flex;
  align-items: center;
  gap: 9px;
}
.base > div,
header {
  justify-content: space-between;
}
.base > div {
  margin-top: 3px;
}
svg {
  width: 15px;
}
header {
  flex-wrap: wrap;
  padding: 8px 14px;
  font-size: 13px;
  background: var(--rv-bg);
  font-weight: 600;
}
pre {
  margin: 0;
  padding: 14px;
  max-height: 292px;
  overflow: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 12px;
  line-height: 1.7;
}
.caution {
  background: var(--rv-bg);
  border-left: 3px solid var(--rv-border);
  padding: 10px 14px;
  color: var(--rv-text-secondary);
  font-size: 13px;
}
details {
  border-top: 1px solid var(--rv-border);
  padding-top: 14px;
}
summary {
  cursor: pointer;
  font-weight: 500;
}
details p {
  margin-top: 6px;
}
select {
  display: block;
  width: 100%;
  padding: 8px;
  color: inherit;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  margin-top: 6px;
}
.choices {
  flex-wrap: wrap;
  font-size: 13px;
}
.choices b {
  margin-right: auto;
}
.choices button {
  padding: 5px 9px;
  background: none;
  border: 0;
  color: var(--rv-text-secondary);
  border-radius: 6px;
  cursor: pointer;
}
.choices button[aria-pressed="true"] {
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
}
.instructions .llm-button {
  justify-self: start;
}
small {
  color: var(--rv-text-secondary);
}
.footer {
  font-size: 13px;
}
</style>
