import type { ComputedRef, InjectionKey } from "vue";

export const qualifiedChannelsKey: InjectionKey<ComputedRef<boolean>> = Symbol(
  "requireQualifiedChannels"
);

export const previewModeKey: InjectionKey<boolean> = Symbol("llm-preview-mode");
