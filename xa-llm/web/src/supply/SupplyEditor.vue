<script setup lang="ts">
import { computed, inject, onBeforeUnmount, ref, watch } from "vue";
import { onBeforeRouteLeave, onBeforeRouteUpdate } from "vue-router";
import { ElInputNumber, ElDialog, ElDrawer, ElMessage } from "element-plus";
import { useWorkspaceApi } from "../shared/api";
import { previewModeKey } from "../shared/context";
import { suggestId, type Pair } from "./onboarding";
import {
  nativeName,
  routeEntries,
  type ModelScope,
  type Protocol
} from "../shared/protocols";
import AccountTargets from "./AccountTargets.vue";
import ProtocolModels from "./ProtocolModels.vue";
import type { Directory } from "./definitions";
import MappingFields from "./MappingFields.vue";
import InstanceFields from "./InstanceFields.vue";
import AccountChannel from "./AccountChannel.vue";
import { validId, validMapping } from "./summary";
import { singleVideoLookup, validEndpoint } from "./draft";
import {
  online,
  accountScope,
  accountTargets,
  validTargets,
  type InstalledChannel,
  SupplyFailure,
  modeLabel,
  quotaPreset,
  magpiePolicy,
  type MagpieReading,
  presetLabel,
  type QuotaSettings,
  type Management,
  type EditSupply,
  type Verification
} from "./managed";
import type { Model } from "../shared/observations";

class InputError extends Error {}
export type AccountDraft = {
  id: string;
  count: number;
  usage: string;
  models: string[];
  modelsByProtocol?: ModelScope;
};
const props = defineProps<{
  view: Management;
  edit: EditSupply;
  catalog: Model[];
  directory?: Directory;
  base: string;
  adding?: {
    planned?: Record<string, Pair>;
    definition?: string;
    description?: string;
    draft?: AccountDraft;
    name: string;
    usage?: string;
    model?: string;
    candidates: string[];
    setup?: {
      issue?: string;
      target: InstalledChannel;
      prepare: (signal: AbortSignal) => Promise<Management>;
      configure?: boolean;
      dirty?: boolean;
    };
  };
  back?: boolean;
  guided?: boolean;
  versionDiff?: boolean;
}>();
const emit = defineEmits<{
  close: [];
  previous: [AccountDraft, string?];
  extend: [AccountDraft];
  prepared: [Management, AccountDraft];
  verified: [string, string];
  refresh: [];
  saved: [Management, string, string];
}>();
const { transport, supply } = useWorkspaceApi();
const demo = inject(previewModeKey, false);
const controller = new AbortController();
const initial = props.view;
const { action } = props.edit;
const draft = props.adding?.draft;
const setup = props.adding?.setup;
const scopeOnly = !!props.edit.scopeOnly;
const id = ref(
  draft?.id ||
    props.edit.id ||
    suggestId(props.adding?.definition || props.edit.channel || "account", {
      ...initial.providers,
      ...Object.fromEntries((initial.retiredIds ?? []).map((id) => [id, true]))
    })
);
const old =
  action !== "remove-channel" && props.edit.id
    ? initial.providers[props.edit.id]
    : undefined;
const channel = ref(
  action === "remove-channel"
    ? id.value
    : (old?.apiProvider ??
        props.edit.channel ??
        Object.keys(initial.apiProviders)[0] ??
        "")
);
const route = computed(() =>
  Object.hasOwn(initial.apiProviders, channel.value)
    ? initial.apiProviders[channel.value]
    : props.adding?.setup?.target
);
const awaitingTarget = computed(() => !!props.adding && !route.value);
const needsSelection = computed(
  () => !!props.adding && !props.adding.candidates.length
);
const endpoint = ref("");
const auth = ref("bearer");
const pairs = ref([["", ""]]);
const count = ref(old?.maxParallel ?? draft?.count ?? 1);
const usage = ref(old?.usageType ?? draft?.usage ?? props.adding?.usage ?? "");
const available = computed<ModelScope>(() => {
  const c = route.value;
  if (!c) return {};
  return Object.fromEntries(
    Object.entries(accountScope(c)).flatMap(([p, ids]) => {
      const subset = ids.filter(
        (m) => !props.adding || props.adding.candidates.includes(m)
      );
      return subset.length ? [[p, subset]] : [];
    })
  );
});
function defaultScope(): ModelScope {
  const draft = props.adding?.draft;
  if (!route.value) return {};
  if (old) return accountScope(route.value, old);
  const choices = available.value;
  const mixed = !!choices.seedance && Object.keys(choices).length > 1;
  const wanted = props.adding?.model;
  if (mixed && !wanted && !draft?.modelsByProtocol) return {};
  return Object.fromEntries(
    routeEntries(route.value).flatMap(([p]) => {
      const ids = choices[p]?.filter((m) =>
        draft?.modelsByProtocol
          ? draft.modelsByProtocol[p]?.includes(m)
          : wanted
            ? m === wanted
            : draft?.models.length
              ? draft.models.includes(m)
              : !!route.value?.protocols
      );
      return ids?.length ? [[p, ids]] : [];
    })
  );
}
const scope = ref<ModelScope>(defaultScope());
const models = computed({
  get: () => [...new Set(Object.values(scope.value).flat())],
  set: (values: string[]) => {
    const c = route.value;
    if (c && !c.protocols)
      scope.value = { [c.protocol ?? "anthropic_messages"]: values };
  }
});
const protocolSelection = computed(
  () => !!route.value?.protocols && (action === "create" || scopeOnly)
);
const targets = computed(() => {
  const c = route.value;
  if (!c) return [];
  return accountTargets(
    c,
    props.adding?.setup || (!c.protocols && !models.value.length)
      ? accountScope(c)
      : scope.value
  );
});
const isRegistered = (m: string) =>
  props.directory
    ? Object.hasOwn(props.directory.actualModels, m)
    : modelInfo.value.has(m);
const modelInfo = computed(() => new Map(props.catalog.map((m) => [m.modelId, m])));
function modelLabel(id: string) {
  const definition = props.directory?.actualModels[id];
  const maker = definition?.modelProvider || props.adding?.planned?.[id]?.maker;
  const name = maker
    ? (props.directory?.modelProviders[maker]?.displayName ?? maker)
    : modelInfo.value.get(id)?.modelProvider;
  return name ?? "厂商未指定";
}
function modelName(id: string) {
  return (
    props.directory?.actualModels[id]?.displayName ||
    props.adding?.planned?.[id]?.displayName ||
    id
  );
}
function leaveAccount() {
  key.value = "";
  visible.value = false;
  confirmed.value = false;
  return {
    id: id.value,
    count: count.value,
    usage: usage.value,
    models: [...models.value],
    modelsByProtocol: scope.value
  };
}
function previous(selection?: string) {
  emit("previous", leaveAccount(), selection);
}
const stopVideo = ref(old?.video?.stopped ?? false);
const changeVideo = computed(
  () => !!old?.video && stopVideo.value !== old.video.stopped
);
const verifiable = computed(() =>
  targets.value.filter((t) => Object.keys(t.modelMapping).some(isRegistered))
);
const protocol = ref<Protocol>(verifiable.value[0]?.protocol ?? "anthropic_messages");
const selectedTarget = computed(() =>
  verifiable.value.find((t) => t.protocol === protocol.value)
);
const allowed = computed(() =>
  Object.keys(selectedTarget.value?.modelMapping ?? {}).filter(isRegistered)
);
const model = ref(allowed.value[0] ?? "");
const shownTargets = computed(() =>
  action === "verify"
    ? selectedTarget.value
      ? [selectedTarget.value]
      : []
    : targets.value
);
const visible = ref(false);
const key = ref("");
function suggestedCredential() {
  if (!channel.value) return "";
  return (
    "演示凭据 " +
    "ABCD"[
      Object.values(initial.providers).filter((p) => p.apiProvider === channel.value)
        .length % 4
    ]
  );
}
const credential = ref(suggestedCredential());
const confirmed = ref(false);
const maxCount = computed(
  () =>
    15000 -
    Object.values(initial.providers).reduce((sum, p) => sum + p.maxParallel, 0) +
    (old?.maxParallel ?? 0)
);
const countValid = computed(
  () =>
    Number.isInteger(count.value) && count.value > 0 && count.value <= maxCount.value
);
function searchLabel(m: string) {
  return modelName(m) + " " + modelLabel(m);
}
const hint = computed(() => {
  if (awaitingTarget.value)
    return props.adding?.definition ? "请选择本机配置" : "选择渠道后可设置凭据和模型";
  if (targetIssue.value) return targetIssue.value;
  if (props.adding?.setup) return "先在本机确认服务目标，无需填写 Key";
  if (!models.value.length) return "请选择账号用途和供给模型";
  if (!validId(id.value)) return "请核对账号 ID";
  if (needsKey.value && !demo && !key.value) return "请填写上游 API Key";

  if (!countValid.value)
    return maxCount.value > 0
      ? "可分配并发为 1 至 " + maxCount.value
      : "Host 并发预算已用完";
  return (
    models.value.length +
    " 个模型共享 " +
    count.value +
    " 并发" +
    (confirmed.value ? "" : " · 请核对上游地址及资源使用条件")
  );
});
const saving = ref(false),
  dirty = ref(props.adding?.setup?.dirty ?? false),
  busy = ref(false),
  stale = ref(false),
  error = ref("");
watch(
  [id, models, count, usage, credential, key],
  () => {
    confirmed.value = false;
  },
  { flush: "sync" }
);
watch(
  () => props.edit.channel,
  (next) => {
    if (!props.adding) return;
    const saved = props.adding.draft;
    channel.value = next ?? "";
    id.value =
      saved?.id ||
      suggestId(props.adding.definition || channel.value || "account", {
        ...initial.providers,
        ...Object.fromEntries((initial.retiredIds ?? []).map((id) => [id, true]))
      });
    count.value = saved?.count ?? count.value;
    usage.value = saved?.usage ?? props.adding.usage ?? "";
    credential.value = suggestedCredential();
  }
);
watch(channel, () => {
  key.value = "";
  visible.value = confirmed.value = false;
  scope.value = defaultScope();
  error.value = "";
});
const recovery = ref("");
const setupFailed = ref(false);
async function checkSaved() {
  if (saving.value) return;
  if (action !== "create" || setupFailed.value) {
    emit("refresh");
    return;
  }
  saving.value = true;
  try {
    const current = await online(props.base, controller.signal, transport)();
    if (controller.signal.aborted) return;
    if (
      !current ||
      !("providers" in current) ||
      !current.available ||
      current.hostKey !== initial.hostKey
    )
      throw new SupplyFailure("unknown");
    const p = current.providers[id.value];
    recovery.value = p
      ? "已找到该账号 · " +
        p.models.join("、") +
        " · 并发 " +
        p.maxParallel +
        (needsKey.value
          ? "。密钥无法回读，请核对账号详情。"
          : "。请核对免认证账号详情。")
      : "当前 Host 未查到这份账号。请核对已保存的渠道，确认后再继续。";
  } catch {
    recovery.value = "未能读取当前 Host，请稍后重新核对。";
  } finally {
    saving.value = false;
  }
}
const verification = ref<Verification>();
const checks = ref<Record<string, Verification>>({});
watch(protocol, () => {
  model.value = allowed.value[0] ?? "";
  verification.value = undefined;
});
watch(model, () => {
  verification.value = undefined;
  error.value = "";
});
const quotaOnly = !!props.edit.quotaOnly;
const editing = action === "create" || (action === "configure" && !quotaOnly);
const preset = computed(() => quotaPreset(initial, route.value) ?? old?.quota?.source);
const magpieAllowed = computed(() => quotaPreset(initial, route.value) === "magpie");
const selected = ref<string[]>([...(old?.quota?.accountWindows ?? [])]);
const scopeConfirmed = ref(false);
const reading = ref<MagpieReading>();
const quotaNotice = ref("");
if (quotaOnly && magpieAllowed.value && old?.enabled && old.quota?.mode !== "off")
  void loadReading();
async function loadReading() {
  try {
    const summary = await supply(props.base, controller.signal, "/cooldowns/observe", {
      hostKey: initial.hostKey,
      providerId: id.value,
      builtIn: true
    });
    const { protection } = magpiePolicy.parse(summary);
    if (
      protection?.magpie &&
      ["ok", "account_changed", "incomplete_windows"].includes(protection.queryStatus)
    ) {
      const sample = protection.magpie;
      reading.value = sample;
      selected.value = selected.value.filter((k) =>
        sample.candidates.some((w) => w.id === k)
      );
    } else quotaNotice.value = "暂时没有可保护的窗口。请在调度冷却中查看最近查询状态。";
  } catch {
    quotaNotice.value = "暂时无法取得订阅窗口，请核对实例和权限。";
  }
}
const mode = ref<QuotaSettings["mode"]>(old?.quota?.mode ?? "off");
const withReference = ref(old?.quota?.referenceBalance != null);
const currency = ref(old?.quota?.currency ?? "CNY");
const amount = ref(old?.quota?.referenceBalance?.toString() ?? "");
watch(channel, () => {
  mode.value = "off";
  withReference.value = false;
  amount.value = "";
});
function quotaInput(): QuotaSettings {
  if (mode.value === "off") return { mode: "off" };
  if (preset.value === "magpie") {
    if (!magpieAllowed.value) throw new InputError("部署未授权读取此网关");
    if (mode.value === "observe") return { mode: "observe", source: "magpie" };
    if (!scopeConfirmed.value || !selected.value.length || !reading.value)
      throw new InputError("请选择窗口并确认覆盖全部模型");
    return { mode: "protect", source: "magpie", accountWindows: selected.value };
  }
  if (!initial.officialEnabled || !preset.value)
    throw new InputError("当前渠道未启用官方额度查询");
  if (preset.value === "deepseek" && withReference.value) {
    const referenceBalance = Number(amount.value);
    if (!Number.isFinite(referenceBalance) || referenceBalance <= 0)
      throw new InputError("请填写正数参考金额");
    return { mode: mode.value, currency: currency.value, referenceBalance };
  }
  return { mode: mode.value };
}
const locked = !!initial.requireQualifiedChannels && action === "configure";
const needsKey = computed(
  () =>
    !props.adding?.setup &&
    (action === "create" || props.edit.replace) &&
    targets.value.some((t) => t.authentication !== "none")
);
const targetIssue = computed(
  () =>
    props.adding?.setup?.issue ||
    (route.value &&
    !props.adding?.setup &&
    models.value.length &&
    !validTargets(route.value, scope.value)
      ? "模型范围或目标地址不完整，请重新核对配置。"
      : "") ||
    (action !== "retire" &&
    action !== "disable" &&
    old?.restriction &&
    ["private_disabled", "private_http_disabled"].includes(old.restriction)
      ? new SupplyFailure(old.restriction).message
      : "")
);
watch(
  () =>
    JSON.stringify(
      shownTargets.value.map((t) => [t.protocol, t.endpoint, t.authentication])
    ),
  () => {
    key.value = "";
    confirmed.value = visible.value = false;
    error.value = "";
  }
);
const title = {
  channel: "新建本机服务",
  create: setup ? "确认本机配置" : "添加账号",
  enable: "启用实例",
  disable: "停用实例",
  retire: "删除账号",
  "remove-channel": "删除空渠道",
  verify: "验证上游",
  configure: scopeOnly
    ? "调整协议与型号"
    : quotaOnly
      ? "额度设置"
      : needsKey.value
        ? "替换 API Key"
        : locked
          ? "调整并发"
          : "编辑配置"
}[action];
const submitTitle = {
  channel: "创建渠道",
  create: setup ? "确认并继续" : "保存账号",
  enable: "启用并参与调度",
  disable: "停用并排空",
  retire: "确认删除账号",
  "remove-channel": "确认删除空渠道",
  verify: "确认验证一次",
  configure: quotaOnly ? "保存额度设置" : old?.enabled ? "保存并恢复服务" : "保存修改"
}[action];
const reasons: Record<string, string> = {
  authentication: "认证失败或权限不足",
  not_found: "地址或模型不可用",
  rate_limit: "供应商限流",
  upstream: "上游服务异常",
  network: "无法完成上游连接，请核对 Host 网络、目标地址和端口",
  address: "地址受限或无法解析",
  timeout: "请求超时，结果未确认",
  invalid_response: "响应格式或大小不符合要求",
  rejected: "请求被拒绝"
};
function discard() {
  return (
    !saving.value &&
    (stale.value || !dirty.value || window.confirm("放弃当前未保存的修改？"))
  );
}
function close() {
  if (discard()) {
    key.value = "";
    emit("close");
  }
}
onBeforeRouteLeave(discard);
onBeforeRouteUpdate(discard);
onBeforeUnmount(() => {
  controller.abort();
  key.value = "";
});
function input(edit: EditSupply) {
  const instanceId = id.value;
  const data: Record<string, unknown> = { revision: initial.revision };
  if (!validId(instanceId)) throw new InputError("账号标识无效，请刷新核对");
  if (edit.action === "retire" || edit.action === "remove-channel") {
    return { ...data, confirmation: instanceId };
  }
  if (edit.quotaOnly) {
    data.quota = quotaInput();
    if (preset.value === "magpie" && mode.value === "protect")
      data.confirmation = reading.value?.confirmation;
    return data;
  }
  if (edit.action === "create" && mode.value !== "off") data.quota = quotaInput();
  if (edit.action === "channel") {
    const mapping = Object.fromEntries(pairs.value);
    if (
      !validEndpoint(endpoint.value) ||
      !endpoint.value.startsWith("https:") ||
      new URL(endpoint.value).port
    )
      throw new InputError("请填写完整的公网 HTTPS 请求地址，使用 443 端口");
    if (Object.keys(mapping).length !== pairs.value.length || !validMapping(mapping))
      throw new InputError("请填写 1–100 组有效、唯一且不串联的映射");
    Object.assign(data, {
      id: instanceId,
      endpoint: endpoint.value,
      authentication: auth.value,
      modelMapping: mapping
    });
  } else if (edit.action === "verify") {
    if (!allowed.value.includes(model.value))
      throw new InputError("没有可验证的已授权模型");
    data.model = model.value;
    data.protocol = protocol.value;
  } else if (edit.action === "create" || edit.action === "configure") {
    if (!route.value || needsSelection.value)
      throw new InputError("请选择可供给模型的 API 渠道");
    if (
      ((!locked || needsKey.value || scopeOnly) && !confirmed.value) ||
      !validTargets(route.value, scope.value) ||
      !models.value.every((m) => !props.adding || props.adding.candidates.includes(m))
    )
      throw new InputError("请选择模型并确认使用条件");
    if (scopeOnly) return { ...data, modelsByProtocol: scope.value };
    if (!countValid.value)
      throw new InputError("实例预算须为正整数，Host 合计不超过 15000");
    if (locked) {
      if (changeVideo.value) data.stopVideo = stopVideo.value;
      else if (!needsKey.value) data.maxParallel = count.value;
    } else
      Object.assign(data, {
        maxParallel: count.value,
        ...(route.value.protocols
          ? { modelsByProtocol: scope.value }
          : { models: models.value }),
        usageType: usage.value
      });
    if (edit.action === "create")
      Object.assign(data, { id: instanceId, apiProvider: channel.value });
    if (needsKey.value) {
      if (demo) data.demoCredential = credential.value;
      else {
        if (!/^[!-~]{1,4096}$/.test(key.value))
          throw new InputError("请检查 Key 的长度和格式");
        data.apiKey = key.value;
      }
    }
  }
  return data;
}
async function submit(stop = false) {
  if (saving.value || stale.value) return;
  const edit: EditSupply = stop ? { action: "disable", id: id.value } : props.edit;
  saving.value = true;
  error.value = "";
  busy.value = false;
  verification.value = undefined;
  let preparing = false;
  try {
    if (!stop && targetIssue.value) throw new InputError(targetIssue.value);
    if (
      props.view.revision !== initial.revision ||
      props.view.hostKey !== initial.hostKey
    )
      throw new SupplyFailure("revision_conflict");
    if (props.adding?.setup) {
      if (!confirmed.value || awaitingTarget.value)
        throw new InputError("请确认渠道目标");
      preparing = true;
      const prepared = await props.adding.setup.prepare(controller.signal);
      if (!controller.signal.aborted) {
        dirty.value = false;
        emit("prepared", prepared, leaveAccount());
      }
      return;
    }
    const body = input(edit);
    key.value = "";
    visible.value = false;
    const result = await online(props.base, controller.signal, transport)(edit, body);
    if (controller.signal.aborted) return;
    if (!result) throw new SupplyFailure("unknown");
    dirty.value = false;
    if ("passed" in result) {
      verification.value = result;
      const pair = nativeName(protocol.value) + " · " + model.value;
      checks.value[pair] = result;
      emit("verified", pair, result.passed ? "通过" : "未通过");
      return;
    }
    if (!props.guided && !props.adding)
      ElMessage.success(
        edit.action === "retire"
          ? "账号已删除，原 ID 已保留"
          : edit.action === "remove-channel"
            ? "已删除本机空渠道"
            : edit.action === "channel"
              ? "渠道已创建"
              : edit.action === "create"
                ? "实例已保存，默认停用"
                : stop
                  ? "已停止接收，请排空后重新编辑"
                  : "已更新，请核对当前路由"
      );
    emit(
      "saved",
      result,
      id.value,
      edit.action === "channel" ? "channels" : "instances"
    );
  } catch (e) {
    if (controller.signal.aborted) return;
    // An explicit destination rejection precedes the Host write. A lost reply
    // or a revision conflict still requires readback before any further action.
    if (
      preparing &&
      e instanceof SupplyFailure &&
      [
        "endpoint_invalid",
        "dns_unresolved",
        "dns_proxy",
        "address_mixed",
        "address_restricted",
        "private_http_disabled"
      ].includes(e.code)
    ) {
      confirmed.value = false;
      error.value =
        e.message +
        " 账号未提交。" +
        (needsKey.value ? "上游 API Key 已清空。" : "") +
        "可直接更正服务地址，重新核对后保存。";
      return;
    }
    busy.value =
      e instanceof SupplyFailure &&
      e.code === "busy" &&
      action === "configure" &&
      !!old?.enabled;
    setupFailed.value = preparing;
    stale.value =
      preparing ||
      (!!props.adding?.setup && !(e instanceof InputError)) ||
      !(e instanceof SupplyFailure || e instanceof InputError) ||
      (e instanceof SupplyFailure &&
        [
          "unknown",
          "invalid_request",
          "revision_conflict",
          "install_failed",
          "save_failed",
          "storage_unavailable"
        ].includes(e.code));
    error.value =
      e instanceof SupplyFailure || e instanceof InputError
        ? e.message
        : "请求结果未确认，请关闭后刷新，不要重复提交。";
    if (preparing) {
      if (e instanceof SupplyFailure && e.code === "address")
        error.value =
          "Host 无法解析渠道地址或解析结果不符合公网限制。请核对该 Host 的 DNS 与公网访问条件。";
      error.value += needsKey.value
        ? " 账号未提交，上游 API Key 已清空。请重新读取渠道配置。"
        : " 账号未提交。请重新读取渠道配置。";
    } else if (stale.value && action === "create") {
      if (props.adding) error.value += " 已保存的配置会保留。";
      error.value += " 核对账号 ID · " + id.value;
    }
    if (stale.value) confirmed.value = false;
  } finally {
    key.value = "";
    saving.value = false;
  }
}
</script>
<template>
  <component
    :is="adding ? ElDialog : ElDrawer"
    class="xa-detail"
    :class="{ 'xa-form-dialog': !!adding }"
    :title="title"
    :close-on-click-modal="false"
    :model-value="true"
    v-bind="
      adding
        ? { width: 'min(836px, 96vw)', top: 'min(5vh,44px)' }
        : { size: 'min(600px,100%)' }
    "
    :before-close="close"
  >
    <form
      id="supply-edit"
      autocomplete="off"
      class="llm editor online-editor"
      @submit.prevent="submit()"
      @keydown.enter="
        ($event.target as HTMLElement).tagName === 'INPUT' && $event.preventDefault()
      "
      @input="dirty = true"
      @change="dirty = true"
    >
      <div v-if="adding" class="host-note">
        <span>{{ initial.hostKey }}</span>
        <small>{{ demo ? "本地模拟 · 仅使用演示凭据" : "内置 Host" }}</small>
      </div>
      <small v-else
        >{{ demo ? "本地模拟 · 仅使用演示凭据" : "在线管理" }} ·
        {{ initial.hostKey }}</small
      >
      <fieldset class="edit-body" :disabled="saving || stale">
        <template v-if="action === 'remove-channel' || action === 'retire'">
          <strong>{{ action === "retire" ? "账号" : "Host 渠道" }} · {{ id }}</strong>
          <AccountTargets :targets="shownTargets" compact />
          <template v-if="action === 'retire'">
            <p v-if="old?.video" class="llm-warning">
              删除账号后，已完成视频的临时链接无法通过此账号刷新。
            </p>
            <p>已停用，当前无在途请求。删除后释放 {{ count }} 份配置并发。</p>
            <p>
              此操作会移除账号配置、本机凭据和额度设置。历史记录和原 ID
              保留，无法恢复。上游 Key 仍需在供应商处撤销。
            </p>
          </template>
          <p v-else>
            此渠道没有账号。仅删除当前 Host 的本地引用，保留全局 API 渠道、其他 Host
            配置和历史记录。
          </p>
        </template>
        <template v-else-if="action === 'channel'">
          <small>本机渠道 ID 自动生成。保存服务后，再为它添加账号。</small>
          <label
            >API 地址<input
              v-model.trim="endpoint"
              type="url"
              required
              placeholder="https://gateway.example.com/v1/messages"
          /></label>
          <label
            >认证方式<select v-model="auth">
              <option value="bearer">Bearer</option>
              <option value="x-api-key">x-api-key</option>
            </select></label
          >
          <small
            >仅支持公网 HTTPS
            443。保存后地址、认证和映射固定。请勿在地址中放置凭据。</small
          >
          <MappingFields
            v-model="pairs"
            :catalog="catalog.map((m) => m.modelId)"
            @changed="dirty = true"
          />
        </template>
        <template v-else>
          <label v-if="action === 'create' && !adding"
            >API 渠道<select
              v-model="channel"
              @change="
                models = [];
                key = '';
                visible = false;
                confirmed = false;
              "
            >
              <option
                v-for="(_, name) in initial.apiProviders"
                :key="name"
                :value="name"
              >
                {{ name }}
              </option>
            </select></label
          >
          <AccountChannel
            v-if="adding?.definition !== undefined && directory"
            :directory="directory"
            :selected="adding.definition"
            :model="adding.model"
            @select="previous($event)"
            @create="previous('')"
          />
          <slot name="selection" />
          <span v-if="versionDiff" class="llm-warning">
            已采用 v{{
              route?.definitionRevision
            }}，只提供该版本已有的能力。可为新账号单独采用最新定义。</span
          >
          <ProtocolModels
            v-if="protocolSelection && !setup"
            v-model="scope"
            :available="available"
            :label="modelName"
          />
          <template v-if="action === 'verify'">
            <label
              >验证协议<select v-model="protocol" required>
                <option v-for="r in verifiable" :key="r.protocol" :value="r.protocol">
                  {{ nativeName(r.protocol) }}
                </option>
              </select></label
            >
            <label
              >验证模型<select v-model="model" required>
                <option v-for="m in allowed" :key="m">{{ m }}</option>
              </select></label
            >
          </template>
          <div v-if="route" class="target">
            <div v-if="adding && adding.definition === undefined" class="service-title">
              <strong>{{ adding.name }}</strong>
              <button v-if="back" type="button" class="llm-text" @click="previous()">
                切换渠道
              </button>
            </div>
            <b v-if="shownTargets.length">{{
              setup ? "本机将采用以下路由" : "本次使用的上游目标"
            }}</b>
            <AccountTargets :targets="shownTargets" :compact="action === 'verify'" />
            <small v-if="targetIssue" class="llm-warning" role="status">{{
              targetIssue
            }}</small>
            <small v-else-if="setup"
              >只保存本机引用并检查目标地址，此步骤不提交凭据。</small
            >
            <small v-else-if="shownTargets.some((t) => t.authentication !== 'none')">
              仅向标明认证方式的地址发送账号凭据。请核对域名、完整路径和型号映射。</small
            >
            <small v-else-if="shownTargets.length">免认证，仍会发送模型输入。</small>
            <small v-else>请先选择账号用途和模型。</small>
          </div>
          <slot v-if="setup" name="setup" />
          <small v-if="old">账号 ID · {{ id }}</small>
          <template v-if="editing && !scopeOnly">
            <div
              v-if="needsKey && demo && !needsSelection && !targetIssue"
              class="demo-field"
            >
              <strong>演示凭据</strong>
              <div role="group" aria-label="演示凭据" class="credential-options">
                <button
                  v-for="letter in ['A', 'B', 'C', 'D']"
                  :key="letter"
                  type="button"
                  :aria-pressed="credential === '演示凭据 ' + letter"
                  @click="
                    credential = '演示凭据 ' + letter;
                    dirty = true;
                  "
                >
                  凭据 {{ letter }}
                </button>
              </div>
            </div>
            <div
              v-else-if="needsKey && !demo && !needsSelection && !targetIssue"
              class="secret-field"
            >
              <label for="upstream-key">上游 API Key</label>
              <input
                id="upstream-key"
                v-model="key"
                :disabled="needsSelection"
                :type="visible ? 'text' : 'password'"
                required
                autocomplete="new-password"
                autocapitalize="off"
                :spellcheck="false"
                :placeholder="
                  awaitingTarget
                    ? '选择渠道后输入供应商 API Key'
                    : '请输入供应商 API Key'
                "
              />
              <button
                class="llm-text reveal"
                type="button"
                :disabled="needsSelection"
                :aria-pressed="visible"
                @click="visible = !visible"
              >
                {{ visible ? "隐藏" : "显示" }}
              </button>
            </div>
            <small v-if="needsKey && !demo && !needsSelection && !targetIssue"
              >保存后无法回读，由 {{ initial.hostKey }} 保管。<template
                v-if="edit.replace"
                >请在供应商侧撤销旧 Key。</template
              ></small
            >
            <template v-if="locked">
              <p>固定模型 · {{ models.join("、") }}</p>
              <template v-if="old?.video && !needsKey">
                <label class="choice"
                  ><input
                    v-model="stopVideo"
                    type="checkbox"
                    :disabled="count !== old.maxParallel"
                    @change="dirty = true"
                  />停止接收新视频任务</label
                >
                <small>已有任务继续查询。若需阻止访问上游，请停用实例。</small>
              </template>
              <small v-if="needsKey"
                >只可更换同一资源的凭据。若需更换订阅，请创建替代账号。</small
              >
              <template v-else>
                <label
                  >共享并发（当前 {{ old?.maxParallel }}）<el-input-number
                    v-model="count"
                    :min="1"
                    :max="maxCount"
                    :step="1"
                    step-strictly
                    aria-label="共享并发"
                    :disabled="changeVideo"
                /></label>
                <small>所列模型共享此容量。修改模型或资源类型请创建替代账号。</small>
              </template>
            </template>
            <InstanceFields
              v-else
              v-model:models="models"
              v-model:count="count"
              v-model:usage="usage"
              :advanced="!!adding"
              :scope-selected="protocolSelection"
              :model-label="searchLabel"
              :channel="channel"
              :awaiting-target="needsSelection"
              :candidates="adding?.candidates ?? Object.keys(route?.modelMapping ?? {})"
              @update:models="dirty = true"
              @update:count="dirty = true"
            >
              <template v-if="adding" #model="{ model: m }">
                <b>{{ modelName(m) }}</b>
                <small
                  >{{ modelLabel(m) }} ·
                  {{ isRegistered(m) ? "已登记" : "未登记" }}</small
                >
              </template>
              <template v-if="adding" #identity>
                <label v-if="!setup"
                  >账号 ID<input
                    v-model.trim="id"
                    aria-label="账号 ID"
                    required
                    maxlength="64"
                    pattern="[a-zA-Z0-9_\-]{1,64}"
                /></label>
                <code>本机渠道 ID · {{ channel }}</code>
              </template>
            </InstanceFields>
            <div
              v-if="adding?.definition && !adding.setup?.configure"
              class="connect-row"
            >
              <small
                v-if="
                  adding.candidates.length &&
                  adding.candidates.every((m) => !isRegistered(m))
                "
                class="llm-warning"
                >当前型号在模型库中不可见。请核对模型登记和渠道映射。</small
              >
              <button
                type="button"
                class="llm-text"
                @click="emit('extend', leaveAccount())"
              >
                核对并扩展渠道模型 →
              </button>
              <small v-if="key">切换到渠道配置会清空本次 API Key。</small>
            </div>
            <slot v-if="!setup" name="setup" />
            <button
              v-if="adding?.setup?.configure"
              class="llm-text"
              type="button"
              @click="previous()"
            >
              核对渠道配置
            </button>
            <small v-if="!adding && !old">系统自动分配账号 ID</small>
            <small v-if="!adding">{{
              old?.enabled
                ? "仅在实例空闲时自动停接、修改、恢复。繁忙时保持原服务。"
                : "保存后保持停用，可单独验证或启用。"
            }}</small>
            <small v-else-if="!needsSelection"
              >新账号默认停用。保存后可先验证，再单独启用。</small
            >
          </template>
          <details
            v-if="
              !setup && (quotaOnly || action === 'create') && preset && !needsSelection
            "
            :open="quotaOnly"
            class="quota-settings"
          >
            <summary style="cursor: pointer">
              {{ presetLabel[preset] }} · 额度设置
            </summary>
            <small v-if="preset !== 'magpie' && !initial.officialEnabled"
              >当前部署未允许官方额度查询，不影响账号保存。</small
            >
            <template v-else>
              <label
                >额度管理
                <select v-model="mode" aria-label="额度管理" @change="dirty = true">
                  <option
                    v-for="(text, value) in modeLabel"
                    :key="value"
                    :disabled="
                      preset === 'magpie' &&
                      value !== 'off' &&
                      (!magpieAllowed ||
                        (value === 'protect' && !reading?.candidates.length))
                    "
                    :value="value"
                  >
                    {{ text }}
                  </option>
                </select>
              </label>
              <small v-if="mode === 'off'"
                >不再采集，之前设置的冷却按原期限到期。</small
              >
              <template v-else>
                <small
                  >{{
                    demo
                      ? "本地模拟，不访问供应商。"
                      : preset === "magpie"
                        ? "只读取 Magpie 已有额度。请在 Magpie 开启额度读取权限并保持采样更新。"
                        : "启用实例后将用它的 Key 定期读取官方额度，不提交推理。"
                  }}{{
                    mode === "observe"
                      ? "仅显示建议容量，不改变调度。"
                      : "额度耗尽时目标容量归零。"
                  }}</small
                >
                <template v-if="preset === 'deepseek'">
                  <label class="choice"
                    ><input
                      v-model="withReference"
                      type="checkbox"
                      @change="dirty = true"
                    />按参考金额分档</label
                  >
                  <div v-if="withReference" class="amount">
                    <input
                      v-model="amount"
                      type="number"
                      step="any"
                      min="0"
                      placeholder="参考金额"
                      aria-label="参考金额"
                      required
                      @input="dirty = true"
                    />
                    <select v-model="currency" aria-label="币种" @change="dirty = true">
                      <option>CNY</option>
                      <option>USD</option>
                    </select>
                  </div>
                  <small v-else>仅在官方明确余额不可用时建议停供。</small>
                </template>
                <template v-else-if="preset === 'magpie'">
                  <small v-if="!magpieAllowed"
                    >当前部署已撤销授权，可以关闭采集。</small
                  >
                  <small v-else-if="!reading?.candidates.length">{{
                    quotaNotice ||
                    "先保存「仅观察」并启用实例，取得有效窗口后再配置自动保护。"
                  }}</small>
                  <template v-else>
                    <strong>可用窗口 · {{ reading.provider }}</strong>
                    <label v-for="w in reading.candidates" :key="w.id" class="choice">
                      <input
                        v-if="mode === 'protect'"
                        v-model="selected"
                        type="checkbox"
                        :value="w.id"
                        @change="
                          scopeConfirmed = false;
                          dirty = true;
                        "
                      />
                      {{
                        w.id === "daily"
                          ? "每日"
                          : w.id === "weekly"
                            ? "每周"
                            : "5 小时"
                      }}
                      · 剩余 {{ w.remaining }}%
                    </label>
                    <label v-if="mode === 'protect'" class="choice"
                      ><input
                        v-model="scopeConfirmed"
                        type="checkbox"
                        @change="dirty = true"
                      />我确认所选窗口覆盖此实例的全部模型</label
                    >
                  </template>
                  <small>保护仅限制新调度。在途请求和采集间隔内仍可能消耗额度。</small>
                </template>
                <small v-else class="llm-warning"
                  >订阅额度耗尽时仍可能产生按量费用。请核对官方 Use balance
                  设置。</small
                >
                <small v-if="preset !== 'deepseek' || withReference">
                  <span v-for="step in initial.thresholds" :key="step.remainingPercent"
                    >剩余 ≤ {{ step.remainingPercent }}% 保留
                    {{ step.capacityPercent }}%&ensp;</span
                  >
                </small>
              </template>
              <small v-if="quotaOnly">仅保存额度设置，现有连接和在途请求保持。</small>
            </template>
          </details>
          <template v-if="action === 'verify'">
            <div v-if="model">
              {{ model }} → {{ selectedTarget?.modelMapping[model] }}
            </div>
            <p v-else>当前账号没有可验证的目录型号。请核对已采用的协议与型号。</p>
            <p class="llm-warning">
              {{
                demo
                  ? "模拟验证，不连接供应商。"
                  : protocol === "seedance"
                    ? singleVideoLookup(selectedTarget?.endpoint)
                      ? "仅核对凭据和模型列表，不生成视频。"
                      : "仅读取任务列表，不创建视频。"
                    : "将发送一次固定请求，最多输出 " +
                      (protocol === "openai_responses" ? 128 : 8) +
                      " 个 Token，可能产生实际费用。"
              }}
            </p>
            <section
              v-for="(check, pair) in checks"
              :key="pair"
              role="status"
              class="target"
            >
              <b
                >{{ pair }} ·
                {{
                  check.passed
                    ? "上游验证成功"
                    : (reasons[check.result] ?? new SupplyFailure(check.result).message)
                }}</b
              >
              <span
                >HTTP {{ check.status || "—" }} · {{ check.durationMillis }} ms</span
              >
              <code
                >请求 {{ check.upstreamRequestModel || "—" }} · 返回
                {{ check.upstreamModel || "—" }}</code
              >
            </section>
          </template>
          <small v-if="initial.requireQualifiedChannels && action === 'create'"
            >创建后渠道与使用类型固定。停用并排空后，可单独调整文本协议与型号。</small
          >
          <template
            v-if="
              action === 'enable' ||
              (editing && !needsSelection && (!locked || needsKey || scopeOnly))
            "
          >
            <small v-if="scopeOnly"
              >修改后保持停用。协议共用原有并发，不会创建额外容量。</small
            >
            <label class="choice"
              ><input
                v-model="confirmed"
                :disabled="needsSelection"
                type="checkbox"
                required
              /><template v-if="locked && needsKey">确认仍为同一份资源，</template
              >{{
                setup
                  ? "我已核对渠道版本、地址、认证方式和型号映射。"
                  : "已核对上游地址及资源使用条件，确认用途、用户范围和数据处理要求相容。"
              }}</label
            >
          </template>
          <p v-if="action === 'enable'">
            启用 {{ count }} 份执行容量。已连接的 Worker
            可能仍在执行或等待恢复，实际接单以执行回执为准。
          </p>
          <p v-if="action === 'disable'">
            立即停止该实例接收新执行，已接管的请求自然完成。少量尚未交付的请求可能失败。
          </p>
        </template>
      </fieldset>
    </form>
    <template #footer>
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="recovery" role="status">{{ recovery }}</p>
      <div class="detail-actions">
        <div v-if="adding && !stale" class="account-summary" role="status">
          <b v-if="route">{{ adding.name }}</b>
          <span>{{ hint }}</span>
        </div>
        <button class="llm-text" :disabled="saving" @click="close">
          {{ verification ? "完成" : "取消" }}
        </button>
        <button v-if="stale" class="llm-button" :disabled="saving" @click="checkSaved">
          {{ setupFailed ? "重新读取配置" : "刷新核对" }}
        </button>

        <button v-if="busy" class="llm-button" :disabled="saving" @click="submit(true)">
          放弃修改，停用并排空
        </button>
        <button
          v-if="!verification && !stale"
          class="solid-action"
          form="supply-edit"
          type="submit"
          :disabled="
            saving ||
            needsSelection ||
            !!targetIssue ||
            (adding && (!countValid || !confirmed || (needsKey && !demo && !key))) ||
            (action === 'verify' && !model) ||
            (locked && !quotaOnly && !needsKey && !countValid) ||
            ((editing || action === 'enable') && !setup && !models.length) ||
            (editing && !setup && models.length > 100) ||
            (action === 'create' && !validId(id)) ||
            ((scopeOnly || action === 'enable') && !confirmed)
          "
        >
          {{ saving ? "处理中…" : submitTitle }}
        </button>
      </div>
    </template>
  </component>
</template>

<style scoped>
.host-note {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  overflow-wrap: anywhere;
}
.host-note span {
  font-size: 13px;
  font-weight: 550;
  color: var(--rv-text);
  background: var(--rv-bg);
  padding: 4px 8px;
  border-radius: 6px;
}
.account-summary {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 2px 10px;
  font-size: 13px;
  color: var(--rv-text-secondary);
  margin-right: auto;
  font-weight: 500;
  text-align: left;
}
.account-summary b {
  color: var(--rv-text);
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  max-width: min(240px, 100%);
}
.demo-field {
  display: grid;
  gap: 9px;
}
.credential-options {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.credential-options button {
  display: flex;
  align-items: center;
  position: relative;
  justify-content: center;
  gap: 3px;
  border: 1px solid var(--rv-border);
  border-radius: 9px;
  cursor: pointer;
  background: var(--rv-surface);
  padding: 9px 10px;
  color: var(--rv-text);
  font: inherit;
  transition:
    background-color 0.12s,
    border-color 0.12s;
}
.credential-options button:hover {
  border-color: var(--rv-primary);
}
.credential-options button[aria-pressed="true"] {
  color: var(--rv-primary);
  background: var(--rv-primary-soft);
  border-color: var(--rv-primary);
}
.credential-options button {
  font-size: 13px;
}
.xa-form-dialog .online-editor .target {
  padding: 10px 14px;
  background: var(--rv-bg);
  font-size: 13px;
}
@media (max-width: 600px) {
  .credential-options button {
    padding-inline: 3px;
  }
  .account-summary {
    flex: 1;
    min-width: 100px;
  }
}
.solid-action:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.online-editor .edit-body {
  display: contents;
}
.online-editor code {
  overflow-wrap: anywhere;
}
.online-editor {
  display: grid;
  gap: 16px;
  grid-template-columns: minmax(0, 1fr);
}
.target {
  display: grid;
  gap: 9px;
  background: var(--rv-bg);
  padding: 16px;
  border: 1px solid var(--rv-border);
  border-radius: 10px;
  overflow-wrap: anywhere;
}
.mapping,
.mapping > div {
  display: grid;
  gap: 5px;
  overflow-wrap: anywhere;
}
.service-title {
  display: flex;
  justify-content: space-between;
  gap: 14px;
  align-items: center;
  font-size: 17px;
}
.service-title button {
  flex: none;
  font-size: 14px;
}
.secret-field {
  display: grid;
  gap: 7px;
  position: relative;
}
.xa-detail .editor .secret-field input {
  padding-right: 58px;
}
.reveal {
  line-height: 20px;
  position: absolute;
  right: 12px;
  bottom: 10px;
}
.online-editor .llm-text {
  justify-self: start;
}
.online-editor .choice {
  line-height: 1.6;
}
.online-editor .target {
  gap: 4px;
  background: var(--rv-primary-soft);
}
.online-editor .target code {
  margin-top: 4px;
}
.online-editor :deep(.available-models b) {
  font-weight: 550;
}
.online-editor :deep(.available-models small) {
  font-size: 12px;
}
small {
  line-height: 1.65;
  color: var(--rv-text-secondary);
}
code {
  font-size: 13px;
}
.quota-settings {
  display: grid;
  gap: 10px;
  padding: 14px;
  border: 1px solid var(--el-border-color);
  border-radius: 10px;
}
.quota-settings .choice {
  display: flex;
  align-items: center;
  gap: 8px;
  font-weight: 500;
  line-height: 1.6;
}
.quota-settings .choice input[type="checkbox"] {
  width: 16px;
  height: 16px;
  flex: none;
  margin: 0;
  accent-color: var(--el-color-primary);
}
.amount {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 96px;
  gap: 8px;
}
</style>
