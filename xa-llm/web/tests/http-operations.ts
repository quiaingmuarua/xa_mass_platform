import fs from "node:fs";
import path from "node:path";

export interface OpenApiSchema {
  $ref?: string;
  type?: string;
  properties?: Record<string, OpenApiSchema>;
  additionalProperties?: boolean | OpenApiSchema;
  items?: OpenApiSchema;
  enum?: unknown[];
  required?: string[];
  nullable?: boolean;
  oneOf?: OpenApiSchema[];
  anyOf?: OpenApiSchema[];
}

interface OpenApiDocument {
  paths: Record<string, Record<string, unknown>>;
  components: {
    schemas: Record<string, OpenApiSchema>;
  };
}

const repoRoot = fs.existsSync(path.resolve(process.cwd(), "xa-llm/web/src"))
  ? process.cwd()
  : path.resolve(process.cwd(), "..");
const openapiPath = path.join(repoRoot, "frontend/public/reference/openapi.json");
export const openapi = JSON.parse(
  fs.readFileSync(openapiPath, "utf8")
) as OpenApiDocument;

// Match the final HTTP request, including dynamic segments and Project routes.
// Never record query text, request headers or bodies here.
const templates = Object.keys(openapi.paths)
  .filter((p) => p.includes("{"))
  .map((path) => ({
    path,
    segments: path.split("/")
  }));
export function operation(input: RequestInfo | URL, init?: RequestInit) {
  const request = input instanceof Request ? input : undefined;
  const path = new URL(request?.url ?? String(input), "https://workspace.test")
    .pathname;
  const method = (init?.method ?? request?.method ?? "GET").toLowerCase();
  const actual = path.split("/");
  const route = Object.hasOwn(openapi.paths, path)
    ? path
    : templates.find(
        ({ segments }) =>
          segments.length === actual.length &&
          segments.every(
            (s, i) =>
              s === actual[i] || (s.startsWith("{") && s.endsWith("}") && !!actual[i])
          )
      )?.path;
  if (!route || !openapi.paths[route][method])
    throw new Error("Missing workspace operation: " + method + " " + path);
  return method.toUpperCase() + " " + route;
}
