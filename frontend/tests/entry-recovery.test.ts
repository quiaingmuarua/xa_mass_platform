import { runInNewContext } from "node:vm";
import { afterEach, expect, it, vi } from "vitest";
import recovery from "../entry-recovery.js?raw";

function start() {
  const root = document.createElement("div");
  root.id = "app";
  root.textContent = "正在加载";
  document.body.append(root);
  const reload = vi.fn();
  const controller = new AbortController();
  vi.useFakeTimers();
  runInNewContext(recovery, {
    document,
    HTMLScriptElement,
    window: {
      setTimeout,
      location: { reload },
      addEventListener(type: string, listener: EventListener, capture = false) {
        window.addEventListener(type, listener, { capture, signal: controller.signal });
      }
    }
  });
  return { root, reload, controller };
}

afterEach(() => {
  vi.useRealTimers();
  document.body.replaceChildren();
});

it("offers a single manual retry if the entry module never loads", () => {
  const { root, reload, controller } = start();
  const script = document.createElement("script");
  script.type = "module";
  document.body.append(script);
  script.dispatchEvent(new Event("error"));
  expect(root.textContent).toContain("资源加载失败");
  vi.advanceTimersByTime(15000);
  expect(root.querySelectorAll("button")).toHaveLength(1);
  expect(reload).not.toHaveBeenCalled();
  root.querySelector("button")!.click();
  expect(reload).toHaveBeenCalledOnce();
  controller.abort();
});

it("allows a slow app to mount after the wait notice", () => {
  const { root, reload, controller } = start();
  vi.advanceTimersByTime(15000);
  expect(root.textContent).toContain("继续等待");
  root.textContent = "ready";
  root.setAttribute("data-v-app", "");
  expect(document.querySelector("button")).toBeNull();
  expect(reload).not.toHaveBeenCalled();
  controller.abort();
});

it("keeps mounted work intact when a late route chunk fails", () => {
  const { root, reload, controller } = start();
  root.setAttribute("data-v-app", "");
  root.textContent = "draft";
  vi.advanceTimersByTime(15000);
  expect(document.querySelector("button")).toBeNull();
  window.dispatchEvent(new Event("vite:preloadError"));
  expect(root.textContent).toBe("draft");
  expect(document.querySelector("button")?.textContent).toBe("重新加载");
  expect(reload).not.toHaveBeenCalled();
  controller.abort();
});
