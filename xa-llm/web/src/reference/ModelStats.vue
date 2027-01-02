<script setup lang="ts">
import { trim } from "../shared/pricing";
import type { ModelProfile } from "./profile";

const props = defineProps<{
  profile: ModelProfile;
  library?: boolean;
  personalPrice?: string;
}>();
function format(rate: string) {
  const currency = props.profile.currency;
  return (currency === "USD" ? "$" : currency + " ") + trim(rate);
}
</script>
<template>
  <dl class="model-stats" :class="{ quoted: !!personalPrice }">
    <div v-for="[name, value] in profile.specs" :key="name">
      <dt>{{ name }}</dt>
      <dd :class="{ missing: !value }">{{ value || "—" }}</dd>
    </div>
    <div v-if="personalPrice" class="official">
      <dt>
        我的价格
        <span v-if="!profile.video && personalPrice !== '免费'"
          >· 积分 / 百万 Token</span
        >
      </dt>
      <dd class="personal" :class="{ free: personalPrice === '免费' }">
        {{ personalPrice }}
      </dd>
    </div>
    <div v-else class="official">
      <dt>官方参考价 <span v-if="!profile.video">/ 百万 Token</span></dt>
      <dd v-if="profile.rates">
        <span class="rate"><span>入</span>{{ format(profile.rates.input) }}</span>
        <span class="rate"><span>出</span>{{ format(profile.rates.output) }}</span>
      </dd>
      <dd v-else class="missing">
        {{ profile.status === "ambiguous" ? "待核对" : "—" }}
      </dd>
      <small v-if="library && profile.status === 'official'">官方请求名匹配</small>
    </div>
  </dl>
</template>
<style scoped>
dd.personal {
  font-size: 13px;
  white-space: normal;
  overflow-wrap: anywhere;
  color: var(--rv-primary);
  font-variant-numeric: tabular-nums;
}
dd.free {
  color: var(--rv-success, var(--rv-primary));
}
.model-stats {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) minmax(0, 1.85fr);
  gap: 6px;
  font-variant-numeric: tabular-nums;
  min-width: 0;
  overflow-wrap: anywhere;
}
@container (max-width:490px) {
  .model-stats.quoted {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    row-gap: 12px;
  }
  .model-stats.quoted .official {
    grid-column: 1/-1;
  }
  .model-stats.quoted .official dd {
    margin: 4px 0 0;
  }
}
.model-stats dt,
.model-stats small {
  font-size: 12px;
  color: var(--rv-text-secondary);
}
.model-stats dd {
  margin: 5px 0 0;
  font-size: 14px;
  line-height: 1.4;
  font-weight: 600;
  letter-spacing: -0.02em;
}
.rate {
  display: inline-flex;
  gap: 4px;
  align-items: baseline;
  white-space: nowrap;
}
.rate + .rate {
  margin-inline-start: 10px;
}
.rate span,
.missing {
  color: var(--rv-text-secondary);
  font-weight: 400;
  font-size: 12px;
}
.model-stats dd.missing {
  font-weight: 400;
}
.official small {
  display: block;
  font-size: 11px;
}
</style>
