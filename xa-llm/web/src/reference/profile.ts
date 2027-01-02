import type { Price } from "../shared/pricing";
import { useReference, type Standard } from "./catalog";
import { priceMatch } from "./pricing";
import type { Profile } from "../shared/modelProfile";

function tokens(count?: number | null) {
  if (!count) return;
  if (count % 1_000_000 === 0) return count / 1_000_000 + "M";
  if (count % 1000 === 0) return count / 1000 + "K";
  if (count % 1048576 === 0) return count / 1048576 + "M";
  if (count % 1024 === 0) return count / 1024 + "K";
  return count.toLocaleString();
}

export function mergeFacts(local?: Profile, base?: Standard): Profile {
  if (!base) return local ?? {};
  const s = local?.specifications,
    c = local?.capabilities;
  return {
    ...local,
    family: local?.family ?? base.family,
    releasedAt:
      local?.releasedAt ?? (base.released?.length === 10 ? base.released : undefined),
    inputModalities:
      local?.inputModalities ??
      (base.images == null ? undefined : base.images ? ["text", "image"] : ["text"]),
    outputModalities: local?.outputModalities ?? ["text"],
    capabilities: {
      ...c,
      reasoning: c?.reasoning ?? base.reasoning,
      toolCalling: c?.toolCalling ?? base.tools
    },
    specifications: {
      ...s,
      contextWindow: s?.contextWindow ?? (base.context || undefined),
      maxOutputTokens: s?.maxOutputTokens ?? (base.output || undefined)
    }
  };
}

function duration(s: Profile["specifications"]) {
  const min = s?.minDurationSeconds,
    max = s?.maxDurationSeconds;
  if (min && max) return (min === max ? min : min + "–" + max) + " 秒";
  if (min) return "≥ " + min + " 秒";
  if (max) return "≤ " + max + " 秒";
}

// Members receive selected facts from their catalog. The full reference is only for managers.
export function useModelProfile(manage: boolean) {
  const snapshot = manage ? useReference().snapshot : undefined;
  return (
    id: string,
    maker: string | null | undefined,
    video: boolean,
    price?: Price,
    local?: Profile
  ) => {
    const db = snapshot?.value;
    const match = !video ? priceMatch(db, maker, id) : undefined;
    const standard = match?.model;
    const facts = mergeFacts(local, standard);
    const { specifications: s, capabilities: c, inputModalities: inputs } = facts;
    const tags = [
      video ? "视频生成" : "文本",
      ...(c?.reasoning ? ["推理"] : []),
      ...(c?.toolCalling ? ["工具调用"] : []),
      ...(inputs?.includes("image") ? [video ? "图片参考" : "图片输入"] : []),
      ...(c?.audioGeneration ? ["有声视频"] : []),
      ...(inputs?.includes("audio") ? ["音频输入"] : []),
      ...(inputs?.includes("video") ? ["视频输入"] : []),
      ...(c?.structuredOutput ? ["结构化输出"] : [])
    ];
    const specs = video
      ? [
          ["分辨率", s?.resolutions?.join(" / ")],
          ["时长", duration(s)]
        ]
      : [
          ["上下文", tokens(s?.contextWindow)],
          ["最大输出", tokens(s?.maxOutputTokens)]
        ];
    const date = price?.revision
      ? String(price.revision).replace(/^(\d{4})(\d\d)(\d\d)$/, "$1-$2-$3")
      : undefined;
    return {
      id,
      video,
      tags,
      specs,
      facts,
      standard,
      status: match?.status,
      rates: video ? undefined : price ? price.rates : match?.rates,
      currency: price?.currency || "USD",
      date: date ?? db?.date,
      conditional: price?.conditional ?? standard?.prices?.some((p) => p.conditional)
    };
  };
}
export type ModelProfile = ReturnType<ReturnType<typeof useModelProfile>>;
