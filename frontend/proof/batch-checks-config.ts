import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { pathToFileURL } from "node:url";
import { z } from "zod";
import {
  applyCheckTypeToDraft,
  applyPoolSelectionToDraft,
  buildCheckEntryFromDraft,
  createBlankCheckDraft,
  listHostPoolOptions,
  upsertCheckInConfiguration,
  validateEditorDraft
} from "../src/batch-checks/editor";
import { catalogSchema } from "../src/batch-checks/model";
import { configurationViewSchema } from "../src/batch-checks/settings";
import { workerGroupBindingsSchema } from "../src/runtime-viewer/worker-group-bindings";

const inputSchema = z.strictObject({
  configuration: configurationViewSchema,
  catalog: catalogSchema,
  bindings: workerGroupBindingsSchema,
  checks: z
    .array(
      z.strictObject({
        checkId: z.string().min(1),
        label: z.string().min(1),
        checkType: z.string().min(1),
        eventCode: z.string().min(1),
        poolName: z.string().min(1),
        seedsPerItem: z.number().int().positive(),
        parameters: z.record(z.string(), z.unknown()),
        pinned: z.record(z.string(), z.array(z.string()).nonempty())
      })
    )
    .nonempty()
});

/** The nightly uses the same editing transformations as the configuration drawer. */
export function generateConfiguration(raw: unknown) {
  const { configuration, catalog, bindings, checks } = inputSchema.parse(raw);
  let document = configuration.saved.configuration;
  const options = listHostPoolOptions(bindings);
  for (const intent of checks) {
    if (!bindings.workerGroup?.eventCodes.includes(intent.eventCode))
      throw new Error(`Undeclared event: ${intent.eventCode}`);
    const option = options.find((p) => p.poolName === intent.poolName);
    if (!option || option.mode !== "target_pool")
      throw new Error("Template proof requires an enabled TargetPool");
    let draft = createBlankCheckDraft(
      catalog.checkTypes,
      document.common.typeDefaults,
      [bindings.workerGroupId],
      bindings
    );
    draft = applyCheckTypeToDraft(
      draft,
      intent.checkType,
      catalog.checkTypes,
      document.common.typeDefaults
    );
    draft = applyPoolSelectionToDraft(draft, option.mode, option.poolName, bindings);
    Object.assign(draft, {
      checkId: intent.checkId,
      label: intent.label,
      eventCode: intent.eventCode,
      seedsPerItem: intent.seedsPerItem,
      unitPrice: 1,
      refillCount: 100,
      pinnedTargetDimensions: intent.pinned,
      useTypeDefaultParameters: false,
      parametersJson: JSON.stringify(intent.parameters)
    });
    const errors = validateEditorDraft(
      draft,
      Object.keys(document.checks),
      catalog.checkTypes,
      document.common.typeDefaults
    );
    if (errors.length) throw new Error(errors.join("; "));
    document = upsertCheckInConfiguration(
      document,
      intent.checkId,
      buildCheckEntryFromDraft(draft)
    );
  }
  return document;
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(resolve(process.argv[1])).href
) {
  if (process.argv.length !== 4)
    throw new Error("Usage: node batch-checks-config.mjs <input.json> <output.json>");
  const document = generateConfiguration(
    JSON.parse(readFileSync(process.argv[2], "utf8"))
  );
  writeFileSync(process.argv[3], JSON.stringify(document, null, 2) + "\n", {
    encoding: "utf8",
    flag: "wx"
  });
}
