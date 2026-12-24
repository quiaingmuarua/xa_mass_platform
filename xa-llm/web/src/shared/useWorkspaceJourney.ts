import { provide, ref, shallowRef, watch, type ComputedRef } from "vue";
import { useRouter } from "vue-router";
import type { createChatSession, Destination } from "../chat/session";
import type { ConnectionIntent } from "../consumption/access";
import type { GroupStart } from "../consumption/groups";
import type { KeySeed, provideKeys } from "../consumption/keys";
import { pagePaths, resourceLink, type Tab } from "../pages";
import { journeyKey, listState } from "./journey";

type ChatSession = ReturnType<typeof createChatSession>;
type KeySnapshot = ReturnType<typeof provideKeys>;

export function useWorkspaceJourney(options: {
  userId: string;
  session: ChatSession;
  consumption: KeySnapshot;
  groupsEnabled: ComputedRef<boolean>;
  tab: ComputedRef<Tab>;
  view: ComputedRef<string>;
}) {
  const router = useRouter();
  const { userId, session, consumption, groupsEnabled, tab, view } = options;

  const filters = listState();
  const intent = shallowRef<ConnectionIntent>();
  const guideSelection = shallowRef<string[]>();
  const pending = shallowRef<Destination>();
  const seed = shallowRef<KeySeed>();
  const groupStart = shallowRef<GroupStart>();
  const resumeIssue = ref(false);

  function openGroups(start: GroupStart) {
    if (!groupsEnabled.value) return;
    groupStart.value = start;
    void router
      .push(resourceLink(start.create ? "model-groups" : "consumer-grants"))
      .then((failure) => {
        if (failure) groupStart.value = undefined;
      });
  }

  function joinFor(goal?: ConnectionIntent, create = false) {
    openGroups({ user: userId, goal, returnKey: true, create });
  }

  async function groupsSaved(member?: string, start?: GroupStart) {
    consumption.clear();
    if (!member || member !== userId) return;
    await session.load(true, true);
    if (
      !start?.returnKey ||
      !start.user ||
      start.user !== member ||
      !groupsEnabled.value ||
      tab.value !== "consumer-grants" ||
      view.value !== "providers"
    )
      return;
    intent.value = start.goal;
    seed.value = start.service;
    resumeIssue.value = true;
    const failure = await router.push(pagePaths.keys);
    if (failure) {
      resumeIssue.value = false;
      intent.value = undefined;
      seed.value = undefined;
    }
  }

  function play(target: Destination) {
    const c = session.current.value;
    if (
      !target.keyId &&
      target.model === c.model &&
      !c.keyRevoked &&
      view.value !== "chat"
    ) {
      void router.push(pagePaths.chat);
      return;
    }
    if (c.draft && session.switching(target)) {
      pending.value = target;
      return;
    }
    session.switchTo(target);
    if (view.value !== "chat") void router.push(pagePaths.chat);
  }

  function chooseDraft(copy: boolean) {
    if (!pending.value) return;
    session.switchTo(pending.value, copy);
    pending.value = undefined;
    if (view.value !== "chat") void router.push(pagePaths.chat);
  }

  function issue(value: KeySeed) {
    seed.value = value;
    void router.push("/llm/keys").then((failure) => {
      if (failure) seed.value = undefined;
    });
  }

  function consumeKeySeed() {
    seed.value = undefined;
    resumeIssue.value = false;
  }

  function resetJourney() {
    groupStart.value = undefined;
    resumeIssue.value = false;
    guideSelection.value = undefined;
    consumption.clear();
    intent.value = undefined;
    pending.value = undefined;
    seed.value = undefined;
    const defaults = listState();
    Object.assign(filters.models, defaults.models);
    Object.assign(filters.providers, defaults.providers);
    Object.assign(filters.remote, defaults.remote);
  }

  provide(journeyKey, {
    play,
    filters,
    get joinFor() {
      return groupsEnabled.value ? joinFor : undefined;
    },
    get openGroups() {
      return groupsEnabled.value ? openGroups : undefined;
    },
    createFor(value) {
      intent.value = value;
      void router.push(pagePaths.keys).then((f) => {
        if (f) intent.value = undefined;
      });
    }
  });

  watch(view, (next) => {
    pending.value = undefined;
    if (next !== "keys") {
      resumeIssue.value = false;
      guideSelection.value =
        next === "guide" && intent.value?.destination === "guide"
          ? intent.value.selectedModels
          : undefined;
      intent.value = undefined;
      seed.value = undefined;
    }
  });

  return {
    filters,
    intent,
    guideSelection,
    pending,
    seed,
    groupStart,
    resumeIssue,
    openGroups,
    groupsSaved,
    play,
    chooseDraft,
    issue,
    consumeKeySeed,
    resetJourney
  };
}
