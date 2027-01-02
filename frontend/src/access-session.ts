import { shallowRef } from "vue";
import { z } from "zod";

export const demoStoragePrefix = "xa-mass.demo.v2.";
export const accessKeyStorageKey =
  __LLM_DEMO__ && import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock"
    ? demoStoragePrefix + "login"
    : "xa-mass.console-access-key";
const provider = z.enum(["github", "google"]);
export type Provider = z.infer<typeof provider>;
const session = z.strictObject({
  userId: z.string(),
  provider,
  instance: z.string().min(32),
  csrf: z.string().min(32),
  expiresAt: z.number()
});
export type BrowserSession = Readonly<z.infer<typeof session>>;
export type Login = string | BrowserSession;
let current: Login | null = null;
export let available: BrowserSession | undefined;
export let externalResult = "";
export const activeProviders = shallowRef<Provider[] | null>([]);
const mode = "xa-mass.browser-login";
const binding = "xa-mass.link-intent";
const destination = "xa-mass.login-return";

export function isAccessKey(value: unknown): value is string {
  return typeof value === "string" && /^xak_[A-Za-z0-9_-]{8,128}$/.test(value);
}
export function loginHeaders(value: Login): Record<string, string> {
  return typeof value === "string"
    ? { Authorization: "Bearer " + value }
    : { "X-XA-Login": value.instance, "X-XA-CSRF": value.csrf };
}
function saved(key: string, value?: string | null) {
  try {
    if (value === null) sessionStorage.removeItem(key);
    else if (value !== undefined) sessionStorage.setItem(key, value);
    return sessionStorage.getItem(key);
  } catch {
    return null;
  }
}

// Tab-private application data belongs to one verified login. Keep the nonce
// independent of platform secrets, including during Console ↔ workspace navigation.
const owner = accessKeyStorageKey + ".instance";
export const playgroundStorage = accessKeyStorageKey + ".playground.v1";
function clearPrivateSession() {
  saved(owner, null);
  saved(playgroundStorage, null);
}
export function loginInstance() {
  return saved(owner);
}
export function setSessionAccessKey(value: Login | null, reference?: string | null) {
  const previous = typeof value === "string" ? saved(accessKeyStorageKey) : saved(mode);
  const next = typeof value === "string" ? (reference ?? value) : value?.instance;
  if (!value || previous !== next || !saved(owner)) {
    clearPrivateSession();
    if (value) saved(owner, crypto.randomUUID());
  }
  current = value;
  if (!value) {
    saved(binding, null);
    saved(mode, "out");
  } else if (typeof value !== "string") saved(mode, value.instance);
}
export function sessionAuthHeaders() {
  return current ? loginHeaders(current) : {};
}
export function currentLogin() {
  return current;
}
export function bindingHeaders(): Record<string, string> {
  const intent = saved(binding);
  return intent ? { "X-XA-Binding": intent } : {};
}
export function finishLink() {
  saved(binding, null);
  externalResult = "";
}

async function checkBrowser() {
  const response = await fetch("/api/v1/auth/session", {
    cache: "no-store",
    signal: AbortSignal.timeout(5000)
  });
  if (!response.ok) throw new Error("登录状态暂不可用");
  const data = await response.text();
  return data ? Object.freeze(session.parse(JSON.parse(data))) : undefined;
}
let channel: BroadcastChannel | undefined;
function changed() {
  if (!current || typeof current === "string") return;
  clearPrivateSession();
  saved(mode, "out");
  saved(binding, null);
  location.replace(location.pathname.startsWith("/llm/") ? "/llm/login" : "/");
}
async function checkActive() {
  const captured = current;
  if (!captured || typeof captured === "string") return;
  try {
    const observed = await checkBrowser();
    if (current === captured && observed?.instance !== captured.instance) changed();
  } catch {
    /* Transient network failures cannot authorize a request. */
  }
}

// Consume the callback before either router captures the initial URL for history and reloads.
if (
  typeof window !== "undefined" &&
  import.meta.env.VITE_RUNTIME_DATA_SOURCE !== "mock"
) {
  const url = new URL(location.href);
  externalResult = url.searchParams.get("external") ?? "";
  if (externalResult) {
    url.searchParams.delete("external");
    const returning = saved(destination);
    saved(destination, null);
    const local = returning ? new URL(returning, location.origin) : url;
    history.replaceState(
      history.state,
      "",
      local.origin === location.origin ? local : url
    );
  }
}
// A failed read leaves provider availability unknown. An empty array means explicitly disabled.
export async function refreshProviders() {
  try {
    const response = await fetch("/api/v1/auth/providers", {
      cache: "no-store",
      signal: AbortSignal.timeout(3000)
    });
    activeProviders.value = response.ok
      ? z.array(provider).parse(await response.json())
      : null;
  } catch {
    activeProviders.value = null;
  }
}
// Only the tab that started invited enrollment carries the link across the provider redirect.
const inviteReturn = "xa-mass.invite-return";
export function takeInvitation() {
  const fragment = location.hash.slice(1);
  if (fragment) history.replaceState(history.state, "", location.pathname);
  const savedToken = saved(inviteReturn);
  saved(inviteReturn, null);
  return fragment || (externalResult ? savedToken : null);
}
export async function invitedSession(user: string) {
  const login = await checkBrowser();
  if (!login || login.userId !== user) throw new Error("请重新登录");
  available = login;
  clearPrivateSession();
  saved(accessKeyStorageKey, null);
  saved(mode, login.instance);
  finishLink();
  channel?.postMessage("change");
  return login;
}

export async function prepareBrowser() {
  if (import.meta.env.VITE_RUNTIME_DATA_SOURCE === "mock") return;
  await refreshProviders();
  if (!activeProviders.value?.length) return;
  try {
    if ("BroadcastChannel" in window) {
      channel = new BroadcastChannel("xa-mass-login");
      channel.onmessage = () => void checkActive();
    }
    window.addEventListener("focus", () => void checkActive());
    window.addEventListener("pageshow", () => void checkActive());
    available = await checkBrowser();
    if (
      externalResult === "signed" &&
      available &&
      (saved(binding) === "login" ||
        (location.pathname === "/llm/invite" && saved(inviteReturn)))
    ) {
      clearPrivateSession();
      saved(accessKeyStorageKey, null);
      saved(mode, available.instance);
      if (location.pathname === "/llm/invite") saved(binding, null);
      else finishLink();
      channel?.postMessage("change");
    }
  } catch {
    /* Explicit platform-key login stays available. */
  }
}
export function restoreBrowser() {
  const selected = saved(mode);
  return available && (!selected || selected === available.instance)
    ? available
    : undefined;
}
export function continueBrowser() {
  if (available) {
    clearPrivateSession();
    saved(accessKeyStorageKey, null);
    saved(mode, available.instance);
    location.reload();
  }
}
export async function startExternal(
  name: Provider,
  bind: boolean,
  invitation?: string
) {
  if (bind && !current) throw new Error();
  if (invitation && saved(inviteReturn, invitation) !== invitation) throw new Error();
  const intent = bind || invitation ? crypto.randomUUID() : "login";
  if (saved(binding, intent) !== intent) throw new Error();
  saved(destination, location.href);
  const response = await fetch("/api/v1/auth/" + name + "/start", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      ...(bind
        ? { ...sessionAuthHeaders(), ...bindingHeaders() }
        : invitation
          ? bindingHeaders()
          : {})
    },
    body: JSON.stringify({
      purpose: bind ? "bind" : invitation ? "invite" : "login",
      invitation,
      workspace: location.pathname.startsWith("/llm/") ? "llm" : "console"
    })
  });
  if (!response.ok || saved(binding) !== intent) throw new Error();
  const target = new URL(z.string().parse((await response.json()).url));
  if (
    target.origin !==
    (name === "google" ? "https://accounts.google.com" : "https://github.com")
  )
    throw new Error();
  location.assign(target);
}

export async function logoutBrowser(all = false) {
  if (!current) {
    if (all) throw new Error("请重新登录后再执行全部退出");
    return true;
  }
  if (!all && typeof current === "string") return true;
  const captured = current;
  const response = await fetch("/api/v1/auth/logout" + (all ? "-all" : ""), {
    method: "POST",
    headers: sessionAuthHeaders(),
    redirect: "error",
    signal: AbortSignal.timeout(10000)
  });
  // Only a confirmed revocation affects other tabs. A stale local session can still be discarded.
  if (response.status === 204) channel?.postMessage("change");
  else if (all || response.status !== 401) throw new Error("未能确认退出，请重试");
  if (current !== captured || typeof captured === "string") return false;
  available = undefined;
  return true;
}
