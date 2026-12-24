import type { WorkerView } from "./types";

const ownerStatuses = {
  "built-in": "平台内置",
  unassociated: "未关联用户",
  unknown: "归属未知"
} as const;

export function providerLabel(id: string, names: ReadonlyMap<string, string>) {
  const name = names.get(id);
  return name && name !== id ? name + " · " + id : id;
}

// Use distinct namespaces even if e.g. "unknown" is itself a valid User ID.
export function ownerKey(worker: WorkerView): string {
  if (worker.providerOwnerStatus === "registered" && worker.providerUserId)
    return worker.providerUserId;
  return ":" + (worker.providerOwnerStatus ?? "unknown");
}

export function ownerLabel(worker: WorkerView, names: ReadonlyMap<string, string>) {
  return worker.providerOwnerStatus === "registered" && worker.providerUserId
    ? providerLabel(worker.providerUserId, names)
    : ownerStatuses[
        worker.providerOwnerStatus === "registered"
          ? "unknown"
          : (worker.providerOwnerStatus ?? "unknown")
      ];
}

export function ownerOptions(
  workers: WorkerView[],
  names: ReadonlyMap<string, string>,
  selected: string
) {
  const options = new Map<string, { value: string; label: string; count: number }>();
  for (const worker of workers) {
    const value = ownerKey(worker);
    const item = options.get(value);
    if (item) item.count++;
    else options.set(value, { value, label: ownerLabel(worker, names), count: 1 });
  }
  if (selected && !options.has(selected)) {
    const label = selected.startsWith(":")
      ? ownerStatuses[selected.slice(1) as keyof typeof ownerStatuses]
      : providerLabel(selected, names);
    options.set(selected, { value: selected, label, count: 0 });
  }
  return Array.from(options.values()).sort((a, b) => a.label.localeCompare(b.label));
}

export function filterCurrentSample(
  workers: WorkerView[],
  searchText: string,
  selected = "",
  names?: ReadonlyMap<string, string>
): WorkerView[] {
  const needle = searchText.trim().toLocaleLowerCase();
  return workers
    .filter((worker) => {
      if (selected && ownerKey(worker) !== selected) return false;
      if (!needle) return true;
      return [
        worker.workerId,
        worker.workerGroupId,
        worker.endpointManagerId,
        names && ownerLabel(worker, names),
        JSON.stringify(worker.workerProperties),
        JSON.stringify(worker.platformProperties)
      ]
        .join(" ")
        .toLocaleLowerCase()
        .includes(needle);
    })
    .sort((left, right) => left.workerId.localeCompare(right.workerId));
}
