import { inject, reactive, type InjectionKey } from "vue";
import type { ConnectionIntent } from "../consumption/access";
import type { GroupStart } from "../consumption/groups";
import type { Destination } from "../chat/session";
export function listState() {
  return reactive({
    models: { group: "", query: "", filter: "全部模型", maker: "", list: false },
    services: { search: "", expanded: new Map<string, number>() },
    providers: {
      search: "",
      channel: "",
      usage: "",
      status: "",
      folded: new Set<string>()
    },
    remote: {
      search: "",
      channel: "",
      usage: "",
      attention: false,
      page: 1,
      expanded: new Set<string>(),
      collapsedMatches: new Set<string>()
    }
  });
}
export type TraceFilter =
  | { host: string; instance: string }
  | { model: string; requestedChannel: string; streaming: string };
export const journeyKey: InjectionKey<{
  play: (target: Destination) => void;
  createFor: (intent: ConnectionIntent) => void;
  joinFor?: (goal?: ConnectionIntent, create?: boolean) => void;
  traceFor: (filter: TraceFilter) => void;
  takeTrace: () => TraceFilter | undefined;
  videoFor?: (host: string, instance: string) => void;
  takeVideo?: () => { host: string; instance: string } | undefined;
  enrollFor?: (group: string) => void;
  openGroups?: (start: GroupStart) => void;
  filters: ReturnType<typeof listState>;
}> = Symbol("workspace journey");
export const useJourney = () => inject(journeyKey)!;
