import { afterEach, beforeEach, describe, expect, it } from "vitest";
import {
  applyCheckTypeToDraft,
  applyGroupBindingsToDraft,
  applyPoolSelectionToDraft,
  buildCheckEntryFromDraft,
  checkToEditorDraft,
  createBlankCheckDraft,
  listHostPoolOptions,
  removeCheckFromConfiguration,
  upsertCheckInConfiguration,
  validateEditorDraft,
  type CheckEntry
} from "@/batch-checks/editor";
import type { CheckType } from "@/batch-checks/model";
import { SIMULATED_CONTRACT, type BatchCheckSettings } from "@/batch-checks/settings";
import { consoleIdentity } from "@/console-identity";
import { mockWorkerGroupBindings } from "@/runtime-viewer/worker-group-bindings";
import { MockUserDirectorySource } from "@/user-directory-source";
import { FundedBatchCheckSource } from "./batch-check-credit-fixture";
import { CALLER } from "./batch-check-fixture";
import { devKey } from "./identity-fixture";
import { generateConfiguration } from "../proof/batch-checks-config";

describe("Batch Checks guided editor model", () => {
  let checkTypes: CheckType[];
  let baseConfig: BatchCheckSettings;
  let typeDefaults: Record<string, Record<string, unknown>>;
  const appABindings = mockWorkerGroupBindings("app-a-sim");
  const demoBindings = mockWorkerGroupBindings("demo-sim");

  beforeEach(async () => {
    const source = new FundedBatchCheckSource(new MockUserDirectorySource());
    await consoleIdentity.login(devKey("1000"));
    const view = await source.loadConfiguration(CALLER);
    checkTypes = view.checkTypes;
    baseConfig = view.saved.configuration;
    typeDefaults = baseConfig.common.typeDefaults;
  });

  afterEach(() => {
    consoleIdentity.logout();
  });

  it("lists host pool options in target_pool -> fixed_window -> basic_pool priority without duplicates", () => {
    const appAOptions = listHostPoolOptions(appABindings);
    expect(appAOptions[0]).toMatchObject({
      mode: "target_pool",
      poolName: "batch-check-target",
      functionName: "worker.batch-check.target"
    });
    expect(appAOptions.map((opt) => opt.poolName)).toEqual([
      "batch-check-target",
      "any",
      "messaging"
    ]);

    const demoOptions = listHostPoolOptions(demoBindings);
    expect(demoOptions.map((opt) => [opt.mode, opt.poolName])).toEqual([
      ["basic_pool", "any"],
      ["basic_pool", "country"],
      ["basic_pool", "messaging"]
    ]);
  });

  it("creates a blank draft pre-filled from the first available host group and pool", () => {
    const draft = createBlankCheckDraft(
      checkTypes,
      typeDefaults,
      ["app-a-sim", "demo-sim"],
      appABindings
    );

    expect(draft.mode).toBe("create");
    expect(draft.checkId).toBe("");
    expect(draft.workerGroupId).toBe("app-a-sim");
    expect(draft.eventCode).toBe("extension.worker.app.registration.check");
    expect(draft.poolMode).toBe("target_pool");
    expect(draft.selectedPoolName).toBe("batch-check-target");
    expect(draft.selectedFunctionName).toBe("worker.batch-check.target");
    expect(draft.useTypeDefaultParameters).toBe(true);
    expect(draft.refillCount).toBe(100);
  });

  it("leaves unknown Pool protocols to custom JSON instead of fabricating empty inputs", () => {
    const bindings = structuredClone(demoBindings);
    bindings.matching.pools.push("sms-reception", "custom-qualified");
    bindings.matching.functions.push(
      { name: "worker.sms.available", poolName: "sms-reception" },
      { name: "worker.custom.available", poolName: "custom-qualified" }
    );
    expect(listHostPoolOptions(bindings).map((p) => p.poolName)).not.toContain(
      "sms-reception"
    );
    expect(listHostPoolOptions(bindings).map((p) => p.poolName)).not.toContain(
      "custom-qualified"
    );
    bindings.matching.pools = ["sms-reception"];
    bindings.matching.functions = [
      { name: "worker.sms.available", poolName: "sms-reception" }
    ];
    const draft = createBlankCheckDraft(
      checkTypes,
      typeDefaults,
      [bindings.workerGroupId],
      bindings
    );
    expect(draft.poolMode).toBe("custom");
    expect(draft.selectedFunctionName).toBe("");
    expect(JSON.parse(draft.customRefillJson)).toEqual([]);
  });

  it("generates the proof document through production editing without mutating its input", async () => {
    const source = new FundedBatchCheckSource(new MockUserDirectorySource());
    const configuration = await source.loadConfiguration(CALLER);
    const input = {
      configuration,
      catalog: await source.catalog(),
      bindings: appABindings,
      checks: [
        {
          checkId: "generated-check",
          label: "Generated",
          checkType: SIMULATED_CONTRACT,
          eventCode: "extension.worker.app.registration.check",
          poolName: "batch-check-target",
          seedsPerItem: 1,
          parameters: {
            ranges: {
              registered: [0, 500],
              unregistered: [500, 1000],
              failed: [1000, 1000]
            },
            delayMs: [10, 50]
          },
          pinned: { country: ["US"] }
        }
      ]
    };
    const original = JSON.stringify(input);
    const generated = generateConfiguration(input);
    expect(JSON.stringify(input)).toBe(original);
    expect(generated.checks["generated-check"].execution).toEqual({
      eventCode: "extension.worker.app.registration.check",
      seedsPerItem: 1,
      refill: [
        { poolName: "batch-check-target", target: { country: ["US"] }, count: 100 }
      ],
      workerSelector: {
        executorName: "worker.batch-check.target",
        input: { country: ["US"] }
      }
    });
    expect(() =>
      generateConfiguration({
        ...input,
        checks: [{ ...input.checks[0], poolName: "any" }]
      })
    ).toThrow("TargetPool");
  });

  it("round-trips TargetPool check with pinned dimensions synced to refill.target and workerSelector.input", () => {
    const draft = createBlankCheckDraft(
      checkTypes,
      typeDefaults,
      ["app-a-sim"],
      appABindings
    );
    draft.checkId = "app-a-us-ios";
    draft.label = "App A 美国 iOS";
    draft.pinnedTargetDimensions = {
      country: ["US", "GB", "US"],
      device: ["ios"]
    };
    draft.refillCount = 60;

    expect(
      validateEditorDraft(
        draft,
        Object.keys(baseConfig.checks),
        checkTypes,
        typeDefaults
      )
    ).toEqual([]);

    const entry = buildCheckEntryFromDraft(draft);
    expect(entry).toMatchObject({
      label: "App A 美国 iOS",
      unitPrice: 1,
      workerGroupId: "app-a-sim",
      checkType: SIMULATED_CONTRACT,
      execution: {
        eventCode: "extension.worker.app.registration.check",
        seedsPerItem: 1,
        refill: [
          {
            poolName: "batch-check-target",
            target: { country: ["GB", "US"], device: ["ios"] },
            count: 60
          }
        ],
        workerSelector: {
          executorName: "worker.batch-check.target",
          input: { country: ["GB", "US"], device: ["ios"] }
        }
      }
    });
    expect(entry.parameters).toBeUndefined();

    const reopened = checkToEditorDraft(
      "app-a-us-ios",
      entry,
      checkTypes,
      typeDefaults,
      [...Object.keys(baseConfig.checks), "app-a-us-ios"],
      appABindings,
      "edit"
    );
    expect(reopened.mode).toBe("edit");
    expect(reopened.poolMode).toBe("target_pool");
    expect(reopened.selectedPoolName).toBe("batch-check-target");
    expect(reopened.pinnedTargetDimensions).toEqual({
      country: ["GB", "US"],
      device: ["ios"]
    });
    expect(reopened.useTypeDefaultParameters).toBe(true);
  });

  it("generates unique checkId suffixes on duplicate and preserves custom multi-refill losslessly", () => {
    const customEntry: CheckEntry = {
      label: "双路补给自定义",
      unitPrice: 3,
      workerGroupId: "app-a-sim",
      checkType: SIMULATED_CONTRACT,
      execution: {
        eventCode: "extension.worker.app.registration.check",
        seedsPerItem: 1,
        refill: [
          { poolName: "batch-check-target", target: { country: ["US"] }, count: 40 },
          { poolName: "any", target: {}, count: 20 }
        ],
        workerSelector: {
          executorName: "worker.batch-check.target",
          input: { country: ["US"] }
        }
      },
      parameters: {
        ranges: {
          registered: [0, 1000],
          unregistered: [1000, 1000],
          failed: [1000, 1000]
        },
        delayMs: [5, 10]
      }
    };

    const dup1 = checkToEditorDraft(
      "custom-dual",
      customEntry,
      checkTypes,
      typeDefaults,
      ["custom-dual"],
      appABindings,
      "duplicate"
    );
    expect(dup1.checkId).toBe("custom-dual-copy");
    expect(dup1.label).toBe("双路补给自定义（副本）");
    expect(dup1.poolMode).toBe("custom");
    expect(dup1.useTypeDefaultParameters).toBe(false);
    expect(buildCheckEntryFromDraft(dup1).execution).toEqual(customEntry.execution);
    expect(buildCheckEntryFromDraft(dup1).parameters).toEqual(customEntry.parameters);

    const dup2 = checkToEditorDraft(
      "custom-dual",
      customEntry,
      checkTypes,
      typeDefaults,
      ["custom-dual", "custom-dual-copy"],
      appABindings,
      "duplicate"
    );
    expect(dup2.checkId).toBe("custom-dual-copy-2");
  });

  it("updates eventCode, pool selection, seedsPerItem cap, and parameters on group/pool/type switches", () => {
    let draft = createBlankCheckDraft(
      checkTypes,
      typeDefaults,
      ["app-a-sim", "demo-sim"],
      appABindings
    );
    draft.pinnedTargetDimensions = { country: ["US"] };

    // Switching to demo-sim (which only has basic pools) updates event & clears target dimensions
    draft = applyGroupBindingsToDraft(draft, "demo-sim", demoBindings);
    expect(draft.workerGroupId).toBe("demo-sim");
    expect(draft.eventCode).toBe("extension.worker.string.md5");
    expect(draft.poolMode).toBe("basic_pool");
    expect(draft.selectedPoolName).toBe("any");
    expect(draft.selectedFunctionName).toBe("worker.any");
    expect(draft.pinnedTargetDimensions).toEqual({});

    // Supply and consumption deliberately have different Country protocols.
    draft = applyPoolSelectionToDraft(draft, "basic_pool", "country", demoBindings);
    draft.basicCountryFilter = ["GB", "CN"];
    const countryEntry = buildCheckEntryFromDraft(draft);
    expect(countryEntry.execution.refill[0]).toEqual({
      poolName: "country",
      target: { "worker.country": ["CN", "GB"] },
      count: 100
    });
    expect(countryEntry.execution.workerSelector).toEqual({
      executorName: "worker.country",
      input: ["CN", "GB"]
    });
    const reopened = checkToEditorDraft(
      "country-check",
      countryEntry,
      checkTypes,
      typeDefaults,
      [],
      demoBindings
    );
    expect(reopened.poolMode).toBe("basic_pool");
    expect(reopened.basicCountryFilter).toEqual(["CN", "GB"]);
    expect(buildCheckEntryFromDraft(reopened)).toEqual(countryEntry);

    // Switching checkType clamps seedsPerItem and refreshes parameter template
    draft.seedsPerItem = 50;
    draft = applyCheckTypeToDraft(draft, SIMULATED_CONTRACT, checkTypes, typeDefaults);
    expect(draft.seedsPerItem).toBe(1);
    expect(draft.useTypeDefaultParameters).toBe(true);
  });

  it("validates duplicate checkId, bounds, malformed JSON, 4096-char limit, and missing typeDefaults", () => {
    const draft = createBlankCheckDraft(
      checkTypes,
      typeDefaults,
      ["app-a-sim"],
      appABindings
    );
    draft.checkId = "app-a-registration";
    draft.label = "";
    draft.unitPrice = 0;
    draft.seedsPerItem = 99;
    draft.refillCount = 1001;

    const errors = validateEditorDraft(
      draft,
      Object.keys(baseConfig.checks),
      checkTypes,
      {}
    );
    expect(errors.some((e) => e.includes("已存在"))).toBe(true);
    expect(errors.some((e) => e.includes("label"))).toBe(true);
    expect(errors.some((e) => e.includes("unitPrice"))).toBe(true);
    expect(errors.some((e) => e.includes("seedsPerItem"))).toBe(true);
    expect(errors.some((e) => e.includes("count"))).toBe(true);
    expect(errors.some((e) => e.includes("typeDefaults"))).toBe(true);

    // Custom JSON & 4096 char limits
    const customDraft = applyPoolSelectionToDraft(draft, "custom", "", appABindings);
    customDraft.mode = "edit";
    customDraft.label = "ok";
    customDraft.unitPrice = 1;
    customDraft.seedsPerItem = 1;
    customDraft.useTypeDefaultParameters = false;
    customDraft.customRefillJson = "{bad json";
    customDraft.customSelectorJson = JSON.stringify({
      executorName: "worker.any",
      input: { pad: "x".repeat(4200) }
    });
    customDraft.parametersJson = JSON.stringify({ pad: "y".repeat(4200) });

    const customErrors = validateEditorDraft(
      customDraft,
      Object.keys(baseConfig.checks),
      checkTypes,
      typeDefaults
    );
    expect(customErrors.some((e) => e.includes("refill JSON"))).toBe(true);
    expect(customErrors.some((e) => e.includes("workerSelector 超出"))).toBe(true);
    expect(customErrors.some((e) => e.includes("契约参数超出"))).toBe(true);
  });

  it("upserts checks in sorted key order and blocks deleting the last remaining check", () => {
    const newEntry = baseConfig.checks["app-a-registration"];
    const withAdded = upsertCheckInConfiguration(
      baseConfig,
      "aaa-first-check",
      newEntry
    );
    expect(Object.keys(withAdded.checks)[0]).toBe("aaa-first-check");
    expect(withAdded.common).toEqual(baseConfig.common);

    const afterDelete = removeCheckFromConfiguration(withAdded, "aaa-first-check");
    expect(afterDelete.checks["aaa-first-check"]).toBeUndefined();

    const singleCheckConfig = {
      common: baseConfig.common,
      checks: { only: newEntry }
    };
    expect(() => removeCheckFromConfiguration(singleCheckConfig, "only")).toThrow(
      "至少保留一项检查能力"
    );
  });
});
