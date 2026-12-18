<script setup lang="ts">
import { ref } from "vue";
import {
  ElButton,
  ElDialog,
  ElDrawer,
  ElInput,
  ElInputNumber,
  ElOption,
  ElSelect
} from "element-plus";
import "element-plus/es/components/button/style/css";
import "element-plus/es/components/drawer/style/css";
import "element-plus/es/components/dialog/style/css";
import "element-plus/es/components/input/style/css";
import "element-plus/es/components/input-number/style/css";
import "element-plus/es/components/option/style/css";
import "element-plus/es/components/select/style/css";
import { WarningFilled } from "@element-plus/icons-vue";
import { usageTypeLabel, type ProviderView } from "../shared/observations";

const props = defineProps<{ provider: ProviderView; action: "edit" | "delete" }>();
defineEmits<{ close: [] }>();
const visible = ref(true);
const models = ref([...props.provider.models]);
const parallel = ref<number>();
const authentication = ref<string>();
</script>
<template>
  <el-drawer
    v-if="action === 'edit'"
    v-model="visible"
    title="编辑 Provider"
    size="min(480px, 100vw)"
    append-to-body
    @closed="$emit('close')"
  >
    <div class="editor">
      <div class="notice">
        只读预览 ·
        {{
          provider.source === "内置"
            ? "内置供给由 Runtime 启动配置管理。"
            : "当前版本不支持在线修改。"
        }}
      </div>
      <dl class="identity">
        <div>
          <dt>Host</dt>
          <dd>{{ provider.host }}</dd>
        </div>
        <div>
          <dt>Provider ID</dt>
          <dd>{{ provider.id }}</dd>
        </div>
        <div>
          <dt>API 渠道</dt>
          <dd>{{ provider.apiProvider ?? "—" }}</dd>
        </div>
        <div>
          <dt>使用类型</dt>
          <dd>{{ usageTypeLabel(provider.usageType) }}</dd>
        </div>
        <div>
          <dt>执行来源</dt>
          <dd>{{ provider.source }}</dd>
        </div>
        <div>
          <dt>采样通道</dt>
          <dd>{{ provider.channels }}</dd>
        </div>
        <div>
          <dt>恢复中 / 已暂停</dt>
          <dd>{{ provider.recovering ?? "—" }} / {{ provider.paused ?? "—" }}</dd>
        </div>
        <div>
          <dt>远程已连接</dt>
          <dd>
            {{ provider.source === "内置" ? "不适用" : (provider.connected ?? "—") }}
          </dd>
        </div>
      </dl>
      <small v-if="provider.routeConflict || provider.conflict || provider.inconsistent"
        >副本声明存在冲突，请核对 Host 配置。</small
      >
      <h3>上游连接</h3>
      <div>
        <label for="messages-endpoint">Messages 地址</label>
        <el-input id="messages-endpoint" disabled placeholder="https://…/v1/messages" />
      </div>
      <div>
        <label for="authentication">认证方式</label>
        <el-select
          id="authentication"
          v-model="authentication"
          disabled
          placeholder="Runtime 未提供"
          :teleported="false"
        >
          <el-option label="Bearer" value="bearer" /><el-option
            label="x-api-key"
            value="x-api-key"
          />
        </el-select>
      </div>
      <div>
        <label for="provider-secret">API Key</label>
        <el-input id="provider-secret" disabled placeholder="预览不接受密钥" />
      </div>
      <h3>模型与容量</h3>
      <div>
        <label for="model-ids">支持模型</label>
        <el-select
          id="model-ids"
          v-model="models"
          disabled
          multiple
          filterable
          allow-create
          default-first-option
          :teleported="false"
          placeholder="输入模型 ID 后回车"
        >
          <el-option v-for="id in provider.models" :key="id" :label="id" :value="id" />
        </el-select>
        <small>初始值来自本次通道样本，可能不完整。</small>
      </div>
      <div>
        <label for="parallel">最大并发</label>
        <el-input-number
          id="parallel"
          v-model="parallel"
          disabled
          :min="1"
          :precision="0"
          placeholder="Runtime 未提供"
          controls-position="right"
        />
        <small
          >样本含
          {{ provider.channels }} 个登记身份，实际并发上限以部署配置为准。</small
        >
      </div>
    </div>
    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
      <el-button type="primary" disabled>保存修改</el-button>
    </template>
  </el-drawer>
  <el-dialog
    v-else
    v-model="visible"
    width="min(440px, 92vw)"
    append-to-body
    @closed="$emit('close')"
  >
    <template #header
      ><span class="remove-title"><WarningFilled />删除 Provider</span></template
    >
    <div class="remove">
      <p>
        预览从 <strong>{{ provider.host }}</strong> 删除
        <strong>{{ provider.id }}</strong
        >？
      </p>
      <p>
        实际删除将停止此 Provider 的所有通道。本次样本涉及
        {{ provider.channels }} 个通道{{
          provider.models.size ? "，支持 " + [...provider.models].join("、") : ""
        }}。
      </p>
      <small>只读预览 · 当前版本不支持在线删除。</small>
    </div>
    <template #footer>
      <el-button @click="visible = false">关闭</el-button>
      <el-button type="danger" disabled>确认删除</el-button>
    </template>
  </el-dialog>
</template>
<style scoped>
.editor {
  display: grid;
  gap: 18px;
  font-size: 14px;
  color: var(--rv-text);
}
.editor h3 {
  margin: 0;
  font-size: 15px;
  padding-top: 18px;
  border-top: 1px solid var(--rv-border);
}
.editor label {
  display: block;
  font-weight: 500;
  margin-bottom: 7px;
}
.editor :deep(.el-select),
.editor :deep(.el-input-number) {
  width: 100%;
}
.editor :deep(.el-select__tags-text) {
  overflow-wrap: anywhere;
}
.notice {
  background: var(--rv-primary-soft);
  color: var(--rv-primary);
  border-radius: 7px;
  padding: 10px 12px;
  font-size: 13px;
}
.identity {
  display: grid;
  grid-template-columns: 1fr 1fr;
  margin: 0;
  gap: 14px;
}
.identity dd {
  font-weight: 600;
  overflow-wrap: anywhere;
  margin: 6px 0 0;
}
.identity dt,
small {
  font-size: 13px;
  color: var(--rv-text-secondary);
}
small {
  display: block;
  margin-top: 8px;
  line-height: 1.5;
}
.remove-title {
  font-size: 17px;
  font-weight: 600;
  display: flex;
  align-items: center;
  gap: 8px;
}
.remove-title svg {
  width: 20px;
  color: var(--el-color-danger);
}
.remove p {
  margin: 0 0 12px;
  overflow-wrap: anywhere;
  line-height: 1.6;
}
</style>
