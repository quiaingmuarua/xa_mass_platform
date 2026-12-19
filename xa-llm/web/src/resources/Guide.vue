<script setup lang="ts">
import { computed, ref, watch, inject, onMounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import type { ChatCatalog } from "../chat/source";
import CopyValue from "./CopyValue.vue";
import { useKeys, eligible } from "../consumption/keys";
import { demoKey } from "../preview/key";
import { chatSessionKey } from "../chat/session";
const props = defineProps<{ base: string; catalog: ChatCatalog }>();
const router = useRouter(),
  route = useRoute();
const session = inject(chatSessionKey)!;
const personal = !!inject(demoKey, null) || props.catalog.consumptionEnabled;
const { keys, choices, run, load, error, busy } = useKeys(props.base);
const keyId = ref("");
const key = computed(() => keys.value.find((k) => keyId.value === k.keyId));
const model = computed(() => {
  const target = route.query.model;
  if (typeof target === "string" && props.catalog.models.includes(target))
    return target;
  const k = key.value;
  return (
    (k && props.catalog.models.find((id) => eligible(k, choices.value, id))) ||
    props.catalog.defaultModel
  );
});
const makerOf = (id: string) => props.catalog.modelProviders?.[id] ?? "";
const maker = computed(() => makerOf(model.value));
const makers = computed(() => [...new Set(props.catalog.models.map(makerOf))]);
const makerModels = computed(() =>
  props.catalog.models.filter((id) => makerOf(id) === maker.value)
);
const codingOnly = computed(
  () => !props.catalog.playgroundModels.includes(model.value)
);
const aliases = computed(() => props.catalog.aliases?.[model.value] ?? []);
const clients = computed(() =>
  codingOnly.value
    ? ["Claude Code"]
    : ["Anthropic SDK", "cURL", "Claude Code", "Pi", "Claude Desktop"]
);
const clientNames: Record<string, string> = {
  sdk: "Anthropic SDK",
  http: "cURL",
  pi: "Pi",
  claude: "Claude Code",
  desktop: "Claude Desktop"
};
const client = ref("");
const native = ref(false);
const desktop = computed(() => client.value === "Claude Desktop");
const mappings = computed(() =>
  makerModels.value.flatMap((id) =>
    (props.catalog.desktopAliases?.[id] ?? []).map((name) => ({ name, id }))
  )
);
const mapped = computed(
  () =>
    desktop.value && !native.value && mappings.value.some((m) => m.id === model.value)
);
const url = computed(() =>
  mapped.value ? props.base + "/desktop/" + maker.value : props.base
);
const channel = computed(
  () => key.value && eligible(key.value, choices.value, model.value)
);
function reason(id: string) {
  if (!personal) return "";
  if (error.value) return error.value;
  if (busy.value) return "正在读取渠道授权…";
  if (!makerOf(id)) return "模型缺少厂商归属";
  if (!Object.keys(choices.value).length) return "暂无获准的模型渠道，请联系管理员";
  if (!keys.value.length) return "请先创建个人 Key";
  if (!key.value) return "请先选择本人有效的个人 Key";
  const assigned = key.value.assignments[makerOf(id)];
  if (!assigned) return "当前 Key 未分配该厂商";
  if (!Object.hasOwn(choices.value, assigned)) return "当前渠道不可用，请核对授权";
  return eligible(key.value, choices.value, id) ? "" : "所选渠道未提供此模型";
}
const unavailable = computed(() => reason(model.value));
watch(
  () => route.query.keyId,
  (v) => {
    keyId.value = typeof v === "string" ? v : "";
  },
  { immediate: true }
);
watch(
  [clients, () => route.query.client],
  ([list, id]) => {
    const intended = typeof id === "string" ? clientNames[id] : null;
    client.value = intended && list.includes(intended) ? intended : list[0];
  },
  { immediate: true }
);
watch(model, () => {
  native.value = false;
});
onMounted(() => {
  if (personal) void run(load);
});
function navigate(id: string, kind = client.value) {
  client.value = kind;
  const target = Object.keys(clientNames).find((k) => clientNames[k] === kind);
  void router.push({
    path: "/llm/guide",
    query: { model: id, client: target, keyId: key.value?.keyId }
  });
}
function pickKey(e: Event) {
  const id = (e.target as HTMLSelectElement).value;
  const pinned = model.value;
  keyId.value = id;
  void router.replace({
    path: "/llm/guide",
    query: { ...route.query, model: pinned, keyId: key.value?.keyId }
  });
}
function tryModel() {
  if (codingOnly.value || unavailable.value) return;
  const c = session.current.value;
  if (c.turns.length || c.draft || c.keyRevoked) session.create();
  session.current.value.model = model.value;
  session.current.value.keyId = key.value?.keyId;
  void router.push("/llm/playground");
}
const env = computed(() => (personal ? "XA_LLM_API_KEY" : "XA_MASS_API_KEY"));
const template = computed(() => {
  const url = props.base;
  const id = JSON.stringify(model.value);
  const payload = JSON.stringify({
    model: model.value,
    max_tokens: 128,
    messages: [{ role: "user", content: "你好" }]
  });
  switch (client.value) {
    case "cURL":
      return `curl -sS "${url}/v1/models" -H "Authorization: Bearer $XA_MASS_API_KEY"

curl -sS "${url}/v1/messages" \\
  -H "Authorization: Bearer $XA_MASS_API_KEY" \\
  -H "Content-Type: application/json" \\
  -H "anthropic-version: 2023-06-01" \\
  -d '${payload}'`;
    case "Claude Code":
      return `export ANTHROPIC_BASE_URL="${url}"
export ANTHROPIC_AUTH_TOKEN="$XA_MASS_API_KEY"
export ANTHROPIC_MODEL=${id}
claude`;
    case "Pi":
      return JSON.stringify(
        {
          providers: {
            "xa-llm": {
              baseUrl: url,
              api: "anthropic-messages",
              apiKey: "$XA_MASS_API_KEY",
              authHeader: true,
              models: [{ id: model.value }]
            }
          }
        },
        null,
        2
      );
    default:
      return `import os
from anthropic import Anthropic

client = Anthropic(
    base_url="${url}",
    auth_token=os.environ["XA_MASS_API_KEY"],
    max_retries=0,
)
request = dict(model=${id}, max_tokens=128,
               messages=[{"role": "user", "content": "你好"}])

# 两种方式任选一种
streaming = False
if streaming:
    with client.messages.stream(**request) as stream:
        for text in stream.text_stream:
            print(text, end="", flush=True)
else:
    print(client.messages.create(**request).content)`;
  }
});
const snippet = computed(() => template.value.replaceAll("XA_MASS_API_KEY", env.value));
</script>
<template>
  <section class="guide">
    <h2>接入 Anthropic Messages</h2>
    <p class="intro">
      选择客户端和实际模型，核对请求将使用的渠道。此页只生成接入说明。
    </p>
    <div class="gateway-tabs" role="group" aria-label="接入客户端">
      <button
        v-for="name in clients"
        :key="name"
        :aria-pressed="client === name"
        @click="navigate(model, name)"
      >
        {{ name }}
      </button>
    </div>
    <div v-if="!model" class="llm-empty">暂无已授权模型</div>
    <template v-else>
      <section class="setup">
        <div class="selectors">
          <label v-if="personal"
            >个人 Key<select
              aria-label="接入 Key"
              :value="key?.keyId ?? ''"
              @change="pickKey"
            >
              <option value="">选择个人 Key</option>
              <option v-for="item in keys" :key="item.keyId" :value="item.keyId">
                {{ item.name }} · {{ item.keyId.slice(0, 8) }}
              </option>
            </select></label
          >
          <label
            >模型厂商<select
              aria-label="接入厂商"
              :value="maker"
              @change="
                navigate(
                  catalog.models.find(
                    (id) => makerOf(id) === ($event.target as HTMLSelectElement).value
                  )!
                )
              "
            >
              <option v-for="m in makers" :key="m" :value="m">
                {{ catalog.providerDisplayNames?.[m] || m || "未登记" }}
              </option>
            </select></label
          >
          <label
            >实际模型<select
              :value="model"
              aria-label="接入模型"
              @change="navigate(($event.target as HTMLSelectElement).value)"
            >
              <option v-for="id in makerModels" :key="id" :value="id">{{ id }}</option>
            </select></label
          >
        </div>
        <div class="eligibility">
          <span v-if="unavailable">{{ unavailable }}</span>
          <template v-else
            ><span class="ok">具备调用资格</span>
            <span v-if="channel"
              >消费渠道 <strong>{{ choices[channel]?.displayName }}</strong>
              <code v-if="choices[channel]?.displayName !== channel">{{
                channel
              }}</code></span
            ></template
          >
          <span>{{ codingOnly ? "仅编码用途" : "通用 Messages" }}</span>
          <router-link v-if="personal" to="/llm/keys">管理个人 Key</router-link>
        </div>
      </section>
      <p v-if="codingOnly" class="llm-warning">
        此模型仅限符合资格的编码客户端使用。Desktop 路径不会授予编码权限。
      </p>
      <template v-if="desktop">
        <div class="desktop-heading">
          <h3>Desktop 兼容</h3>
          <label v-if="mappings.some((m) => m.id === model)"
            ><input v-model="native" type="checkbox" /> 使用已有 Native 配置</label
          >
        </div>
        <p v-if="!mapped && !native">
          所选模型没有已启用的兼容名称。下方提供 Native 入口，Desktop 可能过滤此模型。
        </p>
        <template v-if="mapped">
          <div class="alias-grid">
            <strong>客户端名称</strong><strong>实际模型</strong
            ><strong>当前资格</strong>
            <template v-for="item in mappings" :key="item.name">
              <code>{{ item.name }}</code
              ><button @click="navigate(item.id)">{{ item.id }}</button>
              <span>{{
                reason(item.id) ||
                (!catalog.playgroundModels.includes(item.id)
                  ? "仅编码客户端"
                  : "可接入")
              }}</span>
            </template>
          </div>
          <p class="llm-warning">
            非 Claude 目标为实验性兼容。选择器可能仅显示 Claude 名称，实际调用
            {{
              model
            }}。能力、上下文与费用取决于实际模型和渠道。管理员调整映射后请新建会话。
          </p>
        </template>
      </template>
      <div class="guide-fields">
        <div>
          Gateway Base URL · {{ mapped ? "Desktop" : "Native" }}
          <div>
            <code>{{ url }}</code
            ><CopyValue label="Base URL" :value="url" />
          </div>
        </div>
        <div>
          认证方式
          <div>Bearer</div>
        </div>
      </div>
      <p class="credential">
        <template v-if="personal"
          >请使用签发时保存的个人 API Key。平台登录密钥仅供登录和管理。</template
        >
        <template v-else>请使用自己的 XA Mass 消费密钥。</template>
        <template v-if="!desktop"
          >示例从环境变量 <code>{{ env }}</code> 读取密钥。</template
        >
      </p>
      <div v-if="unavailable" class="llm-empty">
        完成授权和 Key 分配后可查看接入步骤。
      </div>
      <template v-else-if="desktop">
        <ol>
          <li>
            打开 Developer → Configure Third-Party Inference，选择 Gateway 和 Static API
            key。
          </li>
          <li>
            填写上方 Base URL，保留完整路径。选择 Bearer 并输入已保存的个人消费凭据。
          </li>
          <li>留空手动模型清单，启用自动发现。Test connection 和辅助请求可能计费。</li>
          <li>保存并重启，使用新会话验证。通过使用情况核对实际模型和渠道。</li>
        </ol>
        <p v-if="!mapped && aliases.length" class="llm-warning">
          客户端别名 {{ aliases.join("、") }} 实际调用
          {{ model }}，按实际模型计费。选择器可能只显示 Claude 名称。
        </p>
      </template>
      <template v-else>
        <p v-if="client === 'Pi'">
          将示例合并到 <code>~/.pi/agent/models.json</code>，运行
          <code>pi --provider xa-llm --model {{ model }}</code
          >。这是配置参考，请核对本机版本和
          <a
            href="https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/models-configuration.md"
            target="_blank"
            rel="noreferrer"
            >Pi 配置说明</a
          >。
        </p>
        <p v-if="client === 'Claude Code'">
          在新的终端会话中按
          <a
            href="https://code.claude.com/docs/en/llm-gateway-connect"
            target="_blank"
            rel="noreferrer"
            >Claude Code 网关说明</a
          >设置环境。模型需支持工具调用，辅助请求也需要相应的模型授权。
        </p>
        <div class="snippet">
          <header>
            {{
              client === "Anthropic SDK"
                ? "Python · anthropic"
                : client === "Pi"
                  ? "JSON · models.json"
                  : "Bash"
            }}<CopyValue :value="snippet" label="代码" />
          </header>
          <pre><code>{{snippet}}</code></pre>
        </div>
      </template>
      <p v-if="!mapped && aliases.length">
        入口别名 {{ aliases.join("、") }} 解析为 {{ model }}。
      </p>
      <p v-if="!codingOnly">
        普通 Messages 调用无需 Session。连续请求可以通过 X-XA-Session-Id
        传入稳定会话标识。
      </p>
      <div class="next">
        <button
          v-if="!codingOnly"
          class="llm-button"
          :disabled="!!unavailable"
          @click="tryModel"
        >
          进入 Playground
        </button>
        <router-link :to="{ path: '/llm/usage', query: { model } }"
          >查看使用情况</router-link
        >
      </div>
      <details>
        <summary>常见问题</summary>
        <p>
          401 或 403 时检查消费密钥、项目和模型权限。模型未识别时，核对实际
          ID、别名及客户端限制。
        </p>
        <p>
          504 时核对执行截止和模型供给。413 时缩短输入。429
          时检查请求频率和在途容量。流中断时，先确认执行结果，避免重复提交计费。
        </p>
      </details>
    </template>
  </section>
</template>
<style scoped>
.guide {
  max-width: 960px;
  font-size: 14px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}
.guide h2 {
  font-size: 22px;
  letter-spacing: -0.5px;
}
.guide-fields {
  display: flex;
  gap: 16px 32px;
  flex-wrap: wrap;
  align-items: start;
  border-bottom: 1px solid var(--rv-border);
  padding: 18px 0;
}
.guide-fields > *,
.credential {
  color: var(--rv-text-secondary);
  font-size: 13px;
  max-width: 100%;
}
.guide-fields > div > div,
.guide-fields select {
  display: flex;
  align-items: center;
  color: var(--rv-text);
  min-height: 34px;
  gap: 5px;
  margin-top: 6px;
  max-width: 100%;
}
.guide-fields select {
  width: 280px;
  font-size: 14px;
}
.guide-fields code {
  user-select: all;
}
.guide .gateway-tabs {
  border-bottom: 1px solid var(--rv-border);
  margin: 12px 0 16px;
}
.guide .llm-warning {
  padding: 12px 16px;
}
.guide ol {
  padding-left: 22px;
}
.guide li {
  padding: 5px 0;
}
.snippet {
  color: var(--rv-text);
  background: color-mix(in srgb, var(--rv-bg) 64%, var(--rv-surface));
  border: 1px solid var(--rv-border-strong);
  border-radius: 10px;
  font-size: 13px;
}
.snippet header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 16px;
  border-bottom: 1px solid var(--rv-border);
  color: var(--rv-text-secondary);
}
pre {
  overflow: auto;
  padding: 16px 18px;
  margin: 0;
}
summary {
  cursor: pointer;
  font-weight: 600;
  padding-top: 20px;
}
.intro {
  color: var(--rv-text-secondary);
}
.setup {
  padding: 20px;
  border-radius: 14px;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
}
.selectors {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(210px, 100%), 1fr));
  gap: 16px;
}
.selectors label {
  display: grid;
  gap: 6px;
  min-width: 0;
  font-size: 13px;
  color: var(--rv-text-secondary);
}
.selectors select {
  font: inherit;
  font-size: 14px;
  color: var(--rv-text);
  background: var(--rv-surface);
  padding: 9px;
  border-radius: 8px;
  border: 1px solid var(--rv-border);
  min-width: 0;
  max-width: 100%;
}
.eligibility,
.next,
.desktop-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px 22px;
}
.eligibility {
  font-size: 13px;
  margin-top: 18px;
}
.next {
  margin: 16px 0;
}
.ok,
.alias-grid button,
.guide a {
  color: var(--el-color-primary);
}
.eligibility a,
.desktop-heading label {
  margin-left: auto;
}
.alias-grid {
  display: grid;
  grid-template-columns: 1.1fr 1fr 1fr;
  background: var(--rv-surface);
  border-radius: 10px;
  border: 1px solid var(--rv-border);
  font-size: 13px;
}
.alias-grid > * {
  text-align: left;
  min-width: 0;
  padding: 12px;
  overflow-wrap: anywhere;
}
.alias-grid button {
  border: 0;
  background: transparent;
  font: inherit;
  cursor: pointer;
}
.alias-grid button:hover {
  text-decoration: underline;
}
.alias-grid strong {
  background: var(--rv-bg);
  font-weight: 500;
  color: var(--rv-text-secondary);
}
@media (max-width: 540px) {
  .setup {
    padding: 14px;
  }
  .alias-grid > * {
    padding: 8px 6px;
  }
  .guide .gateway-tabs {
    flex-wrap: wrap;
  }
  .eligibility a {
    margin-left: 0;
  }
}
</style>
