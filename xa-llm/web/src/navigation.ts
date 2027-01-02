import type { Component } from "vue";
import type { RouteLocationNormalizedLoaded, RouteLocationRaw } from "vue-router";
import {
  Box,
  ChatLineRound,
  Collection,
  Connection,
  DataAnalysis,
  DataLine,
  Document,
  FolderOpened,
  Histogram,
  Key,
  OfficeBuilding,
  Reading,
  SetUp,
  Share,
  User
} from "@element-plus/icons-vue";
import {
  customerTab,
  customerTabs,
  executionSection,
  pagePaths,
  resourceLink,
  resourceTabs,
  type Page,
  type Tab
} from "./pages";

export type WorkspaceLink = {
  page: Exclude<Page, "login">;
  group: string;
  title: string;
  icon: Component;
  to: RouteLocationRaw;
  current: boolean;
};

interface Access {
  agent: boolean;
  observe: boolean;
  runtimeView: boolean;
  configure: boolean;
  consumption: boolean;
  groups: boolean;
  fixed?: boolean;
  membersTab?: boolean;
  enroll: boolean;
  customers: boolean;
}

// The same set determines where a direct link lands and which link is selected.
// Access to the operations themselves is checked independently by the API.
export function workspaceNavigation(
  route: RouteLocationNormalizedLoaded,
  tab: Tab,
  access: Access
) {
  const links: WorkspaceLink[] = [];
  let group = "工作台";
  function add(
    page: Exclude<Page, "login">,
    title: string,
    icon: Component,
    to: RouteLocationRaw = pagePaths[page],
    matches = true
  ) {
    links.push({
      page,
      group,
      title,
      icon,
      to,
      current: route.name === page && matches
    });
  }
  if (access.agent) {
    group = "客户消费";
    const { period, from, to } = route.query;
    for (const key of ["overview", "list", "history"] as const) {
      add(
        "customers",
        customerTabs[key],
        key === "overview" ? DataAnalysis : key === "list" ? User : Document,
        { path: pagePaths.customers, query: { tab: key, period, from, to } },
        customerTab(route.query.tab) === key
      );
    }
    return links;
  }
  add("models", "模型广场", Box);
  add("chat", "Playground", ChatLineRound);
  if (access.fixed && access.consumption) {
    group = "开发者";
    add("keys", "API Key", Key);
    add("guide", "客户端接入", Reading);
    group = "消费";
    const history =
      Object.keys(route.query).length > 0 && route.query.view !== "overview";
    add("usage", "消费总览", Histogram, pagePaths.usage, !history);
    add(
      "usage",
      "调用明细",
      Document,
      { path: pagePaths.usage, query: { view: "history" } },
      history
    );
  } else {
    if (access.consumption) add("keys", "个人 API Key", Key);
    add("usage", "使用情况", Histogram);
    add("guide", "接入指南", Reading);
  }
  group = "服务管理";
  if (access.configure)
    add(
      "providers",
      "模型服务",
      Connection,
      resourceLink("services"),
      executionSection(tab) === "instances"
    );
  if (access.groups) {
    const members = access.enroll && route.name === "members";
    if (access.fixed) {
      add(
        "providers",
        "消费组",
        FolderOpened,
        resourceLink("model-groups"),
        !access.membersTab && tab === "model-groups"
      );
      add(
        members ? "members" : "providers",
        "成员授权",
        User,
        resourceLink("consumer-grants"),
        members || !!access.membersTab
      );
    } else
      add(
        members ? "members" : "providers",
        "用户与授权",
        FolderOpened,
        resourceLink("model-groups"),
        members || tab === "model-groups"
      );
  } else if (access.enroll) add("members", "成员管理", User);

  if (access.customers) {
    group = "运营管理";
    add("agents", "代理商管理", OfficeBuilding);
    add("customers", "客户消费", Histogram);
  }
  if (access.observe) {
    group = "高级管理";
    if (access.configure) {
      add(
        "providers",
        resourceTabs["actual-models"],
        Collection,
        resourceLink("actual-models"),
        tab === "actual-models"
      );
      add(
        "providers",
        resourceTabs["api-providers"],
        Connection,
        resourceLink("api-providers"),
        tab === "api-providers"
      );
    }
    add(
      "providers",
      "资源总览",
      DataAnalysis,
      resourceLink("overview"),
      executionSection(tab) === "overview"
    );
    if (!access.configure)
      add(
        "providers",
        "部署与 Host",
        Connection,
        resourceLink("hosts"),
        executionSection(tab) === "instances"
      );
    const traces = route.query.tab === "traces";
    add(
      "scheduling",
      "调用追踪",
      Share,
      { path: pagePaths.scheduling, query: { tab: "traces" } },
      traces
    );
    if (access.runtimeView)
      add("scheduling", "调度观测", DataLine, pagePaths.scheduling, !traces);
    add("configuration", "配置观测", SetUp);
  }
  return links;
}
