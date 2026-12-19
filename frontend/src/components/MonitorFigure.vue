<script setup lang="ts">
import { computed } from 'vue';

// One figure of the monitor's top row: an optional ring (a share of a limit, or a ratio), the number, and what it is.
const props = defineProps<{
  label: string;
  value: string;
  unit: string;
  sub: string;
  /** 0 to 100: how full the ring is; null for a plain number. */
  ring: number | null;
  /** A limit fills up (the colour warns near the top); a ratio is simply good when high. */
  ringKind: 'limit' | 'ratio';
  level: 'ok' | 'warning' | 'critical';
  /** The big version, for the tiles that open a trend. */
  large?: boolean;
}>();

const R = 15;
const C = 2 * Math.PI * R;
const dash = computed(() => `${(C * Math.max(0, Math.min(100, props.ring ?? 0))) / 100} ${C}`);
const tone = computed(() => {
  if (props.ringKind === 'ratio') return 'var(--ok)';
  const r = props.ring ?? 0;
  return r >= 90 ? 'var(--danger)' : r >= 75 ? 'var(--warn)' : 'var(--accent)';
});
</script>

<template>
  <svg v-if="ring !== null" class="ring" :width="large ? 46 : 38" :height="large ? 46 : 38" viewBox="0 0 38 38" aria-hidden="true">
    <circle cx="19" cy="19" r="15" fill="none" stroke="var(--border)" stroke-width="4" />
    <circle cx="19" cy="19" r="15" fill="none" :stroke="tone" stroke-width="4" :stroke-dasharray="dash" transform="rotate(-90 19 19)" />
  </svg>
  <span class="txt" :class="[level, { large }]">
    <span class="v"><b>{{ value }}</b><small v-if="unit"> {{ unit }}</small></span>
    <span class="l">{{ label }}<template v-if="sub"><i class="vsep" />{{ sub }}</template></span>
  </span>
</template>

<style scoped>
.ring { flex: none; }
.txt { display: flex; flex-direction: column; min-width: 0; line-height: 1.25; text-align: left; }
.v { font-variant-numeric: tabular-nums; white-space: nowrap; color: var(--text-3); font-size: 12px; }
.v b { font-size: 18px; font-weight: 600; color: var(--text); }
.l { font-size: 12px; color: var(--text-3); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.large .v b { font-size: 24px; }
.large .l { font-size: 12.5px; }
.warning .v b { color: var(--warn); }
.critical .v b { color: var(--danger); }
</style>
