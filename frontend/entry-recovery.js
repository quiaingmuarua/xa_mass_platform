/* global document, window, HTMLScriptElement */
// Inlined in both HTML entries. Keep this independent of the application bundle.
(() => {
  let notice;
  function show(message) {
    if (!document.body) {
      document.addEventListener("DOMContentLoaded", () => show(message), {
        once: true
      });
      return;
    }
    if (notice?.isConnected) return;
    const root = document.getElementById("app");
    const mounted = root?.hasAttribute("data-v-app");
    notice = document.createElement("div");
    notice.setAttribute("role", "alert");
    notice.style.cssText =
      "padding:16px;background:Canvas;color:CanvasText;font:14px/1.6 system-ui;text-align:center";
    notice.textContent = message;
    const retry = document.createElement("button");
    retry.type = "button";
    retry.textContent = "重新加载";
    retry.style.cssText = "margin-left:12px;padding:6px 12px;cursor:pointer";
    retry.addEventListener("click", () => window.location.reload());
    notice.append(retry);
    if (root && !mounted) root.replaceChildren(notice);
    else {
      notice.style.cssText += ";position:fixed;inset:0 0 auto;z-index:2147483647";
      document.body.append(notice);
    }
  }
  const failed = () => show("页面资源加载失败，请检查网络后重新加载。");
  window.addEventListener(
    "error",
    (event) => {
      if (event.target instanceof HTMLScriptElement && event.target.type === "module")
        failed();
    },
    true
  );
  window.addEventListener("vite:preloadError", failed);
  window.setTimeout(() => {
    if (!document.getElementById("app")?.hasAttribute("data-v-app"))
      show("页面加载时间较长，可以继续等待或重新加载。");
  }, 15000);
})();
