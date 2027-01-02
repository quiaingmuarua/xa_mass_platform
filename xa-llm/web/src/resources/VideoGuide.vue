<script setup lang="ts">
import { chatSessionKey } from "../chat/session";
import { inject, computed, ref, watch, onBeforeUnmount } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useJourney } from "../shared/journey";
import CopyValue from "../shared/CopyValue.vue";
import { eligible, useKeys, resolution as resolveKey } from "../consumption/keys";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { quoteSchema, type VideoQuote } from "../usage/video";
import type { ChatCatalog } from "../chat/source";

const props = defineProps<{ catalog: ChatCatalog; base: string; model: string }>();
const route = useRoute(),
  router = useRouter(),
  journey = useJourney();
const {
  keys,
  choices,
  fixed,
  scope,
  visible: groups,
  recall,
  remember,
  forKey,
  error,
  busy,
  load,
  run
} = useKeys(props.base);
const url = computed(() => props.base.replace(/\/$/, "") + "/ark/v3");
const group = computed(() => String(route.query.group || ""));
const selection = computed(() =>
  resolveKey(
    groups.value,
    keys.value,
    props.model,
    "seedance",
    group.value,
    String(route.query.keyId || recall("seedance", group.value) || "")
  )
);
const ready = computed(() =>
  fixed
    ? selection.value.matches
    : keys.value.filter((k) => eligible(k, choices.value, props.model))
);
const selected = computed(() =>
  fixed
    ? selection.value.key
    : route.query.keyId
      ? ready.value.find((k) => k.keyId === route.query.keyId)
      : ready.value[0]
);
watch(
  selected,
  (key) => {
    if (fixed && key) {
      scope.value = key.groupIdentity!;
      remember("seedance", key);
    }
  },
  { immediate: true }
);
const provider = computed(() => {
  const account = selected.value;
  const id = account && eligible(account, forKey(account), props.model);
  return id ? choices.value[id] : undefined;
});
const canDraft = computed(() =>
  provider.value?.videoDraftModels?.includes(props.model)
);
const draftExample = ref(false);
watch([selected, () => props.model], () => {
  draftExample.value = false;
});
if (props.catalog.videoEnabled) void run(load);
const api = useWorkspaceApi();
const resolution = ref("480p"),
  ratio = ref("16:9"),
  duration = ref(4),
  reference = ref(false);
const quote = ref<VideoQuote>(),
  quoteError = ref(""),
  quoting = ref(false);
let request: AbortController | undefined;
const wallet = inject(chatSessionKey, null),
  holding = ref(false);
function clearQuote() {
  request?.abort();
  if (holding.value && wallet) wallet.creditEpoch.value++;
  holding.value = false;
  quoting.value = false;
  quote.value = undefined;
  quoteError.value = "";
}
watch(
  [selected, () => props.model, draftExample, resolution, ratio, duration, reference],
  clearQuote
);
onBeforeUnmount(clearQuote);
async function estimate(hold = false) {
  if (!selected.value || quoting.value) return;
  const version = quote.value?.version;
  clearQuote();
  const controller = (request = new AbortController());
  quoting.value = true;
  try {
    const data = await api.request(
      props.base,
      controller.signal,
      hold && fixed ? fixed.reserve : "/usage/videos/quote",
      {
        model: props.model,
        ...(hold ? { version } : {}),
        resolution: draftExample.value ? "480p" : resolution.value,
        ratio: ratio.value,
        duration: duration.value,
        ...(canDraft.value && draftExample.value ? { draft: true } : {}),
        content: reference.value
          ? [
              {
                type: "video_url",
                role: "reference_video",
                video_url: { url: "https://example.com/reference.mp4" }
              }
            ]
          : [{ type: "text", text: "预估" }]
      },
      undefined,
      selected.value.keyId
    );
    if (!controller.signal.aborted) {
      quote.value = quoteSchema.parse(data);
      holding.value = hold;
      if (hold && wallet) wallet.creditEpoch.value++;
    }
  } catch (e) {
    if (!controller.signal.aborted)
      quoteError.value =
        e instanceof WorkspaceApiError ? e.message : "无法取得报价，请核对参数。";
  } finally {
    if (!controller.signal.aborted) quoting.value = false;
  }
}
const modes = ["Python SDK", "cURL", "视频 API"] as const;
const mode = ref<(typeof modes)[number]>("Python SDK");
const sample = computed(() => {
  const draft = canDraft.value && draftExample.value;
  const address = JSON.stringify(url.value),
    model = JSON.stringify(props.model);
  if (mode.value === "cURL")
    return `base=${address}
curl -sS "$base/contents/generations/tasks" \\
  -H "Authorization: Bearer $XA_LLM_API_KEY" \\
  -H "Idempotency-Key: $XA_VIDEO_REQUEST_ID" \\
  -H 'Content-Type: application/json' \\
  -d '{"model":${model},"content":[{"type":"text","text":"一只蓝色纸船漂过湖面"}],"duration":4,"resolution":"480p","ratio":"16:9","generate_audio":false,"watermark":false${draft ? ',"draft":true' : ""}}'

# 使用创建结果的 id
curl -sS "$base/contents/generations/tasks/$TASK_ID" \\
  -H "Authorization: Bearer $XA_LLM_API_KEY"`;
  return `import os, time
from volcenginesdkarkruntime import Ark

client = Ark(
    base_url=${address},
    api_key=os.environ["XA_LLM_API_KEY"],
    max_retries=0,
)
tasks = client.content_generation.tasks
job = tasks.create(
    extra_headers={"Idempotency-Key": os.environ["XA_VIDEO_REQUEST_ID"]},
    model=${model},
    content=[{"type": "text", "text": "一只蓝色纸船漂过湖面"}],
    duration=4, resolution="480p", ratio="16:9", generate_audio=False, watermark=False,${draft ? "\n    draft=True," : ""}
)
print(job.id)
while True:
    time.sleep(10)
    video = tasks.get(task_id=job.id)
    if video.status == "succeeded":
        if not video.content or not video.content.video_url:
            raise RuntimeError("成片链接暂不可用，请稍后用原任务 ID 查询")
        print(video.content.video_url)
        break
    if video.status in ("failed", "expired", "cancelled"):
        raise RuntimeError(video.error)`;
});
const example = `import base64
from pathlib import Path

def image(path, role):
    data = base64.b64encode(Path(path).read_bytes()).decode("ascii")
    return {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + data}, "role": role}

# 将下列内容作为 create 的 content。只提供首帧时去掉最后一项。
content = [
    {"type": "text", "text": "从清晨过渡到傍晚"},
    image("start.jpg", "first_frame"),
    image("end.jpg", "last_frame"),
]`;
const referenceExample = `# 将示例域名替换为上游可访问的素材地址
content = [
    {"type": "text", "text": "按参考视频的节奏移动画面中的圆形，保留风声"},
    {"type": "image_url", "role": "reference_image", "image_url": {"url": "https://example.com/card.jpg"}},
    {"type": "video_url", "role": "reference_video", "video_url": {"url": "https://example.com/motion.mp4"}},
    {"type": "audio_url", "role": "reference_audio", "audio_url": {"url": "https://example.com/wind.wav"}},
]`;
const operations = computed(() =>
  [
    ["POST", "", "创建任务，保留返回的 id"],
    ["GET", "/{id}", "查询状态、生成 Token 和临时链接"],
    [
      "GET",
      "",
      "列出近 7 天本 Key 的任务。可重复传入 filter.task_ids，也可用 filter.model、filter.status、filter.service_tier、page_num、page_size"
    ],
    [
      "DELETE",
      "/{id}",
      "方舟北京可取消排队任务，Krill 仅可删除终态任务，CheAPI 不支持取消或删除。已发生的用量保留"
    ]
  ].filter(
    ([method]) => method !== "DELETE" || provider.value?.videoDeleteSupported !== false
  )
);
function changeModel(event: Event) {
  void router.push({ query: { model: (event.target as HTMLSelectElement).value } });
}
function changeKey(event: Event) {
  void router.replace({
    query: {
      model: props.model,
      group: group.value || undefined,
      keyId: (event.target as HTMLSelectElement).value
    }
  });
}
</script>
<template>
  <section class="video-guide">
    <header>
      <div>
        <h2>Seedance 视频 API</h2>
        <p>
          使用火山方舟 SDK 时，替换 Base URL 和个人 API Key。提交后保存任务
          ID，稍后查询结果。
        </p>
      </div>
      <router-link to="/llm/guide">对话接入指南</router-link>
    </header>
    <div class="settings">
      <label
        >视频模型<select :value="model" @change="changeModel">
          <option v-for="id in catalog.videoModels" :key="id" :value="id">
            {{ catalog.modelDisplayNames?.[id] || id }}
          </option>
        </select></label
      >
      <label v-if="ready.length"
        >个人 Key<select :value="selected?.keyId ?? ''" @change="changeKey">
          <option v-if="!selected" value="" disabled>请重新选择</option>
          <option v-for="key in ready" :key="key.keyId" :value="key.keyId">
            {{ key.groupName ? key.groupName + " · " : "" }}{{ key.name }} ·
            {{ key.keyId.slice(0, 8) }}
          </option>
        </select></label
      >
      <span v-if="provider">渠道 · {{ provider.displayName }}</span>
      <router-link
        v-if="selected"
        :to="{
          path: '/llm/usage',
          query: { kind: 'video', key: selected.keyId, model }
        }"
        >查看视频任务</router-link
      >
      <button
        v-if="catalog.videoEnabled"
        class="llm-button"
        :disabled="busy || !!error"
        @click="
          journey.createFor({
            destination: 'guide',
            model,
            group: group || undefined,
            client: 'http'
          })
        "
      >
        创建个人 Key
      </button>
      <router-link to="/llm/keys">管理 Key</router-link>
    </div>
    <p v-if="!catalog.videoEnabled">当前服务未装配视频能力，本账号可查看接入方法。</p>
    <p v-else-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!busy && !selected">
      请选择有此型号和渠道权限的个人 Key。重置密钥后请更新客户端配置。
    </p>
    <div class="base">
      <span>Base URL</span><code>{{ url }}</code
      ><CopyValue :value="url" label="Base URL" caption />
    </div>
    <p>
      付费任务创建时预留积分，成功后按实际生成 Token
      结算。提交结果不确定时先在视频任务中核对。
    </p>
    <details v-if="selected" class="estimate">
      <summary>预估视频积分</summary>
      <div class="settings">
        <label
          >分辨率<select v-if="!draftExample" v-model="resolution">
            <option v-for="r in ['480p', '720p', '1080p', '4k']" :key="r">
              {{ r }}
            </option></select
          ><span v-else>480p 样片</span></label
        >
        <label
          >比例<select v-model="ratio">
            <option
              v-for="r in ['16:9', '9:16', '1:1', '4:3', '3:4', '21:9', 'adaptive']"
              :key="r"
            >
              {{ r }}
            </option>
          </select></label
        >
        <label
          >时长<select v-model="duration">
            <option :value="-1">智能</option>
            <option v-for="n in 27" :key="n" :value="n + 3">{{ n + 3 }} 秒</option>
          </select></label
        >
        <label><input v-model="reference" type="checkbox" />含参考视频</label>
        <button
          type="button"
          class="llm-button"
          :disabled="quoting || holding"
          @click="estimate()"
        >
          查询预留
        </button>
      </div>
      <small
        >报价不创建任务，也不占用积分。实际价格以提交时的规格和用户组设置为准。</small
      >
      <p v-if="quoteError" role="alert">{{ quoteError }}</p>
      <p v-if="quote" role="status">
        <strong
          >{{ holding ? "模拟预留" : "预计占用" }}
          {{ quote.reservedPoints }} 积分</strong
        >
        ·
        {{ quote.mode === "paid" ? "付费" : quote.mode === "free" ? "免费" : "仅统计" }}
        <template v-if="quote.estimatedTokens != null">
          · 预估 {{ quote.estimatedTokens.toLocaleString() }} Token · 每百万
          {{ quote.unitPricePoints }} 积分 × {{ quote.multiplier }}
          <span v-if="quote.videoInput">
            · 参考视频合计按 {{ quote.inputSecondsLimit }} 秒上限</span
          >
          <span v-if="quote.automaticDuration">
            · 输出按 {{ quote.outputSecondsLimit }} 秒上限</span
          >
        </template>
        <span v-else> · 缺少标准价</span>
      </p>
      <div v-if="fixed && quote?.mode === 'paid'" class="settings">
        <button v-if="holding" class="llm-button" @click="clearQuote">
          释放模拟预留
        </button>
        <button v-else class="llm-button" :disabled="quoting" @click="estimate(true)">
          模拟预留积分
        </button>
        <small
          >只临时占用模拟钱包余额。切换参数或离开页面会释放预留，不创建任务。</small
        >
      </div>
    </details>
    <p v-if="provider?.videoDeleteSupported === false" class="llm-hint">
      当前渠道暂不支持取消或删除。提交前请核对参数，提交后可用原 Key
      查询任务和下载成片。
    </p>
    <nav aria-label="视频接入方式">
      <button
        v-for="item in modes"
        :key="item"
        class="llm-text"
        :aria-pressed="mode === item"
        @click="mode = item"
      >
        {{ item }}
      </button>
    </nav>
    <template v-if="mode !== '视频 API'">
      <div v-if="canDraft" class="line">
        <label
          ><input v-model="draftExample" name="video-draft" type="checkbox" /> 示例使用
          480p 样片</label
        >
        <small>仅修改示例。实际提交样片会产生上游费用，暂不支持转为正式片。</small>
      </div>
      <div class="line">
        <span v-if="mode === 'Python SDK'"
          >安装 <code>pip install volcengine-ark-runtime==5.0.65</code></span
        ><CopyValue :value="sample" label="示例" caption />
      </div>
      <p>
        个人密钥使用环境变量
        <code>XA_LLM_API_KEY</code>。每次新建任务前，将唯一请求编号（例如 UUID）保存到
        <code>XA_VIDEO_REQUEST_ID</code>。关闭 SDK
        自动重试，同一任务重试须沿用原编号和原参数。 未提供编号的请求会分别创建任务。
      </p>
      <pre><code>{{sample}}</code></pre>
    </template>
    <template v-else>
      <div v-for="op in operations" :key="op[0] + op[1]" class="route">
        <strong>{{ op[0] }}</strong
        ><code>/contents/generations/tasks{{ op[1] }}</code
        ><span>{{ op[2] }}</span>
      </div>
      <p>
        模型 ID <code>{{ model }}</code
        >。规范使用 Bearer 认证，仅创建任务的 Key 可以访问该任务。
      </p>
      <p v-if="canDraft">
        当前型号支持样片。创建时同时指定 <code>draft=true</code> 和
        <code>resolution="480p"</code>。查询结果的
        <code>draft</code> 表示上游确认的样片状态。
      </p>
    </template>
    <details>
      <summary>首帧、首尾帧与返回尾帧</summary>
      <p>
        用下面的 <code>content</code> 替换创建示例中的输入。需要取回尾帧时，
        在支持的型号上加 <code>return_last_frame=True</code>，完成后读取
        <code>video.content.last_frame_url</code>
        或在视频任务中下载。图片格式以实际响应为准。
      </p>
      <pre><code>{{example}}</code></pre>
    </details>
    <details>
      <summary>图片、视频和音频组合参考</summary>
      <p>
        参考素材和首尾帧分开使用。需要声音时将创建示例改为
        <code>generate_audio=True</code>。优先使用上游可访问的 HTTPS 地址。
        小图片和音频也可用 Base64，整份请求默认上限 4 MiB。
      </p>
      <pre><code>{{referenceExample}}</code></pre>
      <p>
        素材类型和数量取决于型号。当前不支持回调地址、<code>asset://</code> 素材库引用或
        <code>draft_task</code> 转正式片。
      </p>
    </details>
    <details>
      <summary>结果下载与错误处理</summary>
      <p>
        查询成功后，从 content.video_url
        直接下载。链接可能过期，请妥善保管。下载时不要携带 XA LLM 的
        Authorization。过期后重新查询任务详情。
      </p>
      <p>
        403 请核对个人 Key、用户组和渠道授权。404 请核对创建时使用的 Key 与任务 ID。429
        请等待已有任务结束。提交超时或收到 video_submission_unknown 时保存
        X-XA-Video-Id，先核对任务列表或联系管理员，避免重复费用。
      </p>
    </details>
  </section>
</template>
<style scoped>
.video-guide {
  max-width: 1050px;
  line-height: 1.6;
  font-size: 14px;
  color: var(--rv-text);
}
header,
.settings,
.base,
.line,
nav,
.route {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}
header,
.line {
  justify-content: space-between;
}
h2 {
  font-size: 22px;
  margin: 0;
}
.settings {
  padding: 14px 0;
}
label {
  display: grid;
  gap: 4px;
  font-size: 13px;
}
select {
  max-width: min(100%, 320px);
  padding: 8px 12px;
  color: inherit;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 7px;
}
.base {
  padding: 14px 16px;
  background: var(--rv-primary-soft);
  border-radius: 10px;
}
.base code {
  flex: 1;
  overflow-wrap: anywhere;
}
p,
.route span {
  color: var(--rv-text-secondary);
}
nav {
  margin: 18px 0;
  border-bottom: 1px solid var(--rv-border);
}
nav button {
  padding: 8px 12px;
  border-bottom: 2px solid transparent;
}
nav button[aria-pressed="true"] {
  border-bottom-color: var(--rv-primary);
  font-weight: 600;
}
pre {
  background: #172332;
  color: #e6f3ff;
  padding: 18px 22px;
  border-radius: 10px;
  overflow: auto;
  font-size: 13px;
  line-height: 1.65;
}
.route,
details {
  padding: 14px 0;
  border-bottom: 1px solid var(--rv-border);
  overflow-wrap: anywhere;
}
summary {
  cursor: pointer;
  font-weight: 550;
}
@media (max-width: 650px) {
  .settings label,
  select {
    width: 100%;
    max-width: 100%;
  }
  .video-guide {
    min-width: 0;
  }
}
</style>
