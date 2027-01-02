import type { ComputedRef, InjectionKey, Component } from "vue";

export const qualifiedChannelsKey: InjectionKey<ComputedRef<boolean>> = Symbol(
  "requireQualifiedChannels"
);

// Only the workspace data source that implements fixed consumption groups provides this capability.
export const consumptionGroupsKey: InjectionKey<
  | false
  | {
      editor: Component;
      overview: Component;
      confirm: string;
      simulate: string;
      reserve: string;
      restore: (id: string) => string;
    }
> = Symbol("consumption-groups");

export const previewModeKey: InjectionKey<boolean> = Symbol("llm-preview-mode");
