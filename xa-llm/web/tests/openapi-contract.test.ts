import { quoteSchema, receiptSchema } from "@/llm/usage/video";
import { services } from "@/llm/shared/agents";
import { businessSchema } from "@/llm/usage/business";
import { reportSchema, historySchema, healthSchema } from "@/llm/usage/history";
import {
  overviewSchema,
  rosterSchema,
  detailsSchema,
  pickerSchema
} from "@/llm/usage/customers";
import { agentDirectory, agentMonth } from "@/llm/shared/agents";
import { indexSnapshot } from "@/llm/reference/catalog";
import { openapi, operation, type OpenApiSchema } from "./http-operations";
import { describe, expect, it } from "vitest";
import { z } from "zod";
import { accessSchema, issued, personal } from "@/llm/consumption/keys";
import { createDemo } from "@/llm/preview/data";
import { createPreviewTransport, supplyWire } from "@/llm/preview/transport";
import { parsePolicy, groupOptions } from "@/llm/consumption/policy";
import { lifecycleSchema } from "@/llm/shared/observations";
import { approvals } from "@/llm/supply/approvals";
import { profileSchema } from "@/llm/shared/modelProfile";
import {
  snapshotSchema,
  reviewSchema,
  documentSchema,
  libraryPath
} from "@/llm/reference/library";
import { directorySchema } from "@/llm/supply/definitions";
import { magpieReading, managementSchema, quotaSettings } from "@/llm/supply/managed";
import { channel, provider } from "@/llm/supply/summary";

function resolveSchema(schema: OpenApiSchema): OpenApiSchema {
  if (!schema.$ref) return schema;
  const prefix = "#/components/schemas/";
  if (!schema.$ref.startsWith(prefix)) {
    throw new Error(`Unsupported $ref: ${schema.$ref}`);
  }
  const name = schema.$ref.slice(prefix.length);
  const resolved = openapi.components.schemas[name];
  if (!resolved) throw new Error(`Missing OpenAPI schema: ${name}`);
  return resolved;
}

function validateAgainstOpenApi(
  schemaRef: OpenApiSchema,
  value: unknown,
  at = "$"
): string[] {
  const schema = resolveSchema(schemaRef);

  if (value === null) {
    // Backend DTO fields serialized as null or omitted are common in Java/Jackson OpenAPI exports.
    return [];
  }
  if (value === undefined) return [];

  if (schema.oneOf) {
    const matched = schema.oneOf.some(
      (candidate) => validateAgainstOpenApi(candidate, value, at).length === 0
    );
    return matched ? [] : [`${at}: did not match any oneOf schema`];
  }
  if (schema.anyOf) {
    const matched = schema.anyOf.some(
      (candidate) => validateAgainstOpenApi(candidate, value, at).length === 0
    );
    return matched ? [] : [`${at}: did not match any anyOf schema`];
  }

  if (schema.enum && !schema.enum.includes(value)) {
    return [
      `${at}: expected one of ${JSON.stringify(schema.enum)}, got ${JSON.stringify(value)}`
    ];
  }

  switch (schema.type) {
    case "string":
      return typeof value === "string"
        ? []
        : [`${at}: expected string, got ${typeof value}`];
    case "boolean":
      return typeof value === "boolean"
        ? []
        : [`${at}: expected boolean, got ${typeof value}`];
    case "integer":
      return typeof value === "number" && Number.isInteger(value)
        ? []
        : [`${at}: expected integer, got ${JSON.stringify(value)}`];
    case "number":
      return typeof value === "number" && Number.isFinite(value)
        ? []
        : [`${at}: expected number, got ${JSON.stringify(value)}`];
    case "array": {
      if (!Array.isArray(value)) return [`${at}: expected array, got ${typeof value}`];
      if (!schema.items) return [];
      const errors: string[] = [];
      for (let i = 0; i < value.length; i++) {
        errors.push(...validateAgainstOpenApi(schema.items, value[i], `${at}[${i}]`));
      }
      return errors;
    }
    case "object": {
      if (typeof value !== "object" || Array.isArray(value)) {
        return [`${at}: expected object, got ${typeof value}`];
      }
      const record = value as Record<string, unknown>;
      const errors: string[] = [];
      const props = schema.properties ?? {};
      for (const req of schema.required ?? []) {
        if (!(req in record) || record[req] === undefined) {
          errors.push(`${at}.${req}: missing required property`);
        }
      }
      for (const [key, entry] of Object.entries(record)) {
        if (Object.hasOwn(props, key)) {
          errors.push(...validateAgainstOpenApi(props[key], entry, `${at}.${key}`));
        } else if (
          schema.additionalProperties &&
          typeof schema.additionalProperties === "object"
        ) {
          errors.push(
            ...validateAgainstOpenApi(
              schema.additionalProperties,
              entry,
              `${at}.${key}`
            )
          );
        } else if (
          Object.keys(props).length > 0 &&
          schema.additionalProperties !== true
        ) {
          errors.push(
            `${at}.${key}: unexpected property not declared in OpenAPI schema`
          );
        }
      }
      return errors;
    }
    default:
      return [];
  }
}

function zodObjectKeys(schema: z.ZodObject<z.ZodRawShape>): string[] {
  return Object.keys(schema.shape).sort();
}

describe("xa-llm/web OpenAPI contract proof", () => {
  it("rejects wrong verbs and extraneous path segments on concrete requests", () => {
    const id = "04d7d705-9bb6-4b50-a57e-b9dc03ec1e8d";
    const url = "/api/v1/llm/keys/" + id + "/reset";
    expect(operation(url + "?sample=1", { method: "POST" })).toBe(
      "POST /api/v1/llm/keys/{keyId}/reset"
    );
    expect(() => operation(url)).toThrow(/Missing workspace operation/);
    expect(() => operation(url + "/extra", { method: "POST" })).toThrow(
      /Missing workspace operation/
    );
  });

  it("keeps wallet, customer, adjustment and video receipts distinct in the published API", () => {
    const paths = openapi.paths;
    const ref = (url: string, method = "get") => {
      const contract = paths["/api/v1/" + url]?.[method] as {
        responses: Record<
          string,
          { content: Record<string, { schema: OpenApiSchema }> }
        >;
      };
      return contract.responses[200].content["*/*"].schema.$ref;
    };
    expect(ref("credits/reconciliation")).toBe("#/components/schemas/WalletOverview");
    expect(ref("credits/accounts/{userId}/adjustments")).toBe(
      "#/components/schemas/CreditAdjustmentHistory"
    );
    expect(ref("credits/accounts/{userId}/adjustments", "post")).toBe(
      "#/components/schemas/CreditAdjustmentReceipt"
    );
    expect(openapi.components.schemas.WalletReceipts.properties?.rows).toMatchObject({
      items: { $ref: "#/components/schemas/WalletReceipt" }
    });
    expect(openapi.components.schemas.VideoRow.properties?.receipt).toMatchObject({
      $ref: "#/components/schemas/VideoReceipt"
    });
  });

  it("advertises model library JSON success and error documents separately", () => {
    const base = "/api/v1/llm/supply/definitions/model-library";
    for (const [suffix, method, output] of [
      ["", "get", "LibrarySnapshot"],
      ["/schema", "get", null],
      ["/review", "post", "LibraryReview"],
      ["/apply", "post", "Directory"]
    ] as const) {
      const op = openapi.paths[base + suffix][method] as {
        responses: Record<
          string,
          { content: Record<string, { schema: OpenApiSchema }> }
        >;
      };
      const result = (status: number) =>
        op.responses[status].content["application/json"].schema;
      if (output) expect(result(200).$ref).toBe("#/components/schemas/" + output);
      else expect(result(200).type).toBe("object");
      expect(result(409).$ref).toBe("#/components/schemas/LibraryError");
      expect(result(503).$ref).toBe("#/components/schemas/SupplyError");
    }
  });

  it("preserves explicit contracts for protocols and operations outside observed workspace requests", () => {
    const consumed: Array<[string, "get" | "post"]> = [
      ["/api/v1/llm/catalog", "get"],
      ["/api/v1/llm/usage/videos/prices", "get"],
      ["/api/v1/llm/usage/videos/quote", "post"],
      ["/api/v1/llm/usage/videos/{id}", "get"],
      ["/api/v1/llm/usage/videos/{id}/recheck", "post"],
      ["/api/v1/llm/usage/videos/{id}/waive", "post"],
      ["/api/v1/llm/configuration", "get"],
      ["/api/v1/llm/consumption/groups/options", "get"],
      ["/api/v1/llm/desktop/{modelProvider}/v1/messages", "post"],
      ["/api/v1/llm/desktop/{modelProvider}/v1/models", "get"],
      ["/api/v1/llm/keys/{keyId}/revoke", "post"],
      ["/api/v1/llm/members/groups", "get"],
      ["/api/v1/llm/agents/{id}/offers", "get"],
      ["/api/v1/llm/agents/{id}/offers", "post"],
      ["/api/v1/projects/{projectId}/enrollments/request", "post"],
      ["/api/v1/projects/{projectId}/enrollments/offers", "get"],
      ["/api/v1/projects/{projectId}/enrollments/confirm", "post"],
      ["/api/v1/projects/{projectId}/enrollments/status", "post"],
      ["/api/v1/projects/{projectId}/enrollments/claim", "post"],
      ["/api/v1/llm/customers", "get"],
      ["/api/v1/llm/customers/history", "get"],
      ["/api/v1/llm/customers/statistics", "get"],
      ["/api/v1/llm/customers/export", "get"],
      ["/api/v1/llm/playground/messages", "post"],
      ["/api/v1/llm/supply/approvals", "post"],
      ["/api/v1/llm/supply/approvals/remove", "post"],
      ["/api/v1/llm/supply/channels", "post"],
      ["/api/v1/llm/supply/channels/{id}/adopt", "post"],
      ["/api/v1/llm/supply/channels/{id}/link", "post"],
      ["/api/v1/llm/supply/cooldowns", "post"],
      ["/api/v1/llm/supply/cooldowns/observe", "post"],
      ["/api/v1/llm/supply/channels/{id}/remove", "post"],
      ["/api/v1/llm/supply/definitions/model-providers", "post"],
      ["/api/v1/llm/supply/definitions/models", "post"],
      ["/api/v1/llm/supply/hosts/instances", "post"],
      ["/api/v1/llm/supply/hosts/observe", "post"],
      ["/api/v1/llm/supply/instances/{id}/configure", "post"],
      ["/api/v1/llm/supply/instances/{id}/disable", "post"],
      ["/api/v1/llm/supply/instances/{id}/enable", "post"],
      ["/api/v1/llm/supply/instances/{id}/retire", "post"],
      ["/api/v1/llm/supply/instances/{id}/verify", "post"],
      ["/api/v1/llm/supply/magpie/discover", "post"],
      ["/api/v1/llm/v1/messages", "post"],
      ["/api/v1/llm/v1/responses", "post"],
      ["/api/v1/llm/v1/models", "get"]
    ];

    const missing = consumed
      .filter(([p, method]) => !openapi.paths[p]?.[method])
      .map(([p, method]) => `${method.toUpperCase()} ${p}`);

    expect(missing, "Missing a pinned protocol or independent operation.").toEqual([]);
  });

  it("separates the business report, regular Usage and wallet schema names", () => {
    expect(openapi.paths["/api/v1/llm/usage/reconciliation"]?.get).toMatchObject({
      responses: {
        "200": {
          content: {
            "*/*": { schema: { $ref: "#/components/schemas/UsageBusinessReport" } }
          }
        }
      }
    });
    expect(
      openapi.components.schemas.UsageBusinessReport?.properties?.period?.$ref
    ).toBe("#/components/schemas/UsageBusinessPeriod");
    expect(openapi.components.schemas.Period?.properties).toHaveProperty("enabledAt");
    expect(openapi.components.schemas.Report?.properties).toHaveProperty("ranking");
  });

  it("keeps frontend Zod schemas bidirectionally aligned with OpenAPI component schemas", () => {
    const pairs: Array<{
      name: string;
      zodSchema: z.ZodObject<z.ZodRawShape>;
      openapiName: string;
      strict: boolean;
    }> = [
      {
        name: "usage/business.ts#report",
        zodSchema: businessSchema,
        openapiName: "UsageBusinessReport",
        strict: true
      },
      {
        name: "usage/business.ts#totals",
        zodSchema: businessSchema.shape.global,
        openapiName: "UsageBusinessTotals",
        strict: true
      },
      {
        name: "usage/video.ts#quote",
        zodSchema: quoteSchema,
        openapiName: "VideoQuote",
        strict: true
      },
      {
        name: "usage/video.ts#receipt",
        zodSchema: receiptSchema,
        openapiName: "VideoReceipt",
        strict: true
      },
      {
        name: "shared/agents.ts#services",
        zodSchema: services,
        openapiName: "CustomerServices",
        strict: true
      },
      {
        name: "usage/customers.ts#overview",
        zodSchema: overviewSchema,
        openapiName: "Overview",
        strict: true
      },
      {
        name: "usage/customers.ts#picker",
        zodSchema: pickerSchema,
        openapiName: "CustomerDirectory",
        strict: true
      },
      {
        name: "usage/customers.ts#roster",
        zodSchema: rosterSchema(true),
        openapiName: "Customers",
        strict: true
      },
      {
        name: "usage/customers.ts#details",
        zodSchema: detailsSchema,
        openapiName: "Details",
        strict: true
      },
      {
        name: "usage/customers.ts#detail",
        zodSchema: detailsSchema.shape.rows.element,
        openapiName: "Detail",
        strict: true
      },
      {
        name: "usage/customers.ts#metrics",
        zodSchema: overviewSchema.shape.totals,
        openapiName: "Metrics",
        strict: true
      },
      {
        name: "shared/agents.ts#month",
        zodSchema: agentMonth,
        openapiName: "AgentMonth",
        strict: true
      },
      {
        name: "consumption/policy.ts#groupOptions",
        zodSchema: groupOptions,
        openapiName: "Options",
        strict: true
      },
      {
        name: "shared/agents.ts#directory",
        zodSchema: agentDirectory.element,
        openapiName: "Agent",
        strict: true
      },
      {
        name: "consumption/keys.ts#accessSchema",
        zodSchema: accessSchema,
        openapiName: "Offers",
        strict: true
      },
      {
        name: "consumption/keys.ts#personal",
        zodSchema: personal,
        openapiName: "KeyAccess",
        strict: true
      },
      {
        name: "consumption/keys.ts#issued",
        zodSchema: issued,
        openapiName: "Issued",
        strict: true
      },
      {
        name: "supply/approvals.ts#approvals",
        zodSchema: approvals,
        openapiName: "Approvals",
        strict: true
      },
      {
        name: "profileSchema",
        zodSchema: profileSchema,
        openapiName: "ModelProfile",
        strict: true
      },
      {
        name: "capabilities",
        zodSchema: profileSchema.shape.capabilities.unwrap().unwrap(),
        openapiName: "ProfileCapabilities",
        strict: true
      },
      {
        name: "specifications",
        zodSchema: profileSchema.shape.specifications.unwrap().unwrap(),
        openapiName: "ProfileSpecifications",
        strict: true
      },
      {
        name: "source",
        zodSchema: profileSchema.shape.source.unwrap().unwrap(),
        openapiName: "ProfileSource",
        strict: true
      },
      {
        name: "documentSchema",
        zodSchema: documentSchema,
        openapiName: "ModelDocument",
        strict: true
      },
      {
        name: "reviewSchema",
        zodSchema: reviewSchema,
        openapiName: "LibraryReview",
        strict: true
      },
      {
        name: "supply/definitions.ts#directorySchema",
        zodSchema: directorySchema,
        openapiName: "Directory",
        strict: true
      },
      {
        name: "supply/managed.ts#managementSchema",
        zodSchema: managementSchema,
        openapiName: "View",
        strict: true
      },
      {
        name: "supply/managed.ts#quotaSettings",
        zodSchema: quotaSettings,
        openapiName: "QuotaSettings",
        strict: true
      },
      {
        name: "supply/managed.ts#magpieReading",
        zodSchema: magpieReading,
        openapiName: "LlmMagpieDetails",
        strict: false
      },
      {
        name: "shared/observations.ts#lifecycleSchema",
        zodSchema: lifecycleSchema,
        openapiName: "Lifecycle",
        strict: true
      },
      {
        name: "supply/summary.ts#channel",
        zodSchema: channel,
        openapiName: "SupplyChannel",
        strict: true
      },
      {
        name: "supply/summary.ts#provider",
        zodSchema: provider,
        openapiName: "SupplyInstance",
        strict: true
      }
    ];

    const mismatches: string[] = [];
    for (const pair of pairs) {
      const apiSchema = openapi.components.schemas[pair.openapiName];
      expect(apiSchema, `Missing OpenAPI schema ${pair.openapiName}`).toBeDefined();
      const apiKeys = new Set(Object.keys(apiSchema.properties ?? {}));
      const zodKeys = new Set(zodObjectKeys(pair.zodSchema));

      const phantomInFrontend = [...zodKeys].filter((k) => !apiKeys.has(k));
      if (phantomInFrontend.length) {
        mismatches.push(
          `${pair.name} declares keys missing from OpenAPI ${pair.openapiName}: ${phantomInFrontend.join(", ")}`
        );
      }

      if (pair.strict) {
        const missingFromStrictZod = [...apiKeys].filter((k) => !zodKeys.has(k));
        if (missingFromStrictZod.length) {
          mismatches.push(
            `OpenAPI ${pair.openapiName} declares keys not accepted by strict Zod ${pair.name}: ${missingFromStrictZod.join(", ")}`
          );
        }
      }
    }

    expect(
      mismatches,
      `Frontend Zod schemas and OpenAPI schemas diverged:\n${mismatches.join("\n")}`
    ).toEqual([]);
  });

  it("validates preview/demo payloads against both OpenAPI schemas and frontend Zod schemas", async () => {
    const demo = createDemo();

    const dir = supplyWire(demo.data.value.directory);
    expect(() => directorySchema.parse(dir)).not.toThrow();
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/Directory" }, dir)
    ).toEqual([]);

    const managed = supplyWire(demo.managed());
    expect(() => managementSchema.parse(managed)).not.toThrow();
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/View" }, managed)
    ).toEqual([]);

    const keys = await demo.consumer("first", "/keys");
    expect(() => z.array(personal).parse(keys)).not.toThrow();
    expect(
      validateAgainstOpenApi(
        { type: "array", items: { $ref: "#/components/schemas/KeyAccess" } },
        keys
      )
    ).toEqual([]);

    const approvalSnapshot = await demo.consumer("first", "/supply/approvals");
    expect(() => approvals.parse(approvalSnapshot)).not.toThrow();
    expect(
      validateAgainstOpenApi(
        { $ref: "#/components/schemas/Approvals" },
        approvalSnapshot
      )
    ).toEqual([]);

    const catalog = await demo
      .source("admin", true, true)
      .catalog(new AbortController().signal);
    expect(catalog).toBeTruthy();
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/Catalog" }, catalog)
    ).toEqual([]);

    const strictDemo = createDemo({ strict: true });
    expect(() =>
      managementSchema.parse(supplyWire(strictDemo.managed()))
    ).not.toThrow();
    expect(
      validateAgainstOpenApi(
        { $ref: "#/components/schemas/View" },
        supplyWire(strictDemo.managed())
      )
    ).toEqual([]);

    const transport = createPreviewTransport(strictDemo);
    const signal = new AbortController().signal;
    const adminCaller = {
      userId: "1000",
      role: "admin",
      accessKey: "xak_preview_test"
    };
    const memberCaller = {
      userId: "first",
      role: "member",
      accessKey: "xak_preview_test"
    };

    const access = (await transport(
      "/api/v1/llm",
      signal,
      "/consumption",
      undefined,
      memberCaller
    )) as Record<string, unknown>;
    expect(() => accessSchema.parse(access)).not.toThrow();
    const openApiAccessKeys = Object.keys(
      openapi.components.schemas.Offers.properties ?? {}
    ).sort();
    expect(Object.keys(access).sort()).toEqual(openApiAccessKeys);
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/Offers" }, access)
    ).toEqual([]);

    const policy = await transport(
      "/api/v1/llm",
      signal,
      "/consumption/groups",
      undefined,
      adminCaller
    );
    expect(() => parsePolicy(policy)).not.toThrow();
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/Policy" }, policy)
    ).toEqual([]);

    const enrollment = await transport(
      "/api/v1/llm",
      signal,
      "/members/groups",
      undefined,
      adminCaller
    );
    expect(
      validateAgainstOpenApi(
        { type: "array", items: { $ref: "#/components/schemas/EnrollmentGroup" } },
        enrollment
      )
    ).toEqual([]);

    for (const [path, name, contract] of [
      ["/usage/history?scope=global", "History", historySchema],
      ["/usage/statistics?scope=global", "Report", reportSchema],
      ["/usage/storage", "Health", healthSchema]
    ] as const) {
      const raw = await transport("/api/v1/llm", signal, path, undefined, adminCaller);
      expect(() => contract.parse(raw)).not.toThrow();
      expect(
        validateAgainstOpenApi({ $ref: "#/components/schemas/" + name }, raw)
      ).toEqual([]);
    }

    const reference = await transport(
      "/api/v1/llm",
      signal,
      "/supply/model-reference",
      undefined,
      adminCaller
    );
    expect(
      indexSnapshot(reference as Parameters<typeof indexSnapshot>[0]).models.size
    ).toBeGreaterThan(0);
    const usage = await transport(
      "/api/v1/llm",
      signal,
      "/usage?scope=global&view=recent",
      undefined,
      adminCaller
    );
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/UsagePage" }, usage)
    ).toEqual([]);

    const supply = await transport(
      "/api/v1/llm",
      signal,
      "/supply",
      undefined,
      adminCaller
    );
    expect(() => managementSchema.parse(supply)).not.toThrow();
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/View" }, supply)
    ).toEqual([]);

    const library = "/supply" + libraryPath;
    const exported = snapshotSchema.parse(
      await transport("/api/v1/llm", signal, library, undefined, adminCaller)
    );
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/LibrarySnapshot" }, exported)
    ).toEqual([]);
    const preview = reviewSchema.parse(
      await transport("/api/v1/llm", signal, library + "/review", exported, adminCaller)
    );
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/LibraryReview" }, preview)
    ).toEqual([]);
    expect(preview.changes.every((c) => c.operation === "unchanged")).toBe(true);
    await expect(
      transport(
        "/api/v1/llm",
        signal,
        library + "/apply",
        { ...exported, confirmation: preview.confirmation },
        memberCaller
      )
    ).rejects.toMatchObject({ status: 403 });
    const definitions = await transport(
      "/api/v1/llm",
      signal,
      "/supply/definitions",
      undefined,
      adminCaller
    );
    expect(() => directorySchema.parse(definitions)).not.toThrow();
    expect(
      validateAgainstOpenApi({ $ref: "#/components/schemas/Directory" }, definitions)
    ).toEqual([]);
  });
});
