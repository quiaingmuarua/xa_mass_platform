import { sessionAuthHeaders } from "@/access-session";
import axios from "axios";
import { z } from "zod";
import type { RuntimeViewerConfig } from "./types";

const nonEmpty = z.string().min(1);

export const POOL_NAME_PATTERN = /^[a-z0-9][a-z0-9_-]{0,63}$/;
export const FUNCTION_NAME_PATTERN = /^[a-z0-9][a-z0-9._-]{0,95}$/;

export const DYNAMIC_POOL_TYPES = ["ANY", "WINDOW", "TARGET", "QUALITY"] as const;
export type DynamicPoolType = (typeof DYNAMIC_POOL_TYPES)[number];

export const poolInstanceViewSchema = z.strictObject({
  poolName: nonEmpty,
  type: nonEmpty,
  functionName: z.string(),
  workerGroupIds: z.array(nonEmpty),
  spec: z.record(z.string(), z.unknown()),
  source: z.enum(["startup", "control_plane"]),
  deletable: z.boolean()
});

export const poolDirectoryResponseSchema = z.strictObject({
  supportedTypes: z.array(nonEmpty),
  maxDynamicPools: z.number().int().positive(),
  writable: z.boolean(),
  pools: z.array(poolInstanceViewSchema)
});

export type PoolInstanceView = z.infer<typeof poolInstanceViewSchema>;
export type PoolDirectoryResponse = z.infer<typeof poolDirectoryResponseSchema>;

export interface CreatePoolPayload {
  poolName: string;
  type: DynamicPoolType;
  functionName?: string;
  workerGroupIds: string[];
  spec?: Record<string, unknown>;
}

export class PoolDirectoryError extends Error {
  readonly code?: number;
  readonly inUse: boolean;

  constructor(message: string, options?: { code?: number; inUse?: boolean }) {
    super(message);
    this.name = "PoolDirectoryError";
    this.code = options?.code;
    this.inUse = Boolean(options?.inUse);
  }
}

export interface PoolDirectorySource {
  list(signal?: AbortSignal): Promise<PoolDirectoryResponse>;
  create(payload: CreatePoolPayload, signal?: AbortSignal): Promise<PoolInstanceView>;
  remove(poolName: string, signal?: AbortSignal): Promise<void>;
}

const INITIAL_MOCK_POOLS: PoolInstanceView[] = [
  {
    poolName: "batch-check-target",
    type: "TARGET",
    functionName: "worker.batch-check.target",
    workerGroupIds: ["app-a-sim"],
    spec: {},
    source: "startup",
    deletable: false
  },
  {
    poolName: "phone-window-demo",
    type: "WINDOW",
    functionName: "worker.demo.phone",
    workerGroupIds: ["scenario-phone-number-workers", "app-a-sim"],
    spec: {},
    source: "startup",
    deletable: false
  },
  {
    poolName: "any",
    type: "BUILTIN",
    functionName: "worker.any",
    workerGroupIds: ["scenario-phone-number-workers"],
    spec: {},
    source: "startup",
    deletable: false
  },
  {
    poolName: "high-quality-demo",
    type: "QUALITY",
    functionName: "pool.high-quality-demo",
    workerGroupIds: ["app-a-sim"],
    spec: {
      scoreProperty: "qualityScore",
      minScore: 80,
      maxScore: 100
    },
    source: "control_plane",
    deletable: true
  }
];

let mockPools: PoolInstanceView[] = structuredClone(INITIAL_MOCK_POOLS);
let mockInUsePools = new Set<string>();

export function resetMockPoolDirectory(): void {
  mockPools = structuredClone(INITIAL_MOCK_POOLS);
  mockInUsePools = new Set<string>();
}

export function setMockPoolInUse(poolName: string, inUse: boolean): void {
  if (inUse) mockInUsePools.add(poolName);
  else mockInUsePools.delete(poolName);
}

export function listMockControlPlanePools(): PoolInstanceView[] {
  return mockPools
    .filter((p) => p.source === "control_plane")
    .map((p) => structuredClone(p));
}

function translateApiError(error: unknown, fallback: string): PoolDirectoryError {
  if (error instanceof PoolDirectoryError) return error;
  if (axios.isAxiosError(error)) {
    const data = error.response?.data as
      | { code?: number; message?: string }
      | undefined;
    const code = typeof data?.code === "number" ? data.code : undefined;
    const detail =
      typeof data?.message === "string" && data.message.trim()
        ? data.message.trim()
        : "";
    if (code === 18020) {
      return new PoolDirectoryError(
        detail ||
          "该 Pool 仍被 Project 或活跃 Task 引用，请先解绑 Project 并结束相关 Task 后再删除。",
        { code, inUse: true }
      );
    }
    if (code === 18018) {
      return new PoolDirectoryError(
        detail || "Pool 目录只读、已达数量上限、名称冲突或为启动配置 Pool。",
        { code }
      );
    }
    if (code === 18017) {
      return new PoolDirectoryError(detail || "Pool 参数校验失败，请检查字段格式。", {
        code
      });
    }
    if (code === 18019) {
      return new PoolDirectoryError(
        detail || "控制面存储或 WorkerGroup 校验暂时不可用，请稍后重试。",
        { code }
      );
    }
    if (error.response?.status === 403) {
      return new PoolDirectoryError("需要管理员权限才能执行 Pool 管理操作。", { code });
    }
    if (detail) {
      return new PoolDirectoryError(detail, { code });
    }
  }
  return new PoolDirectoryError(
    error instanceof Error && error.message ? error.message : fallback
  );
}

export function createPoolDirectorySource(
  config: RuntimeViewerConfig
): PoolDirectorySource {
  if (config.mode === "mock") {
    return {
      async list() {
        return poolDirectoryResponseSchema.parse({
          supportedTypes: [...DYNAMIC_POOL_TYPES],
          maxDynamicPools: 64,
          writable: true,
          pools: mockPools.map((item) => structuredClone(item))
        });
      },
      async create(payload) {
        const poolName = payload.poolName.trim();
        if (!POOL_NAME_PATTERN.test(poolName)) {
          throw new PoolDirectoryError("Pool 名称须匹配 ^[a-z0-9][a-z0-9_-]{0,63}$。", {
            code: 18017
          });
        }
        if (mockPools.some((p) => p.poolName === poolName)) {
          throw new PoolDirectoryError(`Pool 已存在或与启动配置冲突：${poolName}`, {
            code: 18018
          });
        }
        const functionName = payload.functionName?.trim() || `pool.${poolName}`;
        if (!FUNCTION_NAME_PATTERN.test(functionName)) {
          throw new PoolDirectoryError(
            "查询函数名须匹配 ^[a-z0-9][a-z0-9._-]{0,95}$。",
            { code: 18017 }
          );
        }
        if (mockPools.some((p) => p.functionName === functionName)) {
          throw new PoolDirectoryError(`查询函数名冲突：${functionName}`, {
            code: 18018
          });
        }
        const groups = [
          ...new Set(payload.workerGroupIds.map((g) => g.trim()).filter(Boolean))
        ];
        if (groups.length === 0) {
          throw new PoolDirectoryError("请至少绑定 1 个 WorkerGroup。", {
            code: 18017
          });
        }
        const created: PoolInstanceView = poolInstanceViewSchema.parse({
          poolName,
          type: payload.type,
          functionName,
          workerGroupIds: groups,
          spec: structuredClone(payload.spec ?? {}),
          source: "control_plane",
          deletable: true
        });
        mockPools = [...mockPools, created];
        return structuredClone(created);
      },
      async remove(poolName) {
        const target = mockPools.find((p) => p.poolName === poolName);
        if (!target) return;
        if (!target.deletable) {
          throw new PoolDirectoryError(
            `启动配置的 Pool 不允许通过 API 删除：${poolName}`,
            {
              code: 18018
            }
          );
        }
        if (mockInUsePools.has(poolName)) {
          throw new PoolDirectoryError(
            `Pool ${poolName} 仍被 Project 绑定或活跃 Task 引用，请先解绑后再删除。`,
            { code: 18020, inUse: true }
          );
        }
        mockPools = mockPools.filter((p) => p.poolName !== poolName);
      }
    };
  }

  const client = axios.create({ baseURL: config.apiBaseUrl, timeout: 5000 });
  return {
    async list(signal?: AbortSignal) {
      try {
        const response = await client.get("/v1/pools", {
          signal,
          headers: {
            "X-Request-Id": `pools-list-${crypto.randomUUID()}`,
            ...sessionAuthHeaders()
          }
        });
        return poolDirectoryResponseSchema.parse(response.data);
      } catch (error) {
        throw translateApiError(error, "Pool 目录读取失败，请确认管理员权限后重试。");
      }
    },
    async create(payload: CreatePoolPayload, signal?: AbortSignal) {
      try {
        const response = await client.post(
          "/v1/pools",
          {
            poolName: payload.poolName,
            type: payload.type,
            ...(payload.functionName?.trim()
              ? { functionName: payload.functionName.trim() }
              : {}),
            workerGroupIds: payload.workerGroupIds,
            spec: payload.spec ?? {}
          },
          {
            signal,
            headers: {
              "X-Request-Id": `pools-create-${crypto.randomUUID()}`,
              ...sessionAuthHeaders()
            }
          }
        );
        return poolInstanceViewSchema.parse(response.data);
      } catch (error) {
        throw translateApiError(error, "Pool 注册失败，请检查参数后重试。");
      }
    },
    async remove(poolName: string, signal?: AbortSignal) {
      try {
        await client.delete(`/v1/pools/${encodeURIComponent(poolName)}`, {
          signal,
          headers: {
            "X-Request-Id": `pools-delete-${crypto.randomUUID()}`,
            ...sessionAuthHeaders()
          }
        });
      } catch (error) {
        throw translateApiError(error, "Pool 删除失败，请稍后重试。");
      }
    }
  };
}
