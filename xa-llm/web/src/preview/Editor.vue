<script setup lang="ts">
import { computed, inject, ref } from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRouter } from "vue-router";
import { ElDrawer } from "element-plus";
import { Close, Plus } from "@element-plus/icons-vue";
import { demoKey } from "./key";
import { hosts } from "./data";
import { changeChannel, changeInstance, changeListing, type Edit } from "./edit";
import { resourceLink } from "../pages";
import { usageTypeLabel } from "../shared/observations";
const { edit } = defineProps<{ edit: Edit }>();
const emit = defineEmits<{ close: [] }>();
const router = useRouter();
const demo = inject(demoKey)!;
const data = demo.data.value;
const isModel = edit.type === "models",
  isChannel = edit.type === "channels";
const host = ref(edit.host ?? hosts[0]),
  id = ref(edit.id ?? "");
const existing = data.instances.find((x) => x.host === host.value && x.id === edit.id);
const route = data.channels.find((x) => x.host === host.value && x.id === edit.id);
const model = data.models.find((m) => m.id === id.value);
const published = isModel && model?.listed;
const title = isModel
  ? published
    ? "编辑目录"
    : "上架模型"
  : (edit.id ? "编辑" : "新增") + (isChannel ? "渠道" : "实例");
const endpoint = ref(route?.endpoint ?? "https://api.example.com/v1/messages"),
  auth = ref(route?.auth ?? "bearer");
const mapping = ref(route ? Object.entries(route.mapping) : [["", ""]]);
const channels = computed(() => data.channels.filter((c) => c.host === host.value));
const channel = ref(edit.channel ?? existing?.channel ?? channels.value[0]?.id ?? "");
const candidates = computed(() => {
  const c = channels.value.find((c) => c.id === channel.value);
  return c ? Object.keys(c.mapping) : (existing?.models ?? []);
});
const models = ref([...(existing?.models ?? [])]),
  count = ref(existing?.count ?? 1),
  usage = ref(existing?.usage ?? "");
const credentials = Array.from(
  { length: data.instances.length + 12 },
  (_, i) => "模拟凭据 " + String(i + 1).padStart(2, "0")
).filter((key) => !data.instances.some((p) => p.credential === key && p !== existing));
if (existing && !credentials.includes(existing.credential))
  credentials.unshift(existing.credential);
const credential = ref(existing?.credential ?? credentials[0]);
const maker = ref(model?.maker ?? ""),
  aliases = ref(model?.aliases.join(", ") ?? ""),
  coding = ref(model?.coding ?? false),
  preferred = ref(id.value === data.defaultModel);
const providers = computed(() =>
  data.instances.filter((p) => p.models.includes(id.value.trim()))
);
const error = ref(""),
  dirty = ref(false);
function allow() {
  return !dirty.value || window.confirm("放弃未保存的演示修改？");
}
onBeforeRouteUpdate(allow);
onBeforeRouteLeave(allow);
function close() {
  if (allow()) emit("close");
}
function save(remove = false) {
  error.value = "";
  const name = id.value.trim();
  try {
    if (isModel) {
      const m = {
        id: name,
        maker: maker.value.trim(),
        aliases: aliases.value.split(/[,，\s]+/).filter(Boolean),
        coding: coding.value,
        listed: !remove
      };
      const next = changeListing(data, m, edit, preferred.value);
      if (
        remove &&
        !window.confirm(
          "下架 " +
            name +
            "？新请求将无法使用此模型。保留 " +
            providers.value.length +
            " 个供给实例及历史记录。"
        )
      )
        return;
      demo.data.value = next;
    } else if (isChannel) {
      const entries = mapping.value.map((pair) => pair.map((v) => v.trim()));
      if (!remove && new Set(entries.map((pair) => pair[0])).size !== entries.length)
        throw new Error("实际模型名不能重复");
      const next = changeChannel(
        data,
        {
          host: host.value,
          id: name,
          endpoint: endpoint.value.trim(),
          auth: auth.value,
          mapping: Object.fromEntries(entries)
        },
        edit,
        remove
      );
      if (
        remove &&
        !window.confirm("删除渠道 " + name + " 及其映射？模型目录保持不变。")
      )
        return;
      demo.data.value = next;
    } else {
      const next = changeInstance(
        data,
        {
          workerPrefix: existing?.workerPrefix ?? crypto.randomUUID().slice(0, -5),
          host: host.value,
          id: name,
          models: [...models.value],
          channel: channel.value,
          count: count.value,
          usage: usage.value,
          credential: credential.value
        },
        edit,
        remove
      );
      if (
        remove &&
        !window.confirm(
          "移除 " +
            name +
            " 的 " +
            existing?.count +
            " 份模拟容量？受影响模型 " +
            existing?.models.join("、")
        )
      )
        return;
      demo.data.value = next;
    }
    dirty.value = false;
    emit("close");
    void router.replace(
      resourceLink(
        edit.type,
        remove || isModel ? undefined : host.value,
        remove && (!isModel || !providers.value.length) ? undefined : name
      )
    );
  } catch (e) {
    error.value = e instanceof Error ? e.message : "请检查输入";
  }
}
</script>
<template>
  <ElDrawer
    :model-value="true"
    :title="title"
    size="min(580px,100%)"
    class="xa-detail"
    :before-close="close"
  >
    <form
      id="demo-edit"
      class="llm editor"
      @input="dirty = true"
      @change="dirty = true"
      @submit.prevent="save()"
    >
      <small>本地模拟 · 请使用示例信息。修改仅保留在当前页面。</small>
      <label v-if="!isModel"
        >所属 Host<select
          v-model="host"
          :disabled="!!edit.id"
          @change="
            channel = channels[0]?.id ?? '';
            models = [];
          "
        >
          <option v-for="h in hosts" :key="h">{{ h }}</option>
        </select></label
      >
      <label
        >{{ isModel ? "实际模型 ID" : isChannel ? "渠道 ID" : "实例 ID"
        }}<input
          v-model.trim="id"
          required
          :readonly="!!edit.id"
          :maxlength="isModel ? 128 : 64"
          :placeholder="
            isModel ? '例如 model-a' : isChannel ? '例如 gateway' : '例如 gateway-01'
          "
      /></label>
      <template v-if="isModel">
        <label
          >模型厂商<input v-model="maker" placeholder="可选" maxlength="64"
        /></label>
        <label
          >客户端别名<input v-model="aliases" placeholder="多个别名用逗号分隔"
        /></label>
        <label
          >用途<select v-model="coding">
            <option :value="false">通用 Messages</option>
            <option :value="true">仅编码客户端</option>
          </select></label
        >
        <label class="choice"
          ><input
            v-model="preferred"
            type="checkbox"
            :disabled="data.defaultModel === id"
          />设为默认模型</label
        >
        <p>
          已关联 {{ providers.length }} 个实例。{{
            providers.length ? "上架不会变更实例配置。" : "可以先上架，再添加供给。"
          }}
        </p>
      </template>
      <template v-else-if="isChannel">
        <label
          >Endpoint · Anthropic Messages<input
            v-model="endpoint"
            type="url"
            required
            autocomplete="off"
        /></label>
        <label
          >认证方式<select v-model="auth">
            <option value="bearer">Bearer</option>
            <option value="x-api-key">x-api-key</option>
          </select></label
        >
        <h3>模型映射</h3>
        <div class="map-pair"><b>实际模型</b><b>上游请求模型</b></div>
        <div v-for="(pair, i) in mapping" :key="i" class="map-pair">
          <input v-model="pair[0]" aria-label="实际模型" required maxlength="128" />
          <input v-model="pair[1]" aria-label="上游请求模型" required maxlength="128" />
          <button
            type="button"
            class="llm-text"
            aria-label="移除映射"
            @click="
              mapping.splice(i, 1);
              dirty = true;
            "
          >
            <Close />
          </button>
        </div>
        <button
          class="llm-button"
          type="button"
          :disabled="mapping.length >= 100"
          @click="
            mapping.push(['', '']);
            dirty = true;
          "
        >
          <Plus />添加模型映射
        </button>
      </template>
      <template v-else>
        <label
          >API 渠道<select v-model="channel" @change="models = []">
            <option v-if="existing?.channel === ''" value="">内联配置</option>
            <option v-for="c in channels" :key="c.id">{{ c.id }}</option>
          </select></label
        >
        <label
          >使用类型<select v-model="usage">
            <option value="">未声明</option>
            <option
              v-for="u in ['subscription', 'pay-as-you-go', 'self-hosted']"
              :key="u"
              :value="u"
            >
              {{ usageTypeLabel(u) }}
            </option>
          </select></label
        >
        <label
          >凭据引用<select v-model="credential">
            <option v-for="key in credentials" :key="key">{{ key }}</option>
          </select></label
        >
        <label
          >并发预算<input
            v-model.number="count"
            type="number"
            min="1"
            max="15000"
            required
        /></label>
        <fieldset>
          <legend>供给模型 · 共享并发预算</legend>
          <label v-for="m in candidates" :key="m" class="choice"
            ><input v-model="models" type="checkbox" :value="m" />{{ m }}</label
          >
          <small v-if="!candidates.length">请先为该 Host 创建渠道和模型映射。</small>
        </fieldset>
      </template>
    </form>
    <template #footer>
      <p v-if="error" role="alert">{{ error }}</p>
      <div class="detail-actions">
        <button v-if="isModel ? published : edit.id" class="remove" @click="save(true)">
          {{ isModel ? "下架模型" : isChannel ? "删除渠道" : "移除实例" }}
        </button>
        <button class="cancel" @click="close">取消</button>
        <button class="solid-action" type="submit" form="demo-edit">保存到预览</button>
      </div>
    </template>
  </ElDrawer>
</template>
