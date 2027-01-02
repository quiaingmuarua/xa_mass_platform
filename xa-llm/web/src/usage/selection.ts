import type { LocationQuery } from "vue-router";

// Only share stable, personal query coordinates. Never serialize a caller,
// an operator's global scope, a cursor, a raw form or a credential.
export const keyId = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
export function usageSelection(query: LocationQuery) {
  const values: Record<string, string> = {};
  function take(name: string, allowed: RegExp) {
    const value = query[name];
    if (
      typeof value === "string" &&
      !/^(?:xak|xllm)_/.test(value) &&
      allowed.test(value)
    )
      values[name] = value;
  }
  take("key", keyId);
  take("messageId", /^[a-zA-Z0-9_.:-]{1,128}$/);
  if (!values.messageId) take("callId", /^[a-zA-Z0-9_.:-]{1,128}$/);
  take("maker", /^[a-zA-Z0-9_-]{1,64}$/);
  take("channel", /^[a-zA-Z0-9_-]{1,64}$/);
  take("streaming", /^(true|false)$/);
  take("pricing", /^(priced|estimated|unpriced|incomplete|not_applicable)$/);
  take(
    "consumptionPricing",
    /^(priced|estimated|free|unpriced|incomplete|not_applicable|legacy)$/
  );
  take("model", /^[a-zA-Z0-9_./-]{1,128}$/);
  take("requestedChannel", /^[a-zA-Z0-9_-]{1,64}$/);
  take("entrypoint", /^(native|desktop|playground|responses)$/);
  take(
    "outcome",
    /^(completed|rejected|timeout|upstream_error|execution_error|interrupted|unknown)$/
  );
  take("period", /^(today|yesterday|7d|30d|month|previous|15m|custom)$/);
  if (values.period === "custom") {
    take("from", /^\d{4}-\d{2}-\d{2}$/);
    take("to", /^\d{4}-\d{2}-\d{2}$/);
  }
  return values;
}
