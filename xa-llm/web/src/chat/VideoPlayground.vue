<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from "vue";
import type { PersonalKey } from "../consumption/keys";
import { useWorkspaceApi, WorkspaceApiError } from "../shared/api";
import { useJourney } from "../shared/journey";
import {
  video,
  quoteSchema,
  statuses,
  videoPresets,
  billing,
  type VideoQuote,
  type VideoTask
} from "../shared/video";
import { chatSessionKey } from "./session";
import { utf8Bytes } from "./source";
import sample from "../../../provider-simulator/web/demo.mp4?url";

const props = defineProps<{
  base: string;
  models: string[];
  matches: PersonalKey[];
  preferred?: string;
  recent?: string;
  busy: boolean;
  error: string;
}>();
const emit = defineEmits<{ refresh: []; chosen: [key: PersonalKey] }>();
const session = inject(chatSessionKey)!;
const form = session.video;
const { request } = useWorkspaceApi();
const journey = useJourney();
const selected = computed(() => props.matches.find((k) => k.keyId === form.keyId));
watch(
  () => [props.models, props.preferred],
  () => {
    if (!form.model) form.model = props.models[0] ?? "";
    if (!form.keyId && props.preferred) form.keyId = props.preferred;
  },
  { immediate: true }
);
const quote = ref<VideoQuote>(),
  task = ref<VideoTask>();
const warning = ref(""),
  sending = ref(false),
  balance = ref("");
const pending = computed(
  () =>
    !!form.pending ||
    task.value?.status === "queued" ||
    task.value?.status === "running"
);
const presets = computed(() =>
  videoPresets(session.catalog.value?.modelProfiles?.[form.model])
);
const supported = computed(
  () =>
    presets.value.resolutions.includes(form.resolution) &&
    presets.value.ratios.includes(form.ratio) &&
    presets.value.durations.includes(form.duration)
);
watch(
  presets,
  (p) => {
    if (pending.value || sending.value) return;
    if (p.resolutions.length && !p.resolutions.includes(form.resolution))
      form.resolution = p.resolutions[0];
    if (p.ratios.length && !p.ratios.includes(form.ratio)) form.ratio = p.ratios[0];
    if (p.durations.length && !p.durations.includes(form.duration))
      form.duration = p.durations[0];
  },
  { immediate: true }
);
const canSend = computed(
  () =>
    supported.value &&
    !!quote.value &&
    !!selected.value &&
    !!form.prompt.trim() &&
    utf8Bytes(form.prompt) <= 4096 &&
    !sending.value &&
    !pending.value
);
const params = () => ({
  model: form.model,
  resolution: form.resolution,
  ratio: form.ratio,
  duration: form.duration
});
const life = new AbortController();
let poll: ReturnType<typeof setTimeout> | undefined;
let estimate: AbortController | undefined;
const problem = (err: unknown) =>
  err instanceof WorkspaceApiError ? err.message : "暂时无法核对，请查看视频任务。";
async function refresh() {
  try {
    const credits = (await request(props.base, life.signal, "/credits")) as {
      balance: { availablePoints: string };
    };
    if (!life.signal.aborted) balance.value = credits.balance.availablePoints;
  } catch {
    if (!life.signal.aborted) balance.value = "";
  }
}
watch(
  [
    selected,
    supported,
    () => form.resolution,
    () => form.ratio,
    () => form.duration,
    () => form.model,
    () => form.keyId
  ],
  (_, __, cleanup) => {
    estimate?.abort();
    quote.value = undefined;
    if (!selected.value || !supported.value || form.pending) return;
    const controller = (estimate = new AbortController());
    const timer = setTimeout(async () => {
      try {
        const data = await request(
          props.base,
          controller.signal,
          "/usage/videos/quote",
          { ...params(), content: [{ type: "text", text: "预估" }] },
          undefined,
          form.keyId
        );
        if (!controller.signal.aborted) quote.value = quoteSchema.parse(data);
      } catch (e) {
        if (!controller.signal.aborted) warning.value = problem(e);
      }
    }, 180);
    cleanup(() => {
      clearTimeout(timer);
      controller.abort();
    });
  },
  { immediate: true }
);
async function read(cancel = false) {
  clearTimeout(poll);
  const id = form.pending ? "cgt-" + form.pending.replaceAll("-", "") : form.task;
  if (!id || life.signal.aborted) return;
  try {
    const data = video.parse(
      await request(
        props.base,
        life.signal,
        "/usage/videos/" + id + (cancel ? "/cancel" : ""),
        cancel ? {} : undefined
      )
    );
    if (
      life.signal.aborted ||
      (form.pending ? "cgt-" + form.pending.replaceAll("-", "") : form.task) !== id
    )
      return;
    if (data.id !== id || data.keyId !== form.keyId || data.model !== form.model)
      throw new Error();
    const was = task.value?.status;
    task.value = data;
    form.task = id;
    form.pending = "";
    warning.value = "";
    if (was !== data.status) {
      session.creditEpoch.value++;
      refresh();
    }
    if (pending.value && !document.hidden) poll = setTimeout(() => void read(), 1000);
  } catch (e) {
    if (!life.signal.aborted) warning.value = problem(e);
  }
}
async function submit() {
  if (!canSend.value || !selected.value || !quote.value) return;
  const offer = quote.value;
  if (
    offer.mode === "paid" &&
    !window.confirm("本次模拟生成将预留 " + offer.reservedPoints + " 积分，确认提交？")
  )
    return;
  emit("chosen", selected.value);
  sending.value = true;
  warning.value = "";
  const requestId = (form.pending = crypto.randomUUID());
  const id = "cgt-" + requestId.replaceAll("-", "");
  try {
    const sent = video.parse(
      await request(
        props.base,
        life.signal,
        "/usage/videos/submit",
        {
          ...params(),
          requestId,
          version: offer.version,
          content: [{ type: "text", text: form.prompt }]
        },
        undefined,
        form.keyId
      )
    );
    if (life.signal.aborted) return;
    if (sent.id !== id || sent.keyId !== form.keyId || sent.model !== form.model)
      throw new Error();
    form.task = id;
    form.pending = "";
    await read();
  } catch (e) {
    if (life.signal.aborted) return;
    if (e instanceof WorkspaceApiError && e.status && e.status < 500) {
      form.pending = "";
      warning.value = problem(e);
      emit("refresh");
      refresh();
    } else {
      warning.value = "受理结果待核实，请核对原任务。";
      await read();
    }
  } finally {
    sending.value = false;
  }
}
watch([() => form.model, () => form.keyId], () => {
  if (form.pending) return;
  form.task = "";
  task.value = undefined;
  warning.value = "";
});
function visibleAgain() {
  clearTimeout(poll);
  if (!document.hidden && !sending.value && pending.value) void read();
}
onMounted(() => {
  refresh();
  if (form.task || form.pending) void read();
  document.addEventListener("visibilitychange", visibleAgain);
});
onBeforeUnmount(() => {
  document.removeEventListener("visibilitychange", visibleAgain);
  life.abort();
  estimate?.abort();
  clearTimeout(poll);
});
</script>

<template>
  <section class="video-play">
    <header>
      <b>文生视频 · 模拟体验</b
      ><router-link :to="{ path: '/llm/usage', query: { kind: 'video' } }"
        >视频任务记录 →</router-link
      >
    </header>
    <p v-if="warning || error" role="alert" class="llm-warning">
      {{ warning || error }}
    </p>
    <button
      v-if="form.pending || (warning && form.task)"
      class="llm-button"
      @click="read()"
    >
      核对原任务
    </button>
    <div class="columns">
      <form @submit.prevent="submit">
        <label
          >视频模型<select v-model="form.model" :disabled="pending || sending">
            <option v-for="m in models" :key="m" :value="m">
              {{ session.catalog.value?.modelDisplayNames?.[m] || m }}
            </option>
          </select></label
        >
        <label
          >个人 Key<select
            v-model="form.keyId"
            :disabled="pending || sending"
            aria-label="视频个人 Key"
          >
            <option disabled value="">选择个人 Key</option>
            <option v-for="key in matches" :key="key.keyId" :value="key.keyId">
              {{ key.name }} · {{ key.groupName
              }}{{ matches.length > 1 && recent === key.keyId ? " · 最近使用" : "" }}
            </option>
          </select></label
        >
        <button
          v-if="!busy && form.model && !matches.length"
          type="button"
          class="llm-button"
          @click="
            journey.createFor({
              model: form.model,
              group: form.group,
              destination: 'playground'
            })
          "
        >
          为视频创建 Key
        </button>
        <p v-if="!busy && !models.length">请先获取视频模型的消费授权。</p>
        <label
          >提示词<textarea
            v-model="form.prompt"
            rows="4"
            :disabled="pending || sending"
            placeholder="描述画面、动作和镜头…"
          />
        </label>
        <small v-if="utf8Bytes(form.prompt) > 4096" role="alert"
          >提示词不能超过 4 KiB。</small
        >
        <fieldset :disabled="pending || sending">
          <label
            >分辨率<select v-model="form.resolution">
              <option v-for="r in presets.resolutions" :key="r">{{ r }}</option>
            </select></label
          >
          <label
            >比例<select v-model="form.ratio">
              <option v-for="r in presets.ratios" :key="r">{{ r }}</option>
            </select></label
          >
          <label
            >时长<select v-model="form.duration">
              <option v-for="d in presets.durations" :key="d" :value="d">
                {{ d }} 秒
              </option>
            </select></label
          >
        </fieldset>
        <p v-if="form.model && !supported" role="alert">此型号没有可报价的模拟规格。</p>
        <div v-if="quote" class="estimate">
          <strong>预计预留 {{ quote.reservedPoints }} 积分</strong>
          <small
            >{{ quote.groupName }} · {{ quote.estimatedTokens?.toLocaleString() }} Token
            · {{ quote.unitPricePoints }} 积分 / 百万 × {{ quote.multiplier }}</small
          >
          <small>当前可用 {{ balance || "—" }} 积分</small>
        </div>
        <button v-if="!task" type="submit" :disabled="!canSend" class="solid-action">
          模拟生成视频
        </button>
        <button
          v-else-if="!pending"
          type="button"
          class="llm-button"
          @click="
            task = undefined;
            form.task = '';
            refresh();
          "
        >
          再次体验
        </button>
      </form>
      <article aria-live="polite">
        <template v-if="task">
          <header>
            <strong>{{ statuses[task.status] }}</strong>
            <button
              v-if="task.status === 'queued'"
              class="llm-button"
              @click="read(true)"
            >
              取消任务
            </button>
            <span v-else-if="task.status === 'running'">生成中无法取消</span>
            <span v-if="task.finishedAt"
              >耗时 {{ (task.finishedAt - task.submittedAt) / 1000 }} 秒</span
            >
          </header>
          <template v-if="task.status === 'succeeded'">
            <video
              controls
              playsinline
              preload="metadata"
              :src="sample"
              aria-label="模拟视频结果"
            />
            <small>固定模拟样片 · 2 秒 · 320 × 180 · 画面与提示词无关</small>
            <a :href="sample" download="xa-llm-sample.mp4">下载视频</a>
          </template>
          <strong
            >{{ task.details.resolution }} · {{ task.details.ratio }} ·
            {{ task.details.duration }} 秒</strong
          >
          <p>
            {{ billing[task.billing] }} ·
            {{
              task.receipt
                ? "实扣 " + task.receipt.debitedPoints
                : "预留 " + task.quote?.reservedPoints
            }}
            积分
            <template v-if="task.totalTokens">
              · {{ task.totalTokens.toLocaleString() }} 生成 Token</template
            >
          </p>
          <code>{{ task.id }}</code>
          <router-link
            :to="{
              path: '/llm/usage',
              query: { kind: 'video', key: task.keyId, videoTask: task.id }
            }"
            >查看任务详情 →</router-link
          >
        </template>
        <template v-else
          ><h3>预览生成结果</h3>
          <p>确认提交后查看进度。你也可以从视频任务记录返回。</p></template
        >
      </article>
    </div>
  </section>
</template>
<style scoped>
.video-play {
  padding: 20px;
  overflow: auto;
  border-top: 1px solid var(--rv-border);
  min-height: 0;
}
header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.columns {
  display: grid;
  grid-template-columns: minmax(250px, 2fr) minmax(0, 3fr);
  gap: 28px;
  margin-top: 22px;
}
form,
label,
.estimate,
article {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}
label {
  gap: 6px;
  font-size: 13px;
}
select,
textarea {
  padding: 10px;
  font: inherit;
  color: inherit;
  background: var(--rv-surface);
  border: 1px solid var(--rv-border);
  border-radius: 8px;
  resize: vertical;
}
fieldset {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  border: 0;
  padding: 0;
  margin: 0;
}
article,
.estimate {
  background: var(--rv-bg);
  padding: 18px;
  border-radius: 12px;
  overflow-wrap: anywhere;
}
article {
  align-items: stretch;
  justify-content: center;
  text-align: center;
  min-height: 230px;
}
video {
  display: block;
  width: 100%;
  max-height: 38vh;
  border-radius: 8px;
  background: #080b14;
}
small,
code,
p {
  margin: 0;
  color: var(--rv-text-secondary);
  font-size: 13px;
}
a {
  color: var(--rv-primary);
}
@media (max-width: 760px) {
  .columns {
    grid-template-columns: 1fr;
  }
  .video-play {
    padding: 12px;
  }
}
</style>
