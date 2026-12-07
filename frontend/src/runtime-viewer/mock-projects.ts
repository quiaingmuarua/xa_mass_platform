/** Shared declared scopes; resource enablement is independently defined by Group. */
export const MOCK_PROJECTS = [
  {
    projectId: "scenario-workers",
    workerGroupIds: [
      "scenario-phone-number-workers",
      "scenario-string-utils-workers",
      "android-demo-workers"
    ]
  },
  {
    projectId: "pool-validation",
    workerGroupIds: ["android-demo-workers", "scenario-string-utils-workers"]
  },
  {
    projectId: "agentforge",
    workerGroupIds: ["detect-env", "instagram", "rcs", "telegram"].map(
      (name) => `agentforge-${name}-workers`
    )
  },
  {
    projectId: "batch-checks",
    workerGroupIds: ["app-a-sim", "app-b-sim"]
  },
  {
    projectId: "messages",
    workerGroupIds: ["demo-sim", "app-a-sim", "app-b-sim"]
  }
];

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
