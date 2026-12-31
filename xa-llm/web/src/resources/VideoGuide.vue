<script setup lang="ts">
import { computed, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useJourney } from "../shared/journey";
import CopyValue from "../shared/CopyValue.vue";
import { eligible, useKeys } from "../consumption/keys";
import type { ChatCatalog } from "../chat/source";

const props = defineProps<{ catalog: ChatCatalog; base: string; model: string }>();
const route = useRoute(),
  router = useRouter(),
  journey = useJourney();
const { keys, choices, error, busy, load, run } = useKeys(props.base);
const url = computed(() => props.base.replace(/\/$/, "") + "/ark/v3");
const ready = computed(() =>
  keys.value.filter((k) => eligible(k, choices.value, props.model))
);
const selected = computed(() =>
  route.query.keyId
    ? ready.value.find((k) => k.keyId === route.query.keyId)
    : ready.value[0]
);
const provider = computed(() => {
  const account = selected.value;
  const id = account && eligible(account, choices.value, props.model);
  return id ? choices.value[id] : undefined;
});
const options = computed(() => provider.value?.videoOptions);
if (props.catalog.videoEnabled) void run(load);
const modes = ["Python SDK", "cURL", "视频 API"] as const;
const mode = ref<(typeof modes)[number]>("Python SDK");
const sample = computed(() => {
  const address = JSON.stringify(url.value),
    model = JSON.stringify(props.model);
  const o = options.value;
  const duration = o?.duration ?? 5;
  const spec = o
    ? `,"resolution":"${o.resolutions[0]}","ratio":"${o.ratio}","watermark":false`
    : "";
  if (mode.value === "cURL")
    return `base=${address}
curl -sS "$base/contents/generations/tasks" \\
  -H "Authorization: Bearer $XA_LLM_API_KEY" \\
  -H 'Content-Type: application/json' \\
  -d '{"model":${model},"content":[{"type":"text","text":"一只蓝色纸船漂过湖面"}],"duration":${duration},"generate_audio":false${spec}}'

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
    model=${model},
    content=[{"type": "text", "text": "一只蓝色纸船漂过湖面"}],
    duration=${duration}, generate_audio=False,${
      o
        ? `
    resolution="${o.resolutions[0]}", ratio="${o.ratio}", watermark=False,`
        : ""
    }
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
const frames = `# 替换为上游可访问的图片地址，只需要首帧时移除最后一项。
content = [
    {"type": "text", "text": "从清晨过渡到傍晚"},
    {"type": "image_url", "image_url": {"url": "https://example.com/start.jpg"}, "role": "first_frame"},
    {"type": "image_url", "image_url": {"url": "https://example.com/end.jpg"}, "role": "last_frame"},
]`;
const operations = [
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
    "方舟北京可取消排队任务，Krill 仅可删除终态任务。已发生的用量保留"
  ]
];
function changeModel(event: Event) {
  void router.push({ query: { model: (event.target as HTMLSelectElement).value } });
}
function changeKey(event: Event) {
  void router.replace({
    query: { model: props.model, keyId: (event.target as HTMLSelectElement).value }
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
            {{ key.name }} · {{ key.keyId.slice(0, 8) }}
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
        @click="journey.createFor({ destination: 'guide', model, client: 'http' })"
      >
        创建个人 Key
      </button>
      <router-link to="/llm/keys">管理 Key</router-link>
    </div>
    <p v-if="!catalog.videoEnabled">
      视频内测需要部署者明确授权。本账号可查看接入方法。
    </p>
    <p v-else-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!busy && !selected">
      请选择有此型号和渠道权限的个人 Key。重置密钥后请更新客户端配置。
    </p>
    <div class="base">
      <span>Base URL</span><code>{{ url }}</code
      ><CopyValue :value="url" label="Base URL" caption />
    </div>
    <p>
      内测仅记录视频生成 Token，平台钱包扣款为
      $0。生成可能产生上游费用，提交结果不确定时先在视频任务中核对。
    </p>
    <p v-if="options" class="llm-hint">
      当前渠道支持文生视频 {{ options.resolutions.join(" / ") }}。
      <template v-if="options.frameResolutions.length"
        >首帧和首尾帧支持 {{ options.frameResolutions.join(" / ") }}。</template
      >
      {{ options.duration }} 秒 · {{ options.ratio }} ·
      关闭声音和水印。暂不支持取消或删除。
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
      <div class="line">
        <span v-if="mode === 'Python SDK'"
          >安装 <code>pip install volcengine-ark-runtime==5.0.65</code></span
        ><CopyValue :value="sample" label="示例" caption />
      </div>
      <p>
        将个人密钥保存在环境变量 <code>XA_LLM_API_KEY</code> 中。可关闭 SDK
        自动重试，避免断线时重复创建。
      </p>
      <pre><code>{{sample}}</code></pre>
    </template>
    <template v-else>
      <div
        v-for="op in operations.filter((row) => !options || row[0] !== 'DELETE')"
        :key="op[0] + op[1]"
        class="route"
      >
        <strong>{{ op[0] }}</strong
        ><code>/contents/generations/tasks{{ op[1] }}</code
        ><span>{{ op[2] }}</span>
      </div>
      <p>
        模型 ID <code>{{ model }}</code
        >。规范使用 Bearer 认证，仅创建任务的 Key 可以访问该任务。
      </p>
    </template>
    <details v-if="options?.frameResolutions.length">
      <summary>首帧与首尾帧</summary>
      <p>
        选择 {{ options.frameResolutions.join(" / ") }}，使用上游可读取的 HTTPS
        图片链接。暂不支持 Base64、本地文件或其他参考素材。
      </p>
      <pre><code>{{ frames }}</code></pre>
    </details>
    <details v-else-if="!options">
      <summary>首帧、首尾帧与多模态参考</summary>
      <p>
        根据型号支持情况使用 image_url、video_url、audio_url 和
        reference_image、reference_video、reference_audio 角色。优先填写上游可访问的
        HTTPS 地址。小素材可用 Base64，整份请求默认上限 4 MiB。
      </p>
      <pre><code>{{example}}</code></pre>
      <p>
        时长、分辨率、画面比例、声音、水印和返回尾帧按所选上游规格传递。当前不支持
        callback_url、asset:// 或引用草稿任务。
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
        403 请核对内测资格、个人 Key 和渠道授权。404 请核对创建时使用的 Key 与任务
        ID。429 请等待已有任务结束。提交超时或收到 video_submission_unknown 时保存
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
