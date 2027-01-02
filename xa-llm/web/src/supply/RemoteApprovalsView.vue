<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref, shallowRef } from "vue";
import { Refresh } from "@element-plus/icons-vue";
import { type z } from "zod";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { previewModeKey, qualifiedChannelsKey } from "../shared/context";
import "../shared/consumer-panel.css";
import { approvals, channelReview } from "./approvals";
import { directorySchema, type Directory } from "./definitions";
import { validId } from "./summary";

const props = defineProps<{
  base: string;
}>();

const api = useWorkspaceApi();
const isPreview = inject(previewModeKey, false);
const strict = inject(
  qualifiedChannelsKey,
  computed(() => false)
);
const abort = new AbortController();
onBeforeUnmount(() => abort.abort());

const busy = ref(false);
const error = ref("");
const directory = shallowRef<Directory>();
const channelLabels = ref<Record<string, string>>({});
const remote = ref<z.infer<typeof approvals>>();
const form = ref({
  providerUserId: "",
  hostKey: "",
  apiProvider: "",
  definitionId: ""
});
const reviewData = ref<z.infer<typeof channelReview>>();
const reviewError = ref("");
const review = computed(() => reviewData.value?.apiProviders[form.value.apiProvider]);

async function request(path: string, body?: Record<string, unknown>) {
  return api.request(props.base, abort.signal, path, body);
}

async function run(fn: () => Promise<void>) {
  if (busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    await fn();
  } catch (e) {
    if (!abort.signal.aborted)
      error.value =
        e instanceof WorkspaceApiError
          ? e.message
          : "读取或保存未确认，请刷新核对。请勿重复签发。";
  } finally {
    busy.value = false;
  }
}

function refresh() {
  void run(async () => {
    const dir = directorySchema.parse(await request("/supply/definitions"));
    directory.value = dir;
    channelLabels.value = Object.fromEntries(
      Object.entries(dir.apiProviders).map(([id, c]) => [id, c.displayName])
    );
    remote.value = approvals.parse(await request("/supply/approvals"));
  });
}

onMounted(refresh);

function selectReview(key: string) {
  const target = reviewData.value?.apiProviders[key];
  form.value.hostKey = reviewData.value?.hostKey ?? "";
  form.value.apiProvider = key;
  form.value.definitionId = target?.definitionId ?? "";
}

async function readReview(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  reviewData.value = undefined;
  selectReview("");
  reviewError.value = "";
  try {
    if (!file || file.size > 4194304) throw new Error();
    reviewData.value = channelReview.parse(JSON.parse(await file.text()));
    selectReview(Object.keys(reviewData.value.apiProviders)[0] ?? "");
    if (!review.value) throw new Error();
  } catch {
    reviewError.value =
      "请使用新版 Host 的 --check --channel-review 输出（最多 4 MiB），仅接受已绑定渠道的 Provider 接入。";
  }
}

function sampleReview() {
  const definitionId = Object.keys(channelLabels.value)[0];
  const def = directory.value?.apiProviders[definitionId];
  if (!def) return;
  reviewData.value = {
    schemaVersion: 1,
    authenticationMode: "provider",
    hostKey: "lab-demo",
    providers: {},
    apiProviders: {
      demo: {
        definitionId,
        definitionRevision: def.definitionRevision,
        authentication: def.authentication,
        addressMode: def.addressMode,
        modelMapping: def.modelMapping,
        endpointDigest: "1".repeat(64),
        fingerprint: "v1:" + "2".repeat(64)
      }
    }
  };
  form.value.providerUserId = "demo-supplier";
  reviewError.value = "";
  selectReview("demo");
}

function approve(item?: typeof form.value) {
  if (!remote.value || (strict.value && !item && !review.value)) return;
  if (
    !confirm(
      item
        ? "撤回后该路由不能再接收新的私有输入。继续吗？"
        : "请确认已核验该供给账号、Host 和本地渠道的真实去向。批准后请重新连接 Host。"
    )
  )
    return;
  void run(async () => {
    remote.value = approvals.parse(
      await request("/supply/approvals" + (item ? "/remove" : ""), {
        ...(item
          ? {
              providerUserId: item.providerUserId,
              hostKey: item.hostKey,
              apiProvider: item.apiProvider,
              definitionId: item.definitionId
            }
          : {
              ...form.value,
              ...(strict.value ? { review: review.value } : {})
            }),
        revision: remote.value!.revision
      })
    );
  });
}
</script>
<template>
  <section class="consumer">
    <header>
      <div>
        <h2>可信远程渠道</h2>
        <p>审批仅适用于通过 Provider 账号核验的远程 Host。请先核对实际部署。</p>
      </div>
      <button :disabled="busy" aria-label="刷新" @click="refresh">
        <Refresh />
      </button>
    </header>
    <p v-if="error" class="llm-warning" role="alert">{{ error }}</p>
    <form @submit.prevent="approve()">
      <label
        >Provider 用户 ID<input v-model.trim="form.providerUserId" required
      /></label>
      <div v-if="strict" class="review-card">
        <b>核对 Host 接入配置</b>
        <p>
          在资源机运行 <code>--check --channel-review</code>，只选择脱敏
          JSON。确认后仅提交所选渠道的映射与摘要，不包含地址或 Key。
        </p>
        <button v-if="isPreview" class="llm-button" type="button" @click="sampleReview">
          载入模拟核对摘要
        </button>
        <input
          v-else
          type="file"
          accept=".json"
          aria-label="接入核对摘要"
          @change="readReview"
        />
        <p v-if="reviewError" role="alert">{{ reviewError }}</p>
        <label v-if="reviewData"
          >本地渠道 · {{ reviewData.hostKey }}
          <select
            :value="form.apiProvider"
            @change="selectReview(($event.target as HTMLSelectElement).value)"
          >
            <option v-for="(_, id) in reviewData.apiProviders" :key="id" :value="id">
              {{ id }}
            </option>
          </select>
        </label>
        <template v-if="review">
          <p>
            {{ channelLabels[review.definitionId] || "未知全局渠道" }} ·
            {{ review.definitionId }} · v{{ review.definitionRevision }}
          </p>
          <template
            v-for="(route, protocol) in 'protocols' in review
              ? review.protocols
              : {
                  [review.fingerprint.startsWith('v2:')
                    ? 'openai_responses'
                    : 'anthropic_messages']: review
                }"
            :key="protocol"
          >
            <p>
              {{ protocol === "openai_responses" ? "Responses" : "Messages" }} ·
              {{ route.addressMode === "fixed" ? "固定地址" : "Host 指定地址" }} ·
              {{ route.authentication }}
            </p>
            <code v-for="(up, m) in route.modelMapping" :key="m"
              >{{ m }} → {{ up }}</code
            >
            <code>地址摘要 {{ route.endpointDigest }}</code>
          </template>
          <p>接入配置指纹</p>
          <code>{{ review.fingerprint }}</code>
          <small
            >请与供给方独立核对真实出口及指纹。批准后需重连，审批不能证明网关内部使用了哪个账号。</small
          >
        </template>
      </div>
      <template v-else>
        <label
          >Host Key<input v-model.trim="form.hostKey" required maxlength="128"
        /></label>
        <label>Host 局部渠道 ID<input v-model="form.apiProvider" required /></label>
        <label
          >全局 API 渠道<select v-model="form.definitionId" required>
            <option v-for="(label, id) in channelLabels" :key="id" :value="id">
              {{ label }} · {{ id }}
            </option>
          </select></label
        >
      </template>
      <button
        class="primary"
        :disabled="
          !remote ||
          busy ||
          !validId(form.apiProvider) ||
          (strict && (!review || !channelLabels[form.definitionId]))
        "
      >
        批准关联
      </button>
    </form>
    <article v-for="a in remote?.approvals" :key="JSON.stringify(a)">
      <header>
        <div>
          <h3>{{ a.hostKey }} / {{ a.apiProvider }} → {{ a.definitionId }}</h3>
          <code>{{ a.providerUserId }}</code>
          <p v-if="strict && !a.review">旧审批未核验指纹，请撤回并重新批准</p>
          <details v-else-if="a.review" class="review-card">
            <summary>已批准 v{{ a.review.definitionRevision }} · 重连后核验</summary>
            <code>{{ a.review.fingerprint }}</code>
          </details>
        </div>
        <button :disabled="busy" @click="approve(a)">撤回</button>
      </header>
    </article>
    <p v-if="remote && !remote.approvals.length">尚未批准任何远程渠道。</p>
  </section>
</template>
<style scoped>
.review-card {
  display: grid;
  gap: 8px;
  min-width: 0;
  grid-column: 1/-1;
  overflow-wrap: anywhere;
}
.review-card code {
  display: block;
  white-space: normal;
  overflow-wrap: anywhere;
}
</style>
