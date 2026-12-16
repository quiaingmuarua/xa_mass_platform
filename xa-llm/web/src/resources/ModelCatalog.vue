<script setup lang="ts">
import { computed, ref } from "vue";
import { ChatLineRound, Document } from "@element-plus/icons-vue";
import { ElDrawer } from "element-plus";
import "element-plus/es/components/drawer/style/css";
import type { ChatCatalog } from "../chat/source";
import type { Configuration } from "../shared/observations";

const props = defineProps<{ catalog: ChatCatalog; config?: Configuration }>();
defineEmits<{ use: [model: string] }>();
const base = window.location.origin + "/api/v1/llm";
const example = ref("");
const models = computed(() => {
  const grants = new Set(props.catalog.models);
  const playground = new Set(props.catalog.playgroundModels);
  const settings = new Map(props.config?.models.map((m) => [m.modelId, m]));
  return (props.config ? [...settings.keys()] : props.catalog.models).map((id) => ({
    id,
    aliases: settings.get(id)?.aliases ?? props.catalog.aliases?.[id],
    allowed: grants.has(id),
    playground: playground.has(id),
    restricted: settings.get(id)?.restricted,
    codingOnly: settings.get(id)?.codingOnly ?? !playground.has(id)
  }));
});
</script>
<template>
  <section class="llm-panel catalog" aria-label="模型接入">
    <header class="llm-section">
      <h2>
        模型接入 <span class="llm-badge">{{ models.length }}</span>
      </h2>
      <span class="llm-muted">Anthropic Messages</span>
    </header>
    <table v-if="models.length" class="resource-table">
      <thead>
        <tr>
          <th>模型 ID</th>
          <th v-if="config">访问范围</th>
          <th>允许的客户端</th>
          <th>操作</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="model in models" :key="model.id">
          <td>
            <strong>{{ model.id }}</strong>
            <span v-if="model.id === catalog.defaultModel" class="llm-badge primary"
              >默认</span
            >
            <small v-if="model.aliases?.length" class="aliases">
              客户端别名 {{ model.aliases.join(" · ") }}
            </small>
          </td>
          <td v-if="config" class="policy">
            {{ model.restricted ? "指定用户" : "项目授权" }}
          </td>
          <td class="policy">
            {{ model.codingOnly ? "仅编码客户端" : "标准 Messages" }}
          </td>
          <td class="actions">
            <span v-if="!model.allowed" class="llm-muted">未授权</span>
            <button v-else @click="example = model.id"><Document />接入示例</button>
            <button
              v-if="model.playground && model.allowed"
              class="primary-action"
              @click="$emit('use', model.id)"
            >
              <ChatLineRound />使用
            </button>
          </td>
        </tr>
      </tbody>
    </table>
    <div v-else class="llm-empty">暂无已授权模型</div>
    <el-drawer
      :model-value="!!example"
      title="接入示例"
      size="min(560px, 100vw)"
      append-to-body
      destroy-on-close
      @update:model-value="example = ''"
    >
      <div v-if="example" class="examples">
        <strong>{{ example }}</strong>
        <template v-if="catalog.playgroundModels.includes(example)">
          <h3>Claude Desktop · Gateway</h3>
          <pre>{{ base }}</pre>
          <p>
            选择 Static API key 和 Bearer，使用本人的 XA Mass
            消费密钥。打开模型发现，模型列表留空。
          </p>
          <p v-if="catalog.aliases?.[example]?.length">
            兼容名称 {{ catalog.aliases[example].join("、") }} 实际调用
            {{ example }}，按实际模型计费。
          </p>
          <p class="llm-muted">
            Desktop 会过滤无法识别的名称，模型选择器可能显示客户端名称。
          </p>
        </template>
        <h3>Claude Code</h3>
        <pre>
export ANTHROPIC_BASE_URL="{{ base }}"
export ANTHROPIC_AUTH_TOKEN="$XA_MASS_API_KEY"
export ANTHROPIC_MODEL="{{ example }}"
claude</pre
        >
        <h3 v-if="catalog.playgroundModels.includes(example)">Anthropic Python SDK</h3>
        <pre v-if="catalog.playgroundModels.includes(example)">
import anthropic, os
client = anthropic.Anthropic(base_url=os.environ["ANTHROPIC_BASE_URL"],
    auth_token=os.environ["ANTHROPIC_AUTH_TOKEN"])
reply = client.messages.create(model="{{ example }}", max_tokens=128,
    messages=[{"role": "user", "content": "你好"}])
print(reply.content)</pre
        >
        <small
          >仅使用获授权的消费密钥。Claude Code
          需要上游支持工具调用并允许该客户端使用。</small
        >
      </div>
    </el-drawer>
  </section>
</template>
<style scoped>
.catalog h2 .llm-badge {
  margin-left: 5px;
}
.catalog .llm-section {
  min-height: 50px;
  padding: 10px 18px;
  border: 0;
}
.catalog td:first-child {
  width: 44%;
}
.aliases {
  display: block;
  margin-top: 4px;
  color: var(--rv-text-secondary);
  overflow-wrap: anywhere;
  user-select: text;
}
.catalog td strong,
.examples strong {
  user-select: all;
}
.catalog td .llm-badge {
  margin-left: 8px;
}
.policy {
  color: var(--rv-text-secondary);
}
.examples {
  overflow-wrap: anywhere;
  font-size: 14px;
}
.examples h3 {
  margin: 24px 0 8px;
  font-size: 14px;
}
.examples pre {
  white-space: pre-wrap;
  background: var(--rv-bg);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  padding: 14px;
  font-size: 13px;
  line-height: 1.65;
  user-select: all;
}
.examples small {
  color: var(--rv-text-secondary);
}
@media (max-width: 920px) {
  .catalog tr {
    grid-template-columns: auto 1fr;
  }
  .catalog td:first-child,
  .catalog td.actions {
    width: auto;
    grid-column: 1/-1;
  }
  .catalog .policy {
    font-size: 12px;
  }
  .catalog .policy + .policy {
    padding-left: 10px;
    border-left: 1px solid var(--rv-border);
  }
  .catalog td.actions {
    text-align: left;
  }
}
</style>
