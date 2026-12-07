<script setup lang="ts">
import {
  ElForm,
  ElFormItem,
  ElInputNumber,
  ElRadioButton,
  ElRadioGroup,
  ElTag
} from "element-plus";
import { computed, onBeforeUnmount, ref, toRefs, watch } from "vue";
import "element-plus/es/components/form/style/css";
import "element-plus/es/components/form-item/style/css";
import "element-plus/es/components/input-number/style/css";
import "element-plus/es/components/radio-group/style/css";
import "element-plus/es/components/radio-button/style/css";
import "element-plus/es/components/tag/style/css";
import { useTaskManagementStore, useRuntimeViewerConfig } from "@/runtime-context";
import WorkerGroupBindings from "@/components/WorkerGroupBindings.vue";
import TaskSupplyEditor from "@/components/TaskSupplyEditor.vue";
import GroupCapabilitiesCard from "@/task-workbench/components/GroupCapabilitiesCard.vue";
import { readSupply } from "@/task-management/supply";
import { refillSchema } from "@/runtime-viewer/schemas";
import { parseWorkerSelector } from "@/task-call-debug/model";
import {
  buildSeedItems,
  materializeTaskItems,
  parseSeedLines,
  parseJsonlItems,
  parsePayloadLines,
  requireItemCapability,
  suggestedSupply,
  MAX_TASK_SEED_BYTES
} from "@/task-management/model";
import type { ProjectGroup, ProjectTask } from "@/task-management/projects";
import type { TaskItemApiRequest } from "@/task-management/types";

const props = defineProps<{
  projectId: string;
  groups: ProjectGroup[];
  task?: ProjectTask;
  disabled: boolean;
  disabledReason?: string;
}>();
const emit = defineEmits<{ submitted: [taskId: string]; inspect: [taskId: string] }>();
const operations = useTaskManagementStore();
const runtimeConfig = useRuntimeViewerConfig();
const projectId = props.projectId;
const state = operations.project(projectId);
const draftKey = props.task?.taskId ?? "create";
const {
  caller,
  requestId,
  groupId,
  format,
  inputMode,
  pasteText,
  eventCode,
  payloadKey,
  executorName,
  queryInput,
  refillText,
  refillMode,
  supplyRows,
  priority,
  retries,
  file,
  content,
  inputError
} = toRefs(operations.draft(projectId, draftKey));
const ownReceipt = computed(() =>
  state.submissionKey === draftKey ? state.submission : undefined
);
const parsing = ref(false);
const dragging = ref(false);
const inputKey = ref(0);
const fileInputRef = ref<HTMLInputElement>();
let parseGeneration = 0;
let disposed = false;
const group = computed(() =>
  props.groups.find((g) => g.workerGroupId === groupId.value)
);
const frozen = computed(() => !!state.submission || operations.busy);
const selectedFunction = computed(() =>
  group.value?.matching.functions.find((fn) => fn.name === executorName.value)
);
const queryInputError = computed(() => {
  if (format.value === "jsonl") return "";
  try {
    const parsed: unknown = JSON.parse(queryInput.value);
    if (parsed === null) return "查询 input 不能为 null";
    if (executorName.value) {
      parseWorkerSelector(
        JSON.stringify({ executorName: executorName.value, input: parsed })
      );
    }
    return "";
  } catch (cause) {
    return cause instanceof Error ? cause.message : "查询 input 不是有效 JSON";
  }
});
const batchCount = computed(() => Math.ceil(validation.value.count / 100));

function fillQueryTemplate() {
  if (frozen.value) return;
  queryInput.value = executorName.value === "workerId" ? '"worker-123"' : "{}";
}

function insertJsonlSample() {
  if (frozen.value) return;
  inputMode.value = "paste";
  const sampleEvent =
    group.value?.workerGroup?.eventCodes[0] ?? "extension.worker.string.md5";
  const sampleFn = group.value?.matching.functions[0]?.name ?? "workerId";
  const sampleInput = sampleFn === "workerId" ? "worker-123" : {};
  const line = JSON.stringify({
    messageId: `sample-${Math.random().toString(36).slice(2, 8)}`,
    eventCode: sampleEvent,
    payload: { value: "hello" },
    workerSelector: { executorName: sampleFn, input: sampleInput }
  });
  pasteText.value = pasteText.value.trim()
    ? `${pasteText.value.trimEnd()}\n${line}`
    : line;
}

watch(
  () => [props.task?.taskId, props.groups] as const,
  () => {
    if (frozen.value || groupId.value) return;
    groupId.value =
      props.task?.task?.workerGroupId ??
      props.groups.find((g) => g.workerGroup)?.workerGroupId ??
      "";
  },
  { immediate: true }
);
watch(groupId, () => {
  if (frozen.value || !group.value) return;
  if (!group.value.workerGroup?.eventCodes.includes(eventCode.value))
    eventCode.value = "";
  if (!group.value.matching.functions.some((fn) => fn.name === executorName.value)) {
    executorName.value = "";
    queryInput.value = "{}";
  }
  supplyRows.value = supplyRows.value.filter((row) =>
    group.value!.matching.pools.includes(row.poolName)
  );
  try {
    refillText.value = JSON.stringify(
      refillSchema
        .parse(JSON.parse(refillText.value))
        .filter((row) => group.value!.matching.pools.includes(row.poolName)),
      null,
      2
    );
  } catch {
    /* Keep incomplete JSON for correction. */
  }
});
function supply() {
  return readSupply(
    {
      refillMode: refillMode.value,
      refillText: refillText.value,
      supplyRows: supplyRows.value
    },
    group.value?.matching.pools ?? []
  );
}
const supplySummary = computed(() => {
  try {
    const rows = props.task?.task?.refill ?? supply();
    return rows.length
      ? rows.map((row) => row.poolName + " · 目标 " + row.count).join("；")
      : "空供给 []";
  } catch {
    return "供给配置尚未有效";
  }
});
function applySuggestion() {
  if (!group.value || frozen.value) return;
  const rows = suggestedSupply(group.value, executorName.value);
  supplyRows.value = rows.map((row) => ({
    poolName: row.poolName,
    targetText: "{}",
    count: row.count
  }));
  refillText.value = JSON.stringify(rows, null, 2);
}
const bytes = computed(() =>
  inputMode.value === "paste"
    ? new TextEncoder().encode(pasteText.value).buffer
    : content.value
);
const validation = computed(() => {
  if (!bytes.value?.byteLength) return { count: 0, examples: [], error: "" };
  try {
    if (!group.value?.workerGroup) throw new Error("请选择已注册的 Group");
    if (format.value === "jsonl") {
      const raw = parseJsonlItems(bytes.value, group.value);
      if (!raw.length) throw new Error("输入至少需要一条 Item");
      return { count: raw.length, examples: raw.slice(0, 3), raw, error: "" };
    }
    const selector = parseWorkerSelector(
      JSON.stringify({
        executorName: executorName.value,
        input: JSON.parse(queryInput.value)
      })
    );
    requireItemCapability(group.value, eventCode.value, selector.executorName);
    if (format.value === "txt" && !payloadKey.value.trim())
      throw new Error("请填写 TXT 的 payload 字段");
    const seeds =
      format.value === "payload"
        ? parsePayloadLines(bytes.value)
        : buildSeedItems(parseSeedLines(bytes.value), payloadKey.value.trim());
    if (!seeds.length) throw new Error("输入至少需要一条 Item");
    return {
      count: seeds.length,
      examples: seeds.slice(0, 3).map((seed) => ({
        line: seed.lineNumber,
        eventCode: eventCode.value,
        workerSelector: selector,
        payload: seed.payload
      })),
      seeds,
      selector,
      error: ""
    };
  } catch (error) {
    return {
      count: 0,
      examples: [],
      error: error instanceof Error ? error.message : "输入无效"
    };
  }
});

async function loadSelectedFile(selected: File | undefined) {
  const generation = ++parseGeneration;
  file.value = selected;
  content.value = undefined;
  inputError.value = "";
  parsing.value = false;
  if (!selected) return;
  if (selected.size > MAX_TASK_SEED_BYTES) {
    inputError.value = "单次输入最多 1 MiB";
    return;
  }
  parsing.value = true;
  try {
    const buffer = await selected.arrayBuffer();
    if (generation !== parseGeneration) return;
    parseSeedLines(buffer);
    content.value = buffer;
  } catch (error) {
    if (generation === parseGeneration)
      inputError.value = error instanceof Error ? error.message : "文件读取失败";
  } finally {
    if (generation === parseGeneration) parsing.value = false;
  }
}

async function chooseFile(event: Event) {
  const selected = (event.target as HTMLInputElement).files?.[0];
  await loadSelectedFile(selected);
}

async function onDropFile(event: DragEvent) {
  dragging.value = false;
  if (frozen.value) return;
  const selected = event.dataTransfer?.files?.[0];
  if (selected) await loadSelectedFile(selected);
}

function clearFile() {
  if (frozen.value) return;
  file.value = undefined;
  content.value = undefined;
  inputError.value = "";
  inputKey.value++;
  parseGeneration++;
}

function formatBytes(size: number): string {
  if (size < 1024) return `${size} B`;
  return `${(size / 1024).toFixed(1)} KiB`;
}

watch(inputMode, () => {
  ++parseGeneration;
  parsing.value = false;
  inputError.value = "";
});
onBeforeUnmount(() => {
  disposed = true;
  ++parseGeneration;
});
async function submit() {
  inputError.value = "";
  if (props.disabled || frozen.value || parsing.value || !group.value?.workerGroup)
    return;
  try {
    const checked = validation.value;
    if (checked.error || !checked.count)
      throw new Error(checked.error || "请导入或粘贴输入数据");
    const refill = props.task ? [] : supply();
    if (
      !Number.isInteger(priority.value) ||
      priority.value < 0 ||
      priority.value > 99 ||
      !Number.isInteger(retries.value) ||
      retries.value < 0 ||
      retries.value > 98
    )
      throw new Error("Task 调度参数超出范围");
    // Capture before creation: navigation cannot change the admitted input.
    const event = eventCode.value;
    const importId = props.task ? crypto.randomUUID() : "";
    const items = checked.raw
      ? () => checked.raw!
      : (id: string): TaskItemApiRequest[] =>
          materializeTaskItems(
            importId ? id + "-" + importId : id,
            event,
            checked.seeds!,
            checked.selector!
          );
    const taskId = await operations.submit({
      caller: caller.value,
      projectId,
      create: props.task
        ? undefined
        : {
            projectId,
            workerGroupId: groupId.value,
            requestId: requestId.value,
            priority: priority.value,
            maxRetryTimes: retries.value,
            refill
          },
      existing: props.task,
      fresh: !props.disabled,
      fileName: inputMode.value === "file" ? file.value!.name : "粘贴输入",
      total: checked.count,
      items
    });
    if (taskId && !disposed) emit("submitted", taskId);
  } catch (error) {
    if (!disposed)
      inputError.value = error instanceof Error ? error.message : "输入无效";
  }
}
function reset() {
  if (operations.busy) return;
  operations.finishSubmission(projectId);
  file.value = undefined;
  content.value = undefined;
  pasteText.value = "";
  inputError.value = "";
  inputKey.value++;
  parseGeneration++;
}
</script>
<template>
  <el-form
    label-position="top"
    class="raw-task-form"
    :class="{ 'raw-task-form--drawer': !!task }"
    @submit.prevent="submit"
  >
    <el-alert
      v-if="disabled"
      :title="disabledReason || '当前读取或任务状态不允许提交，请刷新核对。'"
      type="warning"
      :closable="false"
    />

    <div :class="task ? 'tw-create-main' : 'tw-create-layout'">
      <div class="tw-create-main">
        <section class="tw-card">
          <header class="tw-card__header">
            <div class="tw-step-title">
              <span class="tw-step-badge">1</span>
              <h3>{{ task ? "目标任务与执行配置" : "执行目标与资源池供给" }}</h3>
            </div>
            <span class="raw-muted">调用方 · {{ caller.userId }}</span>
          </header>

          <el-form-item label="WorkerGroup">
            <el-select
              v-model="groupId"
              filterable
              :disabled="!!task || frozen"
              aria-label="WorkerGroup"
              placeholder="选择已注册 Group"
            >
              <el-option
                v-for="g in groups"
                :key="g.workerGroupId"
                :label="
                  g.workerGroup
                    ? `${g.workerGroupId}（${g.matching.pools.length} Pool · ${g.workerGroup.eventCodes.length} 事件）`
                    : `${g.workerGroupId}（未注册）`
                "
                :value="g.workerGroupId"
                :disabled="!g.workerGroup"
              />
            </el-select>
          </el-form-item>

          <template v-if="!task">
            <div class="raw-supply-heading">
              <strong>本 Task 的 Pool 供给</strong>
              <el-button
                size="small"
                :disabled="!selectedFunction || frozen || format === 'jsonl'"
                @click="applySuggestion"
                >应用所选查询的供给建议</el-button
              >
            </div>
            <TaskSupplyEditor
              v-model:mode="refillMode"
              v-model:text="refillText"
              v-model:rows="supplyRows"
              :pools="group?.matching.pools ?? []"
              :disabled="frozen"
              hint="供给目标是共享补给水位，不是并发数或独占额度。有限任务不限制单一 eventCode，请确保所用 Pool 已有对应供给。"
            />
            <details class="tw-fold tw-fold--boxed">
              <summary>
                高级调度参数（优先级 {{ priority }} · 最大重试 {{ retries }}）
              </summary>
              <div class="tw-form-grid raw-advanced-grid">
                <el-form-item label="Task 优先级（0–99）">
                  <el-input-number
                    v-model="priority"
                    :min="0"
                    :max="99"
                    :disabled="frozen"
                  />
                </el-form-item>
                <el-form-item label="最大重试次数（0–98）">
                  <el-input-number
                    v-model="retries"
                    :min="0"
                    :max="98"
                    :disabled="frozen"
                  />
                </el-form-item>
              </div>
            </details>
          </template>
          <p v-else class="raw-task-help">
            追加使用任务已保存的 Group 与供给（{{ supplySummary }}），任务配置保持不变。
          </p>
        </section>

        <section class="tw-card">
          <header class="tw-card__header">
            <div class="tw-step-title">
              <span class="tw-step-badge">2</span>
              <h3>输入数据与 Item 构造</h3>
            </div>
            <el-radio-group
              v-model="format"
              :disabled="frozen"
              size="small"
              aria-label="输入格式"
            >
              <el-radio-button value="payload">payload JSONL</el-radio-button
              ><el-radio-button value="txt">TXT 单字段</el-radio-button
              ><el-radio-button value="jsonl">完整 Item JSONL</el-radio-button>
            </el-radio-group>
          </header>

          <p v-if="format === 'payload'" class="raw-task-help">
            每行一个 payload JSON 对象（如
            <code>{"value":"hello"}</code>），统一套用下方事件与查询，<code
              >messageId</code
            >
            自动生成。
          </p>
          <p v-else-if="format === 'txt'" class="raw-task-help">
            每行原始文本映射为一个 payload
            字段（保留空行，不做业务去重），统一套用下方事件与查询。
          </p>
          <p v-else class="raw-task-help">
            每行填写完整
            Item（<code>messageId</code>、<code>eventCode</code>、<code>payload</code>、<code>workerSelector</code>，可选
            <code>priority</code> / <code>ttlMillis</code>）。支持同一 Task 内混用多个
            <code>eventCode</code> 与不同查询条件。
          </p>

          <div v-if="format !== 'jsonl'" class="raw-selector-box">
            <div class="tw-form-grid">
              <el-form-item label="执行事件（eventCode）">
                <el-select
                  v-model="eventCode"
                  filterable
                  :disabled="frozen"
                  placeholder="选择 Group 已声明的事件"
                  aria-label="执行事件"
                >
                  <el-option
                    v-for="event in group?.workerGroup?.eventCodes ?? []"
                    :key="event"
                    :label="event"
                    :value="event"
                  />
                </el-select>
              </el-form-item>
              <el-form-item label="Worker 查询函数（executorName）">
                <el-select
                  v-model="executorName"
                  filterable
                  :disabled="frozen"
                  placeholder="请选择查询函数"
                  aria-label="Item 查询函数"
                >
                  <el-option
                    v-for="fn in group?.matching.functions ?? []"
                    :key="fn.name"
                    :label="
                      fn.poolName ? `${fn.name}（Pool: ${fn.poolName}）` : fn.name
                    "
                    :value="fn.name"
                  />
                </el-select>
                <p class="raw-task-help">
                  {{
                    selectedFunction
                      ? selectedFunction.poolName
                        ? "消费 Pool · " + selectedFunction.poolName
                        : "独立身份查询，不消费 Pool"
                      : "选择后可查看对应 Pool"
                  }}
                </p>
              </el-form-item>
            </div>
            <div class="tw-form-grid">
              <el-form-item label="查询 input · 非 null JSON">
                <div class="raw-query-head">
                  <el-tag
                    v-if="!queryInputError"
                    type="success"
                    effect="light"
                    size="small"
                  >
                    JSON 有效
                  </el-tag>
                  <el-tag v-else type="danger" effect="light" size="small">
                    JSON 待修正
                  </el-tag>
                  <el-button
                    size="small"
                    link
                    :disabled="frozen"
                    @click="fillQueryTemplate"
                  >
                    填入{{ executorName === "workerId" ? ' "worker-123"' : " {}" }}
                  </el-button>
                </div>
                <el-input
                  v-model="queryInput"
                  type="textarea"
                  :rows="2"
                  :disabled="frozen"
                  aria-label="Item 查询参数"
                  class="raw-code"
                  placeholder='{} / [] / "worker-123"'
                />
                <p v-if="queryInputError" class="raw-inline-error" role="alert">
                  {{ queryInputError }}
                </p>
                <p v-else-if="executorName === 'workerId'" class="raw-task-help">
                  workerId 使用 JSON 字符串，如 <code>"worker-123"</code>。
                </p>
              </el-form-item>
              <el-form-item v-if="format === 'txt'" label="每行映射到 payload 字段">
                <el-input
                  v-model="payloadKey"
                  :disabled="frozen"
                  aria-label="TXT payload 字段"
                  placeholder="例如 value"
                />
              </el-form-item>
            </div>
          </div>

          <div class="raw-input-toolbar">
            <el-radio-group
              v-model="inputMode"
              :disabled="frozen"
              size="small"
              aria-label="输入来源"
            >
              <el-radio-button value="paste">粘贴输入</el-radio-button
              ><el-radio-button value="file">上传文件</el-radio-button>
            </el-radio-group>
            <div class="tw-button-row">
              <el-button
                v-if="format === 'jsonl'"
                size="small"
                :disabled="frozen"
                @click="insertJsonlSample"
              >
                插入当前 Group 示例行
              </el-button>
              <span class="raw-muted">UTF-8 · 最多 1 MiB / 10,000 行</span>
            </div>
          </div>

          <el-input
            v-if="inputMode === 'paste'"
            v-model="pasteText"
            class="raw-code"
            type="textarea"
            :rows="9"
            :disabled="frozen"
            aria-label="原始输入内容"
            :placeholder="
              format === 'jsonl'
                ? '{&quot;messageId&quot;:&quot;item-1&quot;,&quot;eventCode&quot;:&quot;...&quot;,&quot;payload&quot;:{&quot;value&quot;:&quot;hello&quot;},&quot;workerSelector&quot;:{&quot;executorName&quot;:&quot;workerId&quot;,&quot;input&quot;:&quot;worker-123&quot;}}'
                : format === 'payload'
                  ? '{&quot;value&quot;:&quot;hello&quot;}'
                  : '每行一条文本'
            "
          />

          <div
            v-else
            class="tw-dropzone"
            :class="{ 'is-dragging': dragging, 'is-disabled': frozen }"
            @dragover.prevent="dragging = !frozen"
            @dragleave.prevent="dragging = false"
            @drop.prevent="onDropFile"
            @click="!frozen && fileInputRef?.click()"
          >
            <input
              ref="fileInputRef"
              :key="inputKey"
              type="file"
              class="tw-dropzone__input"
              :accept="format === 'txt' ? '.txt' : '.jsonl,.ndjson,.txt'"
              :disabled="frozen"
              aria-label="原始任务文件"
              @change="chooseFile"
              @click.stop
            />
            <template v-if="file">
              <strong class="tw-dropzone__name">{{ file.name }}</strong>
              <span class="raw-muted">
                {{ formatBytes(file.size) }} · {{ parsing ? "正在读取…" : "已就绪" }}
              </span>
              <el-button size="small" :disabled="frozen" @click.stop="clearFile">
                清除文件
              </el-button>
            </template>
            <template v-else>
              <strong>点击选择或拖拽文件到此处</strong>
              <span class="raw-muted">
                支持 {{ format === "txt" ? ".txt" : ".jsonl / .ndjson / .txt" }} · 最大
                1 MiB
              </span>
            </template>
          </div>

          <el-alert
            v-if="validation.error"
            :title="validation.error"
            type="error"
            :closable="false"
            role="alert"
          />
        </section>
      </div>

      <aside :class="task ? 'tw-create-main' : 'tw-create-rail'">
        <section class="tw-card tw-rail-summary">
          <header class="tw-card__header">
            <h3>提交摘要</h3>
            <el-tag
              v-if="validation.count > 0 && !validation.error"
              type="success"
              effect="light"
              size="small"
            >
              就绪 · {{ validation.count }} 条
            </el-tag>
            <el-tag
              v-else-if="validation.error"
              type="danger"
              effect="light"
              size="small"
            >
              待修正
            </el-tag>
            <el-tag v-else type="info" effect="light" size="small">等待输入</el-tag>
          </header>

          <dl class="tw-slot-grid">
            <div>
              <dt>WorkerGroup</dt>
              <dd>
                <code>{{ groupId || "未选择" }}</code>
              </dd>
            </div>
            <div>
              <dt>有效输入</dt>
              <dd>
                <strong>{{ validation.count }}</strong> 条{{
                  batchCount > 0 ? `（约 ${batchCount} 批）` : ""
                }}
              </dd>
            </div>
            <div>
              <dt>Task 供给</dt>
              <dd>{{ supplySummary }}</dd>
            </div>
            <div>
              <dt>事件 / 查询</dt>
              <dd>
                {{
                  format === "jsonl"
                    ? "按每行 Item 独立指定"
                    : `${eventCode || "未选事件"} / ${executorName || "未选查询"}`
                }}
              </dd>
            </div>
          </dl>

          <p class="raw-muted">每批最多 100 Items · 整份校验后导入，默认待审核。</p>

          <details v-if="validation.examples.length" class="tw-fold tw-fold--boxed">
            <summary>转换预览 · 前 {{ validation.examples.length }} 条</summary>
            <pre class="raw-code raw-input-examples">{{
              JSON.stringify(validation.examples, null, 2)
            }}</pre>
          </details>

          <el-alert
            v-if="inputError"
            :title="inputError"
            type="error"
            :closable="false"
            role="alert"
          />

          <section v-if="ownReceipt" class="raw-receipt" aria-label="本会话提交回执">
            <p>
              已确认 {{ ownReceipt.applied }} · 拒绝 {{ ownReceipt.rejected }} · 未确认
              {{ ownReceipt.unconfirmed }} · 未提交 {{ ownReceipt.notSubmitted }}
            </p>
            <p v-if="ownReceipt.error" class="raw-inline-error" role="alert">
              {{ ownReceipt.error }} 不会自动重建、重传或批准。
            </p>
            <div class="tw-button-row">
              <el-button
                v-if="ownReceipt.taskId"
                type="primary"
                size="small"
                @click="emit('inspect', ownReceipt.taskId)"
              >
                查看已知任务
              </el-button>
              <el-button size="small" :disabled="operations.busy" @click="reset">
                结束本次提交并清空输入
              </el-button>
            </div>
            <p class="raw-task-help">
              结束提交仅清理本地输入，不关闭任务。业务 requestId 固定本次创建身份；HTTP
              X-Request-Id 仅用于诊断。
            </p>
          </section>

          <el-button
            v-else-if="!state.submission"
            type="primary"
            native-type="submit"
            :loading="operations.busy || parsing"
            :disabled="disabled || !validation.count || frozen"
          >
            {{ task ? "追加 Items，待审核" : "创建并导入，待审核" }}
          </el-button>
          <p v-else class="raw-task-help">请先处理本 Project 的上一笔提交。</p>
        </section>

        <GroupCapabilitiesCard
          v-if="!task"
          :group="group"
          :group-id="groupId"
          compact
        />

        <WorkerGroupBindings
          v-if="groupId"
          :worker-group-id="groupId"
          :config="runtimeConfig"
          compact
          :event-code="format === 'jsonl' ? undefined : eventCode"
        />
      </aside>
    </div>
  </el-form>
</template>
<style scoped>
.raw-task-form {
  display: grid;
  gap: 14px;
  min-width: 0;
}
.raw-task-form :deep(.el-form-item) {
  margin-bottom: 0;
}
.raw-task-form :deep(.el-select) {
  width: 100%;
}
.raw-task-help {
  color: var(--rv-text-secondary, var(--el-text-color-secondary));
  font-size: 12px;
  line-height: 1.55;
  margin: 0;
}
.raw-code,
.raw-code :deep(textarea),
.raw-code :deep(input) {
  font-family: var(--el-font-family-monospace, ui-monospace, Consolas, monospace);
}
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.raw-input-examples {
  max-height: 240px;
  overflow: auto;
  margin: 8px 0 0;
  font-size: 12px;
}
.raw-supply-heading,
.raw-input-toolbar,
.raw-query-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
}
.raw-query-head {
  margin-bottom: 6px;
}
.raw-selector-box {
  display: grid;
  gap: 12px;
  padding: 12px 14px;
  background: var(--rv-bg, var(--el-fill-color-lighter));
  border: 1px solid var(--rv-border, var(--el-border-color-light));
  border-radius: 8px;
}
.raw-advanced-grid {
  margin-top: 12px;
}
.raw-inline-error {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--el-color-danger);
}
.raw-receipt {
  display: grid;
  gap: 8px;
  padding: 10px 12px;
  background: var(--rv-bg, var(--el-fill-color-lighter));
  border: 1px solid var(--rv-border, var(--el-border-color-light));
  border-radius: 8px;
  font-size: 12px;
}
.raw-receipt p {
  margin: 0;
}
</style>
