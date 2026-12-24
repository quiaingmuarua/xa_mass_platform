import { describe, expect, it } from "vitest";

import { filterCurrentSample, ownerOptions, ownerLabel } from "@/runtime-viewer/filter";
import { worker } from "./fixtures";

describe("filterCurrentSample", () => {
  it("sorts the unstable sample by Worker ID without mutating it", () => {
    const workers = [worker("group-a", "worker-z"), worker("group-a", "worker-a")];

    expect(filterCurrentSample(workers, "").map((value) => value.workerId)).toEqual([
      "worker-a",
      "worker-z"
    ]);
    expect(workers.map((value) => value.workerId)).toEqual(["worker-z", "worker-a"]);
  });

  it("filters only the current in-memory sample across safe text fields", () => {
    const first = worker("group-a", "worker-a");
    first.workerProperties = { region: "Shanghai" };
    const second = worker("group-a", "worker-b");

    expect(filterCurrentSample([first, second], "shanghai")).toEqual([first]);
    expect(filterCurrentSample([first, second], "not-present")).toEqual([]);
  });
});

it("filters by registered ID independently of names, properties and observation labels", () => {
  const names = new Map([
    ["alice", "同名"],
    ["bobb", "同名"],
    ["unknown", "unknown"]
  ]);
  const rows = ["alice", "bobb", "unknown"].map((providerUserId, i) => ({
    ...worker("g", "w" + i),
    providerUserId,
    providerOwnerStatus: "registered" as const,
    workerProperties: { userId: "bobb", owner: "alice", region: i ? "west" : "east" }
  }));
  const failed = { ...worker("g", "w3"), providerOwnerStatus: "unknown" as const };
  const sample = [...rows, failed];
  expect(filterCurrentSample(sample, "同名", "", names)).toEqual(rows.slice(0, 2));
  expect(filterCurrentSample(sample, "同名")).toEqual([]);
  expect(filterCurrentSample(sample, "", "alice", names)).toEqual([rows[0]]);
  expect(filterCurrentSample(sample, "east", "bobb", names)).toEqual([]);
  expect(filterCurrentSample(sample, "", "unknown", names)).toEqual([rows[2]]);
  expect(filterCurrentSample(sample, "", ":unknown", names)).toEqual([failed]);
  expect(ownerOptions(sample, names, "none")).toEqual(
    expect.arrayContaining([
      { value: "alice", label: "同名 · alice", count: 1 },
      { value: "bobb", label: "同名 · bobb", count: 1 },
      { value: "none", label: "none", count: 0 }
    ])
  );
  expect(ownerLabel(rows[2]!, names)).toBe("unknown");
  expect(ownerLabel(rows[0]!, new Map())).toBe("alice");
});
