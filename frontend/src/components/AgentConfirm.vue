<script setup lang="ts">
import { mdiRobotOutline } from '@mdi/js';
import { computed, ref, watch } from 'vue';
import { agentState } from '../agents';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';

// The question before a statement of an agent runs. Nothing is focused and Enter does nothing: the window may appear while the
// user is typing somewhere else. "Run it" wakes a moment later, so a click already on its way cannot land on it.
const question = computed(() => agentState.question);
const ready = ref(false);
let timer: number | undefined;

watch(() => question.value?.id, () => {
  ready.value = false;
  window.clearTimeout(timer);
  if (question.value) timer = window.setTimeout(() => (ready.value = true), 1200);
}, { immediate: true });

const lines = computed(() => question.value?.sql.split('\n').length ?? 0);
</script>

<template>
  <AppDialog v-if="question" :key="question.id" :title="`${question.client} wants to run a statement`" :width="600" keep-on-outside @close="question.answer('reject')">
    <template #icon><Icon :path="mdiRobotOutline" class="robot" /></template>
    <div class="facts">
      <div>
        <div class="hint">Connection</div>
        <div>{{ question.connection }}<template v-if="question.schema">, schema {{ question.schema }}</template></div>
      </div>
      <div>
        <div class="hint">What it does</div>
        <div :class="{ drastic: question.drastic }">{{ question.summary }}</div>
      </div>
    </div>
    <pre class="selectable">{{ question.sql }}</pre>
    <div class="hint"><template v-if="lines > 14">{{ lines }} lines: scroll to read all of it. </template>The agent cannot press these buttons. If you close this window, nothing runs.</div>
    <template #footer>
      <button class="btn ghost aside" @click="question.answer('tab')">Open in a tab instead</button>
      <button class="btn" @click="question.answer('reject')">Reject</button>
      <button class="btn danger solid" :disabled="!ready" @click="question.answer('run')">Run it</button>
    </template>
  </AppDialog>
</template>

<style scoped>
.robot { color: var(--warn); }
.facts { display: flex; flex-wrap: wrap; gap: 14px 40px; }
.facts .hint { margin-bottom: 4px; }
.drastic { color: var(--danger); font-weight: 600; }
pre { margin: 0; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg); font: 13px/1.6 var(--mono); max-height: 320px; overflow: auto; white-space: pre-wrap; word-break: break-word; user-select: text; flex: none; }
.aside { margin-right: auto; }
</style>
