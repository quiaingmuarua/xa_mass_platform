export interface MockProjectEntry {
  projectId: string;
  workerGroupIds: string[];
  poolBindings: Array<{
    poolName: string;
    allPoolGroups: boolean;
    workerGroupIds: string[];
  }>;
  targetedBindings: Array<{
    workerGroupIds: string[];
    functions: string[];
  }>;
  source?: "control-plane" | "config" | "module";
  exclusiveInputOwner?: string | null;
}

const INITIAL_MOCK_PROJECTS: MockProjectEntry[] = [
  {
    projectId: "scenario-workers",
    workerGroupIds: [
      "scenario-phone-number-workers",
      "scenario-string-utils-workers",
      "android-demo-workers"
    ],
    poolBindings: [
      {
        poolName: "any",
        allPoolGroups: true,
        workerGroupIds: [
          "scenario-phone-number-workers",
          "scenario-string-utils-workers"
        ]
      }
    ],
    targetedBindings: [
      {
        workerGroupIds: [
          "scenario-phone-number-workers",
          "scenario-string-utils-workers",
          "android-demo-workers"
        ],
        functions: ["workerId"]
      }
    ],
    source: "control-plane",
    exclusiveInputOwner: null
  },
  {
    projectId: "pool-validation",
    workerGroupIds: ["android-demo-workers", "scenario-string-utils-workers"],
    poolBindings: [
      {
        poolName: "device-window",
        allPoolGroups: false,
        workerGroupIds: ["android-demo-workers"]
      },
      {
        poolName: "any",
        allPoolGroups: false,
        workerGroupIds: ["android-demo-workers", "scenario-string-utils-workers"]
      }
    ],
    targetedBindings: [
      {
        workerGroupIds: ["android-demo-workers", "scenario-string-utils-workers"],
        functions: []
      }
    ],
    source: "control-plane",
    exclusiveInputOwner: null
  },
  {
    projectId: "agentforge",
    workerGroupIds: ["detect-env", "instagram", "rcs", "telegram"].map(
      (name) => `agentforge-${name}-workers`
    ),
    poolBindings: [],
    targetedBindings: [
      {
        workerGroupIds: ["detect-env", "instagram", "rcs", "telegram"].map(
          (name) => `agentforge-${name}-workers`
        ),
        functions: ["workerId"]
      }
    ],
    source: "control-plane",
    exclusiveInputOwner: null
  },
  {
    projectId: "batch-checks",
    workerGroupIds: ["app-a-sim", "app-b-sim"],
    poolBindings: [
      {
        poolName: "batch-check-target",
        allPoolGroups: false,
        workerGroupIds: ["app-a-sim", "app-b-sim"]
      }
    ],
    targetedBindings: [],
    source: "module",
    exclusiveInputOwner: "batch-checks"
  },
  {
    projectId: "messages",
    workerGroupIds: ["demo-sim", "app-a-sim", "app-b-sim"],
    poolBindings: [
      {
        poolName: "messaging",
        allPoolGroups: false,
        workerGroupIds: ["demo-sim", "app-a-sim", "app-b-sim"]
      }
    ],
    targetedBindings: [
      {
        workerGroupIds: ["demo-sim", "app-a-sim", "app-b-sim"],
        functions: ["workerId"]
      }
    ],
    source: "module",
    exclusiveInputOwner: "message-campaigns"
  },
  {
    projectId: "chat",
    workerGroupIds: [],
    poolBindings: [],
    targetedBindings: [],
    source: "module",
    exclusiveInputOwner: "chat"
  }
];

/** Shared declared scopes; resource enablement is independently defined by Group. */
export const MOCK_PROJECTS: MockProjectEntry[] = structuredClone(INITIAL_MOCK_PROJECTS);

export function resetMockProjects() {
  MOCK_PROJECTS.splice(
    0,
    MOCK_PROJECTS.length,
    ...structuredClone(INITIAL_MOCK_PROJECTS)
  );
}

export const MOCK_AGENT_GROUPS = ["detect-env", "instagram", "rcs", "telegram"].map(
  (name) => {
    const workerGroupId = `agentforge-${name}-workers`;
    return {
      workerGroupId,
      workerGroup:
        name === "detect-env"
          ? {
              workerGroupId,
              attributes: { source: "mock" },
              eventCodes: ["extension.worker.detect-env.scenario-catalog"]
            }
          : null
    };
  }
);
