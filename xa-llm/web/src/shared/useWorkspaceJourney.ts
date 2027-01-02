import { provide, ref, shallowRef, watch, type ComputedRef } from "vue";
import { useRouter } from "vue-router";
import type { createChatSession, Destination } from "../chat/session";
import type { ConnectionIntent } from "../consumption/access";
import type { GroupStart } from "../consumption/groups";
import type { provideKeys } from "../consumption/keys";
import { pagePaths, resourceLink, type Tab } from "../pages";
import { journeyKey, listState, type TraceFilter } from "./journey";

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
  const groupStart = shallowRef<GroupStart>();
  const resumeIssue = ref(false);
  const enrollmentGroup = ref<string>();
  // Only an explicit click in this login carries the admin's global query.
  // A bookmark, reload or shared link always starts with personal history.
  let accountTrace: TraceFilter | undefined;
  let videoTrace: { host: string; instance: string } | undefined;
  function traceFor(filter: TraceFilter) {
    accountTrace = filter;
    void router
      .push({ path: pagePaths.scheduling, query: { tab: "traces" } })
      .then((failure) => {
        if (failure) accountTrace = undefined;
      });
  }
  function enrollFor(id: string) {
    enrollmentGroup.value = id;
    void router.push(pagePaths.members).then((f) => {
      if (f) enrollmentGroup.value = undefined;
    });
  }

  function openGroups(start: GroupStart) {
    if (!groupsEnabled.value) return;
    groupStart.value = start;
    void router
      .push(
        resourceLink(start.create || start.extend ? "model-groups" : "consumer-grants")
      )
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
    resumeIssue.value = true;
    const failure = await router.push(pagePaths.keys);
    if (failure) {
      resumeIssue.value = false;
      intent.value = undefined;
    }
  }

  function play(target: Destination) {
    session.videoMode.value = !!target.video && !!consumption.fixed;
    if (session.videoMode.value) {
      // An unknown submission must be reconciled by its original request ID.
      if (session.video.pending) {
        void router.push(pagePaths.chat);
        return;
      }
      const resume =
        target.videoTask &&
        target.videoTask === session.video.task &&
        target.keyId === session.video.keyId &&
        target.model === session.video.model;
      if (
        !resume &&
        (target.videoTask ||
          session.video.model !== target.model ||
          session.video.group !== target.group ||
          session.video.keyId !== (target.keyId ?? ""))
      ) {
        Object.assign(session.video, {
          model: target.model,
          keyId: target.keyId ?? "",
          group:
            target.group ??
            consumption.keys.value.find((k) => k.keyId === target.keyId)?.groupIdentity,
          task: "",
          prompt: ""
        });
      }
      if (target.videoTask) session.video.task = target.videoTask;
      void router.push(pagePaths.chat);
      return;
    }
    const c = session.current.value;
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

  function consumeIssue() {
    resumeIssue.value = false;
  }

  provide(journeyKey, {
    play,
    filters,
    traceFor,
    videoFor(host, instance) {
      videoTrace = { host, instance };
      void router.push({ path: "/llm/usage", query: { kind: "video" } }).then((f) => {
        if (f) videoTrace = undefined;
      });
    },
    takeVideo() {
      const v = videoTrace;
      videoTrace = undefined;
      return v;
    },
    takeTrace() {
      const account = accountTrace;
      accountTrace = undefined;
      return account;
    },
    get joinFor() {
      return groupsEnabled.value ? joinFor : undefined;
    },
    get enrollFor() {
      return session.catalog.value?.canCreateMembers ? enrollFor : undefined;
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
    if (next !== "members") enrollmentGroup.value = undefined;
    if (next !== "keys") {
      resumeIssue.value = false;
      guideSelection.value =
        next === "guide" && intent.value?.destination === "guide"
          ? intent.value.selectedModels
          : undefined;
      intent.value = undefined;
    }
  });

  return {
    filters,
    intent,
    guideSelection,
    pending,
    groupStart,
    enrollmentGroup,
    resumeIssue,
    openGroups,
    groupsSaved,
    play,
    chooseDraft,
    consumeIssue
  };
}
