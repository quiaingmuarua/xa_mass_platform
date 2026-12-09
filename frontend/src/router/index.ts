import { createRouter, createWebHistory, type RouteRecordRaw } from "vue-router";
import ConsoleSessionProvider from "@/layouts/ConsoleSessionProvider.vue";
import { installConsoleAccess } from "./access";

const smsPage = () => import("@/sms/SmsPage.vue");
const messagesPage = () => import("@/message-campaigns/MessagePage.vue");
const batchChecksPage = () => import("@/batch-checks/BatchCheckPage.vue");
export const consoleRoutes: RouteRecordRaw[] = [
  {
    path: "/",
    name: "login",
    component: () => import("@/views/ConsoleEntryView.vue"),
    meta: {
      public: true,
      title: "控制台",
      viewPermissions: {
        users: "users.manage",
        credits: "credits.view",
        home: "console.view"
      }
    }
  },
  {
    path: "/",
    component: ConsoleSessionProvider,
    children: [
      {
        path: "storage/tasks",
        name: "storage-tasks",
        component: () => import("@/task-history/TaskHistoryWorkspace.vue"),
        meta: { section: "Storage", title: "任务历史", permission: "runtime.view" }
      },
      {
        path: "runtime",
        meta: { section: "Runtime", permission: "runtime.view" },
        children: [
          {
            path: "projects",
            name: "runtime-projects",
            component: () => import("@/views/ProjectTopologyView.vue"),
            meta: { title: "Projects" }
          },
          {
            path: "workers",
            name: "runtime-workers",
            component: () => import("@/views/WorkerRuntimeView.vue"),
            meta: { title: "Worker Runtime" }
          },
          {
            path: "tasks",
            name: "runtime-tasks",
            component: () => import("@/views/TaskRuntimeView.vue"),
            meta: { title: "Tasks" }
          }
        ]
      },
      {
        path: "reference/error-codes",
        name: "reference-error-codes",
        component: () => import("@/views/ErrorCodeReferenceView.vue"),
        meta: {
          section: "Reference",
          title: "Diagnostic Codes",
          permission: "reference.view"
        }
      },
      {
        path: "chat",
        name: "chat",
        component: () => import("@/chat/ChatPage.vue"),
        meta: { section: "Scenarios", title: "Chat", permission: "chat.use" }
      },
      ...["sms", "sms/metrics"].map((path) => ({
        path,
        component: smsPage,
        meta: { section: "Scenarios", title: "SMS", permission: "sms.use" as const }
      })),
      ...["messages", "messages/tasks/:taskId"].map((path) => ({
        path,
        component: messagesPage,
        meta: {
          section: "Scenarios",
          title: "Messages",
          permission: "messages.use" as const
        }
      })),
      ...["batch-checks", "batch-checks/tasks/:taskId"].map((path) => ({
        path,
        component: batchChecksPage,
        meta: {
          section: "Scenarios",
          title: "批量检查",
          permission: "batch-checks.tasks" as const,
          viewPermissions: { configuration: "batch-checks.configuration" as const }
        }
      }))
    ]
  },
  {
    path: "/api-reference",
    alias: "/scalar",
    name: "api-reference",
    component: () => import("@/views/ApiReferenceView.vue"),
    meta: { title: "API Reference", permission: "reference.view" }
  },
  {
    path: "/:pathMatch(.*)*",
    name: "not-found",
    component: () => import("@/views/NotFoundView.vue")
  }
];
export const router = createRouter({
  history: createWebHistory(),
  routes: consoleRoutes,
  scrollBehavior: (to, from) => {
    if (["/runtime/tasks", "/storage/tasks"].includes(to.path) && to.path === from.path)
      return false;
    // Messages previews remain over the mounted list or creation draft.
    if (
      (to.path === "/messages" || to.path.startsWith("/messages/tasks/")) &&
      (from.path === "/messages" || from.path.startsWith("/messages/tasks/"))
    )
      return false;
    // Task previews are overlays; their routes do not scroll the background.
    if (
      (to.path === "/batch-checks" || to.path.startsWith("/batch-checks/tasks/")) &&
      (from.path === "/batch-checks" || from.path.startsWith("/batch-checks/tasks/"))
    )
      return false;
    return { left: 0, top: 0 };
  }
});
installConsoleAccess(router);
router.afterEach((to) => {
  document.title = `${String(to.meta.title ?? "页面未找到")} · XA Mass`;
});
