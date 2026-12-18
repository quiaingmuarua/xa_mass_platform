import type { InjectionKey } from "vue";
import type { Demo } from "./data";
export const demoKey: InjectionKey<Demo> = Symbol("workspace-preview");
