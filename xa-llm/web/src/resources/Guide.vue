<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import type { ChatCatalog } from "../chat/source";
import CopyValue from "./CopyValue.vue";
const props = defineProps<{ base: string; catalog: ChatCatalog }>();
const router = useRouter(),
  route = useRoute();
const model = computed(() => {
  const value = route.query.model;
  return typeof value === "string" && props.catalog.models.includes(value)
    ? value
    : props.catalog.defaultModel;
});
const codingOnly = computed(
  () => !props.catalog.playgroundModels.includes(model.value)
);
const aliases = computed(() => props.catalog.aliases?.[model.value] ?? []);
const clients = computed(() =>
  codingOnly.value
    ? ["Claude Code"]
    : ["Anthropic SDK", "cURL", "Claude Code", "Pi", "Claude Desktop"]
);
const client = ref(route.query.client === "claude" ? "Claude Code" : clients.value[0]);
watch(clients, (v) => {
  if (!v.includes(client.value)) client.value = v[0];
});
function choose(e: Event) {
  void router.push({
    path: "/llm/guide",
    query: { model: (e.target as HTMLSelectElement).value }
  });
}
const snippet = computed(() => {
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
</script>
<template>
  <section class="guide">
    <h2>接入 Anthropic Messages</h2>
    <div class="guide-fields">
      <label
        >模型<select :value="model" aria-label="接入模型" @change="choose">
          <option v-for="id in catalog.models" :key="id" :value="id">{{ id }}</option>
        </select></label
      >
      <div>
        Base URL
        <div>
          <code>{{ base }}</code
          ><CopyValue :value="base" label="Base URL" />
        </div>
      </div>
      <div>
        认证方式
        <div>Bearer</div>
      </div>
    </div>
    <div v-if="!model" class="llm-empty">暂无已授权模型</div>
    <template v-else>
      <p class="credential">
        <template v-if="catalog.consumptionEnabled"
          >使用 <router-link to="/llm/keys">个人 API Key</router-link> 作为
          Bearer。平台登录密钥不能调用模型。请在分配的渠道下确认该模型可用。</template
        >
        <template v-else>请使用自己的 XA Mass 消费密钥。</template>命令和代码从环境变量
        <code>XA_MASS_API_KEY</code> 读取密钥。
      </p>
      <p v-if="codingOnly" class="llm-warning">此模型仅限获授权的编码客户端使用。</p>
      <div class="gateway-tabs" role="group" aria-label="接入客户端">
        <button
          v-for="name in clients"
          :key="name"
          :aria-pressed="client === name"
          @click="client = name"
        >
          {{ name }}
        </button>
      </div>
      <template v-if="client === 'Claude Desktop'">
        <ol>
          <li>在第三方推理设置中选择 Gateway，Credential kind 选 Static API key。</li>
          <li>将上方地址填入 Gateway base URL，使用 Bearer 和本人的消费密钥。</li>
          <li>开启模型发现，模型列表留空。Test connection 和辅助请求可能产生费用。</li>
        </ol>
        <p v-if="aliases.length" class="llm-warning">
          客户端别名 {{ aliases.join("、") }} 实际调用
          {{ model }}，按实际模型计费。模型选择器可能只显示 Claude 名称。
        </p>
        <p v-else>
          未配置兼容别名，Desktop 可能过滤此模型。请以实际发现和连接结果为准。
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
      <p v-if="aliases.length">
        入口别名 {{ aliases.join("、") }} 解析为 {{ model }}。
      </p>
      <p v-if="!codingOnly">
        普通 Messages 调用无需 Session。连续请求可以通过 X-XA-Session-Id
        传入稳定会话标识。
      </p>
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
</style>
