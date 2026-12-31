<script setup lang="ts">
import { mdiChevronDown, mdiChevronRight } from '@mdi/js';
import { computed, ref } from 'vue';
import type { AgentActivityEntry } from '../api';
import { app, dialogs, newTab } from '../store';
import { fail, toast } from '../ui';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';
import Pick from './Pick.vue';

// What agents did since QueryExe started, one call a row.
const props = defineProps<{ activity: AgentActivityEntry[] }>();
const emit = defineEmits<{ close: []; clear: [] }>();

const ALL_CONNECTIONS = 'All connections';
const ALL_AGENTS = 'All agents';
const EVERYTHING = 'Everything';
const PROBLEMS = 'Only problems';

const connection = ref(ALL_CONNECTIONS);
const agent = ref(ALL_AGENTS);
const show = ref(EVERYTHING);
/** Entries have no id of their own: the time and the place in the list, counted from the oldest, stay the same as new ones arrive. */
const opened = ref('');

const distinct = (values: (string | undefined)[]): string[] => [...new Set(values.filter((v): v is string => !!v))].sort();
const connections = computed(() => [ALL_CONNECTIONS, ...distinct(props.activity.map((a) => a.connection))]);
const agents = computed(() => [ALL_AGENTS, ...distinct(props.activity.map((a) => a.client))]);

const rows = computed(() => props.activity
  .map((a, i) => ({ ...a, key: `${a.time}:${props.activity.length - i}` }))
  .filter((a) => (connection.value === ALL_CONNECTIONS || a.connection === connection.value)
    && (agent.value === ALL_AGENTS || a.client === agent.value)
    && (show.value === EVERYTHING || a.outcome !== 'ok')));

const ACTIONS: Record<string, string> = {
  list_connections: 'Looked at the connections', list_schemas: 'Listed the schemas', list_tables: 'Listed the tables',
  describe_table: "Read a table's columns", run_query: 'Ran a query', explain: 'Asked for a query plan',
  open_in_editor: 'Opened a query in a tab', list_tabs: 'Looked at your tabs', read_tab: 'Read a tab', edit_tab: 'Edited a tab',
  show_tab: 'Showed a tab', run_tab: 'Ran a tab', read_result: 'Read a result', edit_result: 'Changed values in a result',
  run_statement: 'Asked to run a statement',
};

const count = (n: number, what: string): string => `${n.toLocaleString()} ${what}${n === 1 ? '' : 's'}`;

function result(a: AgentActivityEntry): string {
  if (a.outcome === 'ok') {
    if (a.changed !== undefined) return count(a.changed, 'row') + ' changed';
    return a.rows === undefined ? 'Done' : count(a.rows, 'row');
  }
  if (a.outcome === 'cancelled') return 'Cancelled';
  if (a.outcome === 'timed_out') return 'Took too long';
  return a.error ?? 'Failed';
}

const time = (millis: number): string => new Date(millis).toLocaleTimeString();

function openInTab(a: AgentActivityEntry): void {
  const info = app.connections.find((c) => c.name === a.connection);
  if (!info || !a.sql) return;
  newTab(info.id, a.sql, `From ${a.client}`);
  emit('close');
  dialogs.settings = false;
}

async function copy(sql: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(sql);
    toast('ok', 'Copied');
  } catch (e) {
    fail('Could not copy', e);
  }
}
</script>

<template>
  <AppDialog title="What agents did" :width="960" flush @close="emit('close')">
    <div class="filters">
      <Pick v-model="connection" :options="connections" />
      <Pick v-model="agent" :options="agents" />
      <Pick v-model="show" :options="[EVERYTHING, PROBLEMS]" />
      <span class="sp" />
      <button class="btn sm ghost" :disabled="activity.length === 0" @click="emit('clear')">Clear list</button>
    </div>
    <div class="table">
      <div class="row head"><span>Time</span><span>Action</span><span>Connection</span><span>Result</span><span class="num">Took</span><span>Agent</span></div>
      <div v-if="rows.length === 0" class="empty hint">{{ activity.length === 0 ? 'Nothing yet.' : 'Nothing matches these choices.' }}</div>
      <template v-for="a in rows" :key="a.key">
        <button class="row" :class="{ on: opened === a.key }" :aria-expanded="opened === a.key" @click="opened = opened === a.key ? '' : a.key">
          <span class="muted">{{ time(a.time) }}</span>
          <span class="action"><Icon :path="opened === a.key ? mdiChevronDown : mdiChevronRight" />{{ ACTIONS[a.tool] ?? a.tool }}</span>
          <span>{{ a.connection }}</span>
          <span :class="{ bad: a.outcome !== 'ok' }" :title="result(a)">{{ result(a) }}</span>
          <span class="muted num">{{ a.millis.toLocaleString() }} ms</span>
          <span class="muted">{{ a.client }}</span>
        </button>
        <div v-if="opened === a.key" class="more">
          <div v-if="a.error" class="bad selectable">{{ a.error }}</div>
          <template v-if="a.sql">
            <pre class="selectable">{{ a.sql }}</pre>
            <div class="actions">
              <button class="btn sm" :disabled="!app.connections.some((c) => c.name === a.connection)" @click="openInTab(a)">Open in a tab</button>
              <button class="btn sm ghost" @click="copy(a.sql!)">Copy SQL</button>
            </div>
          </template>
          <div v-else-if="!a.error" class="hint">This action had no SQL.</div>
        </div>
      </template>
    </div>
    <template #footer>
      <span class="hint aside">The list is emptied when QueryExe closes</span>
      <button class="btn primary" @click="emit('close')">Done</button>
    </template>
  </AppDialog>
</template>

<style scoped>
.filters { display: flex; align-items: center; gap: 10px; padding: 12px 20px; border-bottom: 1px solid var(--border); flex: none; }
.filters :deep(.pick) { width: 180px; }
.table { height: 460px; overflow: auto; }
.row { display: grid; grid-template-columns: 80px minmax(200px, 1.3fr) minmax(90px, 0.8fr) minmax(130px, 1fr) 72px 100px; column-gap: 18px; align-items: center; width: 100%; min-height: 44px; padding: 0 20px; border-bottom: 1px solid var(--border); text-align: left; }
.row > span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
button.row:hover, button.row.on { background: var(--bg-hover); }
button.row.on { border-bottom-color: transparent; }
.head { position: sticky; top: 0; z-index: 1; min-height: 34px; background: var(--bg-raised); font-size: 12px; color: var(--text-2); }
.action { display: flex; align-items: center; gap: 6px; }
.muted { color: var(--text-2); }
.num { text-align: right; }
.bad { color: var(--danger); }
.more { display: flex; flex-direction: column; gap: 10px; padding: 4px 20px 16px 140px; background: var(--bg-hover); border-bottom: 1px solid var(--border); }
pre { margin: 0; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg); font: 12.5px/1.6 var(--mono); max-height: 220px; overflow: auto; white-space: pre-wrap; word-break: break-word; user-select: text; }
.actions { display: flex; gap: 8px; }
.empty { padding: 20px; }
.aside { margin-right: auto; }
</style>
