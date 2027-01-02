import { z } from "zod";
// Same v1 surface for editing, exports and mock fixtures. Null clears a deployment override.
export const modelText = (max: number) =>
  z
    .string()
    .min(1)
    .max(max)
    .refine(
      (s) =>
        s.trim() === s &&
        !/\p{Cc}|xak_|xllm_|sk-[a-z0-9_-]{12,}|bearer\s|:\/\/[^/]*@/iu.test(s)
    );
const list = <T extends z.ZodString | z.ZodEnum>(item: T, max: number) =>
  z
    .array(item)
    .min(1)
    .max(max)
    .refine((v) => new Set(v).size === v.length)
    .nullish();
const modes = list(z.enum(["text", "image", "video", "audio"]), 4);
const limit = z.int().positive().max(2147483647).nullish();
const seconds = z.int().positive().max(86400).nullish();
const flag = z.boolean().nullish();
const source = modelText(512).refine((s) => {
  if (
    !/^https:\/\/[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}(?:\/[^?#\\\s]*)?$/.test(s) ||
    !URL.canParse(s)
  )
    return false;
  return !/\.(local|localhost|internal|lan)$/i.test(new URL(s).hostname);
});
export const profileSchema = z.strictObject({
  family: modelText(80).nullish(),
  releasedAt: z.iso.date().nullish(),
  inputModalities: modes,
  outputModalities: modes,
  specifications: z
    .strictObject({
      contextWindow: limit,
      maxInputTokens: limit,
      maxOutputTokens: limit,
      resolutions: list(z.string().regex(/^(?:[1-9][0-9]{1,4}p|[1-9][0-9]?[kK])$/), 16),
      minDurationSeconds: seconds,
      maxDurationSeconds: seconds,
      aspectRatios: list(z.string().regex(/^[1-9][0-9]{0,3}:[1-9][0-9]{0,3}$/), 16)
    })
    .nullish(),
  capabilities: z
    .strictObject({
      reasoning: flag,
      toolCalling: flag,
      structuredOutput: flag,
      audioGeneration: flag
    })
    .nullish(),
  source: z.strictObject({ url: source, asOf: z.iso.date().nullish() }).nullish()
});
export type Profile = z.infer<typeof profileSchema>;
export function fitsKind(profile: Profile | null | undefined, video: boolean) {
  if (!profile) return true;
  const { specifications: s, outputModalities: out } = profile;
  if (
    out &&
    (!out.includes(video ? "video" : "text") || (!video && out.includes("video")))
  )
    return false;
  if (
    s?.minDurationSeconds &&
    s.maxDurationSeconds &&
    s.minDurationSeconds > s.maxDurationSeconds
  )
    return false;
  return video
    ? !s?.contextWindow && !s?.maxInputTokens && !s?.maxOutputTokens
    : !s?.resolutions &&
        !s?.aspectRatios &&
        !s?.minDurationSeconds &&
        !s?.maxDurationSeconds &&
        profile.capabilities?.audioGeneration == null;
}
