<script setup lang="ts">
import { computed, inject } from "vue";
import { useRouter } from "vue-router";
import { ElDropdown, ElDropdownMenu, ElDropdownItem } from "element-plus";
import "element-plus/es/components/dropdown/style/css";
import { ArrowDown, Check } from "@element-plus/icons-vue";
import { canUseConsole, consoleHome, projectEntrypoints } from "@/access-policy";
import { consoleIdentity } from "@/console-identity";
import { lastPlatformPage, routeAllowed } from "@/router/access";
import { chatSessionKey } from "@/llm/chat/session";

const props = defineProps<{ llm?: boolean }>();
const router = useRouter();
const chat = inject(chatSessionKey, undefined);
const last = inject(lastPlatformPage, undefined);
const user = consoleIdentity.requireCurrent();
const target = computed(() => {
  if (!props.llm)
    return canUseConsole(user, "chat.use") && chat?.availability.value === "enabled"
      ? "/llm"
      : "";
  if (last?.value && routeAllowed(user, router.resolve(last.value))) return last.value;
  const home = consoleHome(user);
  if (home !== "/llm" && home !== "/llm/") return home;
  if (canUseConsole(user, "runtime.view")) return "/runtime/workers";
  const other = projectEntrypoints.find(
    (e) => e.path !== "/llm" && canUseConsole(user, e.permission)
  );
  if (other) return other.path;
  if (canUseConsole(user, "users.manage")) return "/?view=users";
  return canUseConsole(user, "credits.view") ? "/?view=credits" : "";
});
</script>

<template>
  <div class="application-switch">
    <el-dropdown
      v-if="target"
      trigger="click"
      placement="bottom-start"
      @command="router.push(target)"
    >
      <button class="brand-toggle" aria-label="切换应用">
        <img :src="'/logo.svg'" width="32" height="32" alt="" />
        <strong>{{ llm ? "XA LLM" : "XA MASS" }}</strong>
        <ArrowDown />
      </button>
      <template #dropdown>
        <el-dropdown-menu>
          <el-dropdown-item
            v-for="app in ['XA Mass', 'XA LLM']"
            :key="app"
            :disabled="llm ? app === 'XA LLM' : app === 'XA Mass'"
          >
            <span class="app-option"
              >{{ app }}<Check v-if="app === (llm ? 'XA LLM' : 'XA Mass')"
            /></span>
          </el-dropdown-item>
        </el-dropdown-menu>
      </template>
    </el-dropdown>
    <div v-else class="brand-toggle">
      <img :src="'/logo.svg'" width="32" height="32" alt="" /><strong>{{
        llm ? "XA LLM" : "XA MASS"
      }}</strong>
    </div>
  </div>
</template>

<style scoped>
.application-switch {
  color: inherit;
  display: flex;
  align-items: center;
}
.application-switch :deep(.el-dropdown) {
  color: inherit;
  display: flex;
  width: 100%;
}
.application-switch .brand-toggle {
  background: none;
  padding: 0;
  border: 0;
  color: inherit;
  display: flex;
  align-items: center;
  gap: 10px;
  white-space: nowrap;
  width: 100%;
  font-size: 17px;
  letter-spacing: -0.35px;
  flex-direction: row;
}
button.brand-toggle {
  cursor: pointer;
}
.brand-toggle svg {
  width: 14px;
  margin-left: auto;
  opacity: 0.76;
}
.app-option {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 148px;
}
.app-option svg {
  width: 15px;
}
@media (max-width: 760px) {
  .brand-toggle img {
    width: 25px;
    height: 25px;
  }
  .application-switch .brand-toggle {
    font-size: 15px;
    gap: 6px;
  }
}
</style>
