import {
  computed,
  inject,
  onBeforeUnmount,
  ref,
  shallowRef,
  watch,
  type ComputedRef
} from "vue";
import { useRoute, useRouter } from "vue-router";
import { isDefinitionTab, resourceLink, type Tab } from "../pages";
import { useWorkspaceApi } from "../shared/api";
import { previewModeKey } from "../shared/context";
import type { Observation } from "../shared/observations";
import { directorySchema, type Directory } from "../supply/definitions";
import { declared, online, SupplyFailure, type Management } from "../supply/managed";
import type { Start } from "../supply/onboarding";
import { capacity, readSummary, supplyKey } from "../supply/summary";
import { inventory } from "./inventory";

export interface ManagedTotals {
  instances: number;
  enabled: number;
  active: number;
  disabled: number;
  failed: number;
}

export interface PendingConnection {
  start: Start;
  magpie?: boolean;
  onDemandHost?: Management;
  catalog: NonNullable<Observation["config"]>["models"];
}

export function useResourceData(options: {
  data: ComputedRef<Observation>;
  base: ComputedRef<string>;
  tab: ComputedRef<Tab>;
  personal: ComputedRef<boolean>;
  onChanged: () => void;
  onNotice: (message: string) => void;
}) {
  const { transport, supply } = useWorkspaceApi();
  const isPreview = inject(previewModeKey, false);
  const snapshots = inject(supplyKey, null);
  const route = useRoute();
  const router = useRouter();
  const { data, base, tab, personal, onChanged, onNotice } = options;

  const directoryData = shallowRef<Directory>();
  const directory = computed(() => (snapshots ? directoryData.value : undefined));
  const definitionFailure = ref("");
  const readingDefinitions = ref(false);
  const legacy = computed(() =>
    Object.fromEntries(
      (data.value.config?.models ?? [])
        .filter((m) => m.configuredModelProvider)
        .map((m) => [m.modelId, m.configuredModelProvider!])
    )
  );

  let reading: AbortController | undefined;
  watch(
    () => data.value.config,
    async (config) => {
      if (!snapshots) return;
      if (!config && reading) return;
      reading?.abort();
      const current = (reading = new AbortController());
      readingDefinitions.value = true;
      definitionFailure.value = "";
      try {
        const raw = await supply(base.value, current.signal, "/definitions");
        if (!current.signal.aborted)
          directoryData.value =
            raw === undefined ? undefined : directorySchema.parse(raw);
      } catch (e) {
        if (!current.signal.aborted) {
          directoryData.value = undefined;
          definitionFailure.value =
            e instanceof SupplyFailure ? e.message : "无法读取全局定义，请刷新重试。";
        }
      } finally {
        if (reading === current) readingDefinitions.value = false;
      }
    },
    { immediate: true }
  );
  onBeforeUnmount(() => reading?.abort());

  const connecting = shallowRef<PendingConnection>();
  const openingGateway = ref(false);
  const gatewayNotice = ref("");
  const actual = shallowRef<Management>();
  const readFailure = ref("");
  const readingManaged = ref(false);
  const managed = computed(() =>
    isDefinitionTab(tab.value) ? undefined : actual.value
  );

  let request: AbortController | undefined;
  watch(
    () => data.value.config,
    async (config) => {
      request?.abort();
      if (!snapshots || !config || isDefinitionTab(tab.value)) {
        actual.value = undefined;
        readingManaged.value = false;
        return;
      }
      const current = (request = new AbortController());
      readingManaged.value = true;
      readFailure.value = "";
      try {
        const result = await online(base.value, current.signal, transport)();
        if (!current.signal.aborted)
          actual.value = result && "providers" in result ? result : undefined;
      } catch (e) {
        if (!current.signal.aborted) {
          readFailure.value =
            e instanceof SupplyFailure
              ? e.message
              : "在线管理读取失败，请检查连接后刷新。";
          actual.value = undefined;
        }
      } finally {
        if (current === request) readingManaged.value = false;
      }
    },
    { immediate: true }
  );
  onBeforeUnmount(() => request?.abort());

  function applyDirectory(value: Directory) {
    reading?.abort();
    readingDefinitions.value = false;
    directoryData.value = value;
    if (!connecting.value) onChanged();
  }

  // The definitions page never fetches a Host until the administrator opens the gateway or account dialog.
  async function openManaged(start?: Start) {
    if (openingGateway.value || !snapshots || !data.value.config || !directory.value)
      return;
    const configuration = data.value.config;
    const openingPath = route.fullPath;
    const current = (request = new AbortController());
    openingGateway.value = true;
    gatewayNotice.value = "";
    try {
      const value = await online(base.value, current.signal, transport)();
      if (
        current.signal.aborted ||
        configuration !== data.value.config ||
        openingPath !== route.fullPath ||
        !isDefinitionTab(tab.value)
      )
        return;
      if (!value || !("providers" in value) || !value.available) {
        gatewayNotice.value =
          "在线添加账号需要可用的受管内置 Host。也可以生成 Host 文件部署。";
        return;
      }
      connecting.value = {
        start: start ?? {},
        magpie: !start,
        catalog: configuration.models,
        onDemandHost: value
      };
    } catch {
      if (!current.signal.aborted)
        gatewayNotice.value = "未能读取受管 Host，请重新接入或使用文件部署。";
    } finally {
      openingGateway.value = false;
    }
  }

  const gatewayHost = computed(() => connecting.value?.onDemandHost ?? managed.value);
  const canConnect = computed(
    () =>
      !connecting.value &&
      !!data.value.config &&
      !readingDefinitions.value &&
      (!personal.value || !!directory.value)
  );

  function updateHost(next: Management) {
    request?.abort();
    if (connecting.value?.onDemandHost)
      connecting.value = { ...connecting.value, onDemandHost: next };
    else actual.value = next;
  }

  function setActual(next: Management) {
    request?.abort();
    actual.value = next;
  }

  const otherHosts = computed(() =>
    (snapshots?.value ?? []).filter((s) => s.hostKey !== managed.value?.hostKey)
  );
  const inv = computed(() => {
    const activeHost = managed.value;
    const all = snapshots?.value ?? [];
    return inventory(
      data.value,
      isDefinitionTab(tab.value)
        ? []
        : activeHost?.available
          ? [...otherHosts.value, { ...declared(activeHost), demo: isPreview }]
          : all,
      Object.keys(directory.value?.actualModels ?? {})
    );
  });

  const totals = computed<ManagedTotals>(() => {
    const ps = Object.values(managed.value?.providers ?? {});
    return {
      instances: ps.length,
      enabled: ps.reduce((n, p) => n + (p.enabled ? p.maxParallel : 0), 0),
      active: ps.reduce((n, p) => n + p.activeExecutions, 0),
      disabled: ps.filter((p) => !p.enabled).length,
      failed: ps.filter((p) => p.state === "failed" || p.state === "draining").length
    };
  });

  const existing = computed(() =>
    [...inv.value.hosts.values()].map((h) => ({
      ...h,
      declaration: inv.value.byHost.get(h.id)
    }))
  );

  let active = true;
  onBeforeUnmount(() => {
    active = false;
  });

  async function acceptSummary(input?: HTMLInputElement) {
    const selected = input?.files?.[0];
    if (!snapshots || !selected) return;
    if (input) input.value = "";
    try {
      const next = await readSummary(selected);
      if (!active) return;
      const prior = inv.value.byHost.get(next.hostKey);
      if (next.hostKey === managed.value?.hostKey)
        throw new Error("与受管 Host 重名，请核对身份。");
      if (
        (prior && !prior.importedAt) ||
        inv.value.hosts.get(next.hostKey)?.sources.has("内置")
      )
        throw new Error("与内置或演示 Host 重名，请核对身份。");
      if (
        !window.confirm(
          [
            prior ? "替换现有对照？" : "导入离线校验摘要？",
            next.hostKey + " · " + next.capturedAt,
            Object.keys(next.apiProviders).length +
              " 个渠道 · " +
              Object.keys(next.providers).length +
              " 个实例 · 声明并发 " +
              capacity(next),
            "仅在本页核对，无法证明当前在线。"
          ].join("\n")
        )
      )
        return;
      snapshots.value = [...snapshots.value.filter((s) => s !== prior), next];
      void router.push(resourceLink("hosts", next.hostKey));
    } catch (error) {
      onNotice((error as Error).message);
    }
  }

  function forgetHost(hostKey: string) {
    if (snapshots)
      snapshots.value = snapshots.value.filter(
        (s) => !s.importedAt || s.hostKey !== hostKey
      );
    void router.replace(resourceLink("hosts"));
  }

  function clearTransient() {
    gatewayNotice.value = "";
    connecting.value = undefined;
  }

  return {
    isPreview,
    snapshots,
    directory,
    definitionFailure,
    readingDefinitions,
    legacy,
    connecting,
    openingGateway,
    gatewayNotice,
    managed,
    readFailure,
    readingManaged,
    gatewayHost,
    canConnect,
    inv,
    totals,
    existing,
    applyDirectory,
    openManaged,
    updateHost,
    setActual,
    acceptSummary,
    forgetHost,
    clearTransient
  };
}
