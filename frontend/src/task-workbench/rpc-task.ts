import type { TaskCaller } from "@/task-caller";
import { normalizeTaskUserId } from "@/task-user-id";
import type { RefillTarget } from "@/runtime-viewer/types";

export interface RpcTaskPrepareRequest {
  projectId: string;
  workerGroupId: string;
  ownerUserId?: string;
  name?: string | null;
  metadata: Record<string, string>;
  refill?: RefillTarget[];
}

export interface RpcTaskPreparationClient {
  prepareTask(caller: TaskCaller, request: RpcTaskPrepareRequest): Promise<string>;
}

export const NO_POOL_KEY = "none";

/** Derives the homogeneous single-Pool slot key from an RPC refill declaration list. */
export function rpcChannelPoolKey(
  refill?: ReadonlyArray<{ poolName: string }>
): string {
  if (!refill || refill.length === 0) return NO_POOL_KEY;
  const pools = new Set<string>();
  for (const row of refill) {
    const name = row.poolName?.trim();
    if (!name) throw new Error("请为每条供给选择 Pool。");
    pools.add(name);
  }
  if (pools.size > 1) {
    throw new Error(
      `同一 RPC 通道只能绑定单一 Pool，不能混用多个 Pool：${[...pools].join("、")}`
    );
  }
  return `pool:${[...pools][0]}`;
}

/** UI-local session slot key for tracking an in-flight RPC channel preparation. Never sent as a Task ID. */
export function rpcChannelSlotKey(
  project: string,
  ownerUserId: string,
  group: string,
  poolKey = NO_POOL_KEY
): string {
  const normalized = normalizeTaskUserId(ownerUserId);
  if (!project || !group) throw new Error("请选择 Project 和 Group。");
  if (!poolKey) throw new Error("请确定 RPC 通道绑定的 Pool。");
  return `${project}/${normalized}/${group}/${poolKey}`;
}
