<script setup lang="ts">
import { mdiDatabase, mdiMagnify } from '@mdi/js';
import { computed, onMounted, reactive, ref, watch } from 'vue';
import type { AgentAccess, AgentStatus } from '../api';
import { app, countAgents, dialogs, infoOf, setAgentAccess } from '../store';
import { engineBadge } from '../ui';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';
import Seg from './Seg.vue';

// What AI agents can do with each saved connection: one row per connection, one column per level.

type Connection = AgentStatus['connections'][number];
type Filter = 'all' | 'with' | 'without';

const LEVELS: { value: AgentAccess; label: string }[] = [
  { value: 'off', label: 'Off' },
  { value: 'read', label: 'Read only' },
  { value: 'ask', label: 'Ask first' },
];

const connections = computed(() => app.agents?.connections ?? []);
const shared = computed(() => connections.value.filter((c) => c.access !== 'off').length);

// the order is set when the dialog opens (shared first, then by name): a row never moves from under the mouse
const order = [...connections.value].sort((a, b) => Number(a.access === 'off') - Number(b.access === 'off') || a.name.localeCompare(b.name)).map((c) => c.id);
const place = (c: Connection): number => (order.includes(c.id) ? order.indexOf(c.id) : order.length);

/** A server's host and database, or a file's path: the address without its JDBC prefix. */
const address = (c: Connection): string => (infoOf(c.id)?.target ?? '').replace(/^jdbc:[a-z0-9]+:(\/\/|file:)?/i, '');

const search = ref('');
const filter = ref<Filter>('all');
/** Rows changed under the current filter: they stay until another is picked, instead of vanishing when switched. */
const kept = reactive(new Set<string>());
const list = ref<HTMLElement | null>(null);
watch(filter, () => kept.clear());
watch([filter, search], () => list.value?.scrollTo({ top: 0 }));

const rows = computed(() => {
  const q = search.value.trim().toLowerCase();
  return connections.value
    .filter((c) => filter.value === 'all' || kept.has(c.id) || (filter.value === 'with') === (c.access !== 'off'))
    .filter((c) => !q || c.name.toLowerCase().includes(q) || address(c).toLowerCase().includes(q))
    .sort((a, b) => place(a) - place(b));
});

const filters = computed(() => [
  { value: 'all' as const, label: 'All', count: connections.value.length },
  { value: 'with' as const, label: 'With AI access', count: shared.value },
  { value: 'without' as const, label: 'Without', count: connections.value.length - shared.value },
]);

function set(c: Connection, access: AgentAccess): void {
  if (c.access === access) return;
  kept.add(c.id);
  void setAgentAccess(c.id, access);
}

onMounted(() => void countAgents());
</script>

<template>
  <AppDialog title="Agent access" :width="1020" flush @close="dialogs.agentAccess = false">
    <template #head><span class="hint">{{ shared }} of {{ connections.length }} shared with AI agents</span></template>

    <div class="access">
      <div class="find">
        <label class="search"><Icon :path="mdiMagnify" /><input v-model="search" autofocus placeholder="Search connections by name or host" spellcheck="false" /></label>
        <Seg v-model="filter" :options="filters" />
      </div>
      <div ref="list" class="list">
        <div class="row header">
          <span>Connection</span>
          <span>Host</span>
          <span v-for="l in LEVELS" :key="l.value" class="level">{{ l.label }}</span>
        </div>
        <div v-for="c in rows" :key="c.id" class="row" :class="{ shared: c.access !== 'off' }" role="radiogroup" :aria-label="c.name">
          <span class="connection">
            <Icon :path="mdiDatabase" class="ic" />
            <span class="name">{{ c.name }}</span>
            <span class="badge">{{ engineBadge(c.type) }}</span>
            <span v-if="c.available && !c.runsSql" class="hint" title="This database cannot be held to read-only: agents see its structure and run nothing">structure only</span>
          </span>
          <span class="address" :title="address(c)">{{ address(c) }}</span>
          <template v-if="c.available">
            <button v-for="l in LEVELS" :key="l.value" class="level" role="radio" :aria-checked="c.access === l.value" :aria-label="l.label"
              :disabled="l.value === 'ask' && !c.runsSql" @click="set(c, l.value)"><span class="radio" :class="{ on: c.access === l.value }" /></button>
          </template>
          <span v-else class="unavailable">Not available to agents yet</span>
        </div>
        <div v-if="rows.length === 0" class="none">{{ search.trim() || connections.length ? 'No connection matches.' : 'You have no saved connections.' }}</div>
      </div>
    </div>

    <template #footer>
      <span class="hint explain">Read only stops statements that change data. Ask first also lets an agent propose a change, which runs only when you allow it. For production, connect with an account that can only read.</span>
    </template>
  </AppDialog>
</template>

<style scoped>
/* a fixed height: searching and filtering must not resize the dialog */
.access { height: min(600px, calc(100vh - 190px)); display: flex; flex-direction: column; min-height: 0; }
.find { display: flex; align-items: center; gap: 10px; padding: 10px 16px; border-bottom: 1px solid var(--border); }
.find .seg { flex: none; }
.find .seg :deep(button) { height: 28px; }
.search { flex: 1; min-width: 0; display: flex; align-items: center; gap: 8px; height: 30px; padding: 0 8px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg); color: var(--text-3); }
.search:focus-within { border-color: var(--accent); }
.search input { flex: 1; min-width: 0; border: 0; outline: 0; background: none; color: var(--text); font-size: 12.5px; }
.list { flex: 1; min-height: 0; overflow: auto; background: var(--bg); }
.row { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) repeat(3, 104px); align-items: stretch; min-height: 40px; padding: 0 16px; border-bottom: 1px solid var(--border); }
.row > * { display: flex; align-items: center; min-width: 0; }
.row:not(.header):hover { background: var(--bg-hover); }
.header { position: sticky; top: 0; z-index: 1; min-height: 32px; background: var(--bg-raised); font-size: 11.5px; color: var(--text-3); }
.level { justify-content: center; }
.connection { gap: 8px; }
/* as in the sidebar: what is active is told by type */
.ic { flex: none; color: var(--text-3); }
.name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--text-2); padding-right: 2px; }
.shared .ic { color: var(--text); }
.shared .name { font-weight: 600; color: var(--text); }
.connection .badge, .connection .hint { flex: none; white-space: nowrap; }
.row:not(.shared) .badge { background: var(--bg-hover); color: var(--text-3); }
.address { display: block; align-self: center; padding-right: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font: 11.5px var(--mono); color: var(--text-3); }
.radio { width: 16px; height: 16px; border: 1.5px solid var(--border-strong); border-radius: 50%; }
button.level:hover:not(:disabled) .radio { border-color: var(--text-2); }
button.level .radio.on { border: 5px solid var(--accent); }
button.level:disabled { cursor: default; opacity: 0.3; }
.unavailable { grid-column: span 3; justify-content: center; font-size: 12px; color: var(--text-3); }
.none { padding: 40px; text-align: center; color: var(--text-3); }
.explain { margin-right: auto; }
</style>
