<script setup lang="ts">
import { mdiAlertCircleOutline, mdiCheckCircleOutline, mdiClose, mdiInformationOutline } from '@mdi/js';
import { dismissToast, toasts } from '../ui';
import Icon from './Icon.vue';

const icons = { info: mdiInformationOutline, ok: mdiCheckCircleOutline, error: mdiAlertCircleOutline };
const colors = { info: 'var(--accent)', ok: 'var(--ok)', error: 'var(--danger)' };
</script>

<template>
  <div class="toasts">
    <div v-for="t in toasts" :key="t.id" class="toast" :class="t.kind">
      <Icon :path="icons[t.kind]" :size="18" :style="{ color: colors[t.kind], marginTop: '1px' }" />
      <div style="flex: 1; min-width: 0">
        <div class="t">{{ t.title }}</div>
        <div v-if="t.text" class="d">{{ t.text }}</div>
        <div v-if="t.progress !== undefined" class="prog"><i :style="t.progress === null ? undefined : { width: Math.round(t.progress * 100) + '%' }" :class="{ idle: t.progress === null }" /></div>
        <div v-if="t.actions" class="acts"><button v-for="a in t.actions" :key="a.label" class="btn sm" :class="{ primary: a.primary }" @click="a.run()">{{ a.label }}</button></div>
      </div>
      <button class="ib sm" aria-label="Dismiss" @click="dismissToast(t.id)"><Icon :path="mdiClose" /></button>
    </div>
  </div>
</template>

<style scoped>
.prog { height: 4px; margin-top: 8px; border-radius: 2px; background: var(--border); overflow: hidden; }
.prog i { display: block; height: 100%; background: var(--accent); transition: width 0.2s; }
.prog i.idle { width: 40%; animation: slide 1.1s ease-in-out infinite alternate; }
@keyframes slide { from { margin-left: 0; } to { margin-left: 60%; } }
.acts { display: flex; gap: 8px; margin-top: 10px; }
</style>
