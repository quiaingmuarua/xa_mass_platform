import {
  refillView,
  type RefillView,
  type Target,
  type RefillPolicy
} from "@/runtime-viewer/pool-refill";
export const scenes = [
  "应用默认",
  "多渠道",
  "稀缺型号",
  "调低水位",
  "库存已满",
  "无活跃需求",
  "其他 Task"
];
const channels = {
  deepseek: "DeepSeek Official",
  opencode: "OpenCode Go",
  magpie: "Magpie · Copilot",
  local: "Local Qwen"
};
const models = {
  flash: "DeepSeek Flash",
  pro: "DeepSeek Pro",
  "glm-5.3": "GLM 5.3",
  kimi: "Kimi",
  "qwen3-0.6b": "Qwen 3 0.6B",
  haiku: "Claude Haiku"
};
const supported = {
  deepseek: ["flash", "pro"],
  opencode: ["glm-5.3", "kimi"],
  magpie: ["haiku"],
  local: ["qwen3-0.6b"]
};
export function refillPreview(scene: number, saved?: RefillPolicy): RefillView {
  const available = scene === 4 ? 1000 : scene === 3 ? 480 : scene === 5 ? 0 : 312;
  const items: [string, string[], number][] = [
    [
      "deepseek",
      ["flash", "pro"],
      available === 1000 ? 1000 : Math.max(0, available - 51)
    ],
    ["opencode", ["glm-5.3", "kimi"], scene === 2 ? 2 : 5],
    ["opencode", ["kimi"], scene === 2 ? 28 : 25],
    ["magpie", ["haiku"], 20],
    ["local", ["qwen3-0.6b"], 1]
  ];
  const inventory =
    available === 0 ? [] : available === 1000 ? items.slice(0, 1) : items;
  const rules = [
    ["deepseek", 200],
    ["opencode", 30],
    ["magpie", 20],
    ["local", 1]
  ] as const;
  const draft: RefillPolicy = saved ?? {
    enabled: scene !== 0,
    revision: 8,
    sharedCount: scene === 0 ? 512 : 100,
    targets: rules.map(([id, count]) => ({
      enabled: true,
      target: { apiProvider: [id] },
      count
    }))
  };
  if (!saved && scene === 2)
    draft.targets.push({
      enabled: true,
      target: { apiProvider: ["opencode"], model: ["glm-5.3"] },
      count: 5
    });
  const active = scene !== 5;
  const otherDemand = scene === 6 ? [{ target: {}, count: 300 }] : [];
  const selected = draft.enabled
    ? draft.targets
        .filter((t) => t.enabled)
        .map(({ target, count }) => ({ target, count }))
    : [];
  const effectiveDemand = active
    ? [
        {
          target: {},
          count: Math.max(
            draft.enabled ? draft.sharedCount : 512,
            otherDemand[0]?.count ?? 0
          )
        },
        ...selected
      ]
    : [];
  const counts = (target: Target) => {
    const ready = inventory.reduce(
      (sum, [ch, ids, n]) =>
        sum +
        ((!target.apiProvider || target.apiProvider.includes(ch)) &&
        (!target.model || ids.some((id) => target.model.includes(id)))
          ? n
          : 0),
      0
    );
    return { target, ready, counted: ready, deferred: 0, expiredPending: 0 };
  };
  const targets = [counts({}), ...draft.targets.map((row) => counts(row.target))];
  return refillView.parse({
    service: "XA LLM 推理服务",
    defaultCount: 512,
    policy: draft,
    compatible: true,
    writable: true,
    observedRevision: draft.revision,
    observedAtMillis: Date.now(),
    active,
    otherDemand,
    effectiveDemand,
    options: {
      primaryDimension: "apiProvider",
      secondaryDimension: "model",
      primary: channels,
      secondary: models,
      supported
    },
    coverage: {
      observedAtMillis: Date.now(),
      stock: {
        bucketCount: inventory.length,
        totalEntries: available,
        readyEntries: available,
        deferredEntries: 0,
        expiredPendingEntries: 0,
        remainingCapacity: 1000 - available
      },
      cooldown: false,
      targets
    },
    modifiedAt: Date.now()
  });
}
