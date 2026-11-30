<script setup lang="ts">
import { mdiAlertOutline, mdiChartLine, mdiLockOutline, mdiPause, mdiPlay, mdiTableMultiple } from '@mdi/js';
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import { api, type MonitorChartDef, type MonitorMetric, type MonitorTable } from '../api';
import { app, dialogs } from '../store';
import { errorText } from '../ui';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';
import MonitorChart from './MonitorChart.vue';
import Seg from './Seg.vue';

// Live view of a database server: numbers and charts that update every few seconds, who is connected, and who is blocked.
// What is shown comes from the engine (see the ServerMonitor classes): the page only draws what it is told.
const CAPACITY = 90; // samples kept and drawn

const state = dialogs.monitor!;
const connectionId = state.connectionId;
const name = computed(() => app.sessions[connectionId]?.info.name ?? '');

type Tab = 'overview' | 'sessions' | 'locks';
const tab = ref<Tab>('overview');
const loading = ref(true);
const fatal = ref('');
const problem = ref('');
const charts = ref<MonitorChartDef[]>([]);
const metrics = ref<MonitorMetric[]>([]);
const times = ref<number[]>([]);
const history = reactive<Record<string, (number | null)[]>>({});
const sessions = ref<MonitorTable>({ columns: [], rows: [], note: null });
const locks = ref<MonitorTable>({ columns: [], rows: [], note: null });
const interval = ref<'1' | '2' | '5' | '10'>('2');
const paused = ref(false);
const filter = ref('');

let timer: ReturnType<typeof setTimeout> | undefined;
let stopped = false;

onMounted(async () => {
  try {
    const opened = await api.monitorOpen(connectionId);
    if (!opened.supported) {
      fatal.value = opened.reason ?? 'This connection cannot be monitored.';
      return;
    }
    charts.value = opened.charts ?? [];
    metrics.value = opened.metrics ?? [];
    for (const m of metrics.value) history[m.key] = [];
    await tick();
  } catch (e) {
    fatal.value = errorText(e);
  } finally {
    loading.value = false;
  }
});

onBeforeUnmount(() => {
  stopped = true;
  clearTimeout(timer);
  void api.monitorClose(connectionId).catch(() => undefined);
});

async function tick(): Promise<void> {
  if (stopped) return;
  try {
    const sample = await api.monitorSample(connectionId, true);
    if (stopped) return;
    times.value.push(Date.now());
    for (const m of metrics.value) history[m.key].push(sample.values[m.key] ?? null);
    if (times.value.length > CAPACITY) {
      times.value.shift();
      for (const m of metrics.value) history[m.key].shift();
    }
    if (sample.sessions) sessions.value = sample.sessions;
    if (sample.locks) locks.value = sample.locks;
    problem.value = '';
  } catch (e) {
    problem.value = errorText(e);
  }
  schedule();
}

function schedule(): void {
  clearTimeout(timer);
  if (!stopped && !paused.value) timer = setTimeout(tick, Number(interval.value) * 1000);
}

function togglePause(): void {
  paused.value = !paused.value;
  if (paused.value) clearTimeout(timer);
  else void tick();
}

const intervals = [
  { value: '1' as const, label: '1 s' },
  { value: '2' as const, label: '2 s' },
  { value: '5' as const, label: '5 s' },
  { value: '10' as const, label: '10 s' },
];

const views = computed(() => [
  { value: 'overview' as const, label: 'Overview', icon: mdiChartLine, count: undefined as number | undefined },
  { value: 'sessions' as const, label: 'Sessions', icon: mdiTableMultiple, count: sessions.value.rows.length },
  { value: 'locks' as const, label: 'Locks', icon: mdiLockOutline, count: locks.value.rows.length },
]);

// ---- overview ----------------------------------------------------------------------------------------------------------

const number = (v: number): string => v.toLocaleString(undefined, { maximumFractionDigits: 1 });

const current = (key: string): number | null => {
  const list = history[key];
  return list && list.length ? list[list.length - 1] : null;
};

/** The headline numbers. A connection count and its limit become one "used" figure with a meter. */
const tiles = computed(() => {
  const limit = current('max_connections');
  const used = metrics.value.find((m) => m.key === 'total' || m.key === 'Threads_connected');
  const meter = used && limit ? used.key : null;
  return metrics.value
    .filter((m) => m.headline && !(meter && m.key === 'max_connections'))
    .map((m) => {
      const unit = m.chart ? charts.value.find((c) => c.id === m.chart)?.unit ?? '' : m.unit;
      const value = current(m.key);
      const text = value === null ? '—' : number(value) + (unit === 's' ? ' s' : '');
      const full = m.key === meter && value !== null;
      return {
        key: m.key,
        label: full ? 'Connections used' : m.label,
        text: full ? `${text} / ${number(limit!)}` : text,
        share: full ? Math.min(100, (value / limit!) * 100) : null,
        warn: value !== null && value > 0 && /waiting|blocked/i.test(m.label),
      };
    });
});

// ---- the status line ---------------------------------------------------------------------------------------------------

/** Whether anyone is blocked, in words: from the lock list, or from the engine's counter when the list cannot be read. */
const status = computed<{ level: 'ok' | 'warn' | 'error' | 'unknown'; text: string; detail: string; locks: boolean }>(() => {
  if (problem.value) return { level: 'error', text: problem.value, detail: '', locks: false };
  const { columns, rows, note } = locks.value;
  // the first column is the waiting session; one that waits for several others has a row for each
  const listed = new Set(rows.map((r) => r[0])).size;
  const counter = metrics.value.find((m) => /waiting|blocked/i.test(m.label));
  const counted = counter ? current(counter.key) : null;
  const waiting = listed || counted || 0;
  if (waiting > 0) {
    const column = columns.indexOf('waiting_seconds');
    const longest = column < 0 ? 0 : Math.max(0, ...rows.map((r) => Number(r[column] ?? 0)));
    return {
      level: 'warn',
      text: waiting === 1 ? '1 session is waiting for a lock' : `${waiting} sessions are waiting for a lock`,
      detail: longest > 0 ? `longest ${number(longest)} s` : '',
      locks: true,
    };
  }
  if (note && counted === null) return { level: 'unknown', text: 'Lock information is not available', detail: '', locks: true };
  return { level: 'ok', text: 'No sessions are waiting for a lock', detail: '', locks: false };
});

/** How much time the charts hold at the chosen interval. */
const chartSpan = computed(() => {
  const seconds = CAPACITY * Number(interval.value);
  return seconds < 120 ? `${seconds} s` : `${Math.round(seconds / 60)} min`;
});

const cards = computed(() =>
  charts.value.map((c) => ({
    chart: c,
    series: metrics.value.filter((m) => m.chart === c.id).map((m) => ({ key: m.key, label: m.label, values: history[m.key] ?? [] })),
  })));

// ---- tables ------------------------------------------------------------------------------------------------------------

const pretty = (column: string): string => column.charAt(0).toUpperCase() + column.slice(1).replace(/_/g, ' ');

const shownSessions = computed(() => {
  const q = filter.value.trim().toLowerCase();
  if (!q) return sessions.value.rows;
  return sessions.value.rows.filter((r) => r.some((c) => c !== null && c.toLowerCase().includes(q)));
});

const isQuery = (column: string): boolean => column === 'query' || column.endsWith('_query');
</script>

<template>
  <AppDialog title="Server monitor" :width="1240" flush @close="dialogs.monitor = null">
    <template #icon><Icon :path="mdiChartLine" style="color: var(--accent)" /></template>
    <template #head><span class="pill">{{ name }}</span></template>

    <div class="monitor">
      <nav class="rail">
        <button v-for="v in views" :key="v.value" class="rail-item" :class="{ on: tab === v.value }" @click="tab = v.value">
          <Icon :path="v.icon" :size="18" />{{ v.label }}
          <span v-if="v.count !== undefined" class="count" :class="{ warn: v.value === 'locks' && v.count > 0 }">{{ v.count }}</span>
        </button>
      </nav>

      <div class="page">
        <div v-if="loading" class="empty">Connecting…</div>
        <div v-else-if="fatal" class="empty">
          <Icon :path="mdiAlertOutline" :size="22" />
          <div class="selectable">{{ fatal }}</div>
        </div>

        <template v-else>
          <!-- on every view: is anything wrong, and how often to look -->
          <div class="status">
            <i class="state" :class="status.level" />
            <span class="what selectable" :title="status.text">{{ status.text }}</span>
            <span v-if="status.detail" class="hint">{{ status.detail }}</span>
            <button v-if="status.locks && tab !== 'locks'" class="btn sm" @click="tab = 'locks'">Show locks</button>
            <span class="sp" />
            <input v-if="tab === 'sessions'" v-model="filter" class="input find" placeholder="Filter sessions…" spellcheck="false" />
            <span class="hint">Refresh every</span>
            <Seg v-model="interval" :options="intervals" @update:model-value="schedule" />
            <button class="btn" @click="togglePause"><Icon :path="paused ? mdiPlay : mdiPause" /> {{ paused ? 'Resume' : 'Pause' }}</button>
          </div>

          <!-- overview: the headline numbers, then one chart per group of metrics -->
          <div v-show="tab === 'overview'" class="overview">
            <div class="strip">
              <div v-for="t in tiles" :key="t.key" class="figure" :class="{ warn: t.warn, wide: t.share !== null }">
                <div class="fl" :title="t.label">{{ t.label }}</div>
                <div class="fv">
                  <span class="mono">{{ t.text }}</span>
                  <span v-if="t.share !== null" class="meter"><i :style="{ width: t.share + '%' }" /></span>
                </div>
              </div>
            </div>
            <div class="charts">
              <MonitorChart v-for="c in cards" :key="c.chart.id" class="cell" :title="c.chart.title" :unit="c.chart.unit" :capacity="CAPACITY" :times="times" :series="c.series" />
            </div>
          </div>

          <!-- sessions -->
          <div v-show="tab === 'sessions'" class="scroll">
            <p v-if="sessions.note" class="note selectable"><Icon :path="mdiAlertOutline" :size="14" /> {{ sessions.note }}</p>
            <table v-else-if="shownSessions.length" class="dgrid trunc">
              <thead><tr><th class="g">#</th><th v-for="c in sessions.columns" :key="c">{{ pretty(c) }}</th></tr></thead>
              <tbody>
                <tr v-for="(r, i) in shownSessions" :key="i">
                  <td class="g">{{ i + 1 }}</td>
                  <td v-for="(cell, k) in r" :key="k" :class="{ q: isQuery(sessions.columns[k]), mono: isQuery(sessions.columns[k]) }" :title="cell ?? ''">{{ cell ?? '' }}</td>
                </tr>
              </tbody>
            </table>
            <p v-else class="none">{{ filter ? 'No session matches.' : 'No other sessions.' }}</p>
          </div>

          <!-- locks: who waits for whom -->
          <div v-show="tab === 'locks'" class="scroll">
            <p v-if="locks.note" class="note selectable"><Icon :path="mdiAlertOutline" :size="14" /> {{ locks.note }}</p>
            <table v-else-if="locks.rows.length" class="dgrid trunc">
              <thead><tr><th class="g">#</th><th v-for="c in locks.columns" :key="c">{{ pretty(c) }}</th></tr></thead>
              <tbody>
                <tr v-for="(r, i) in locks.rows" :key="i">
                  <td class="g">{{ i + 1 }}</td>
                  <td v-for="(cell, k) in r" :key="k" :class="{ q: isQuery(locks.columns[k]), mono: isQuery(locks.columns[k]) }" :title="cell ?? ''">{{ cell ?? '' }}</td>
                </tr>
              </tbody>
            </table>
            <p v-else class="none">Nothing is blocked.</p>
          </div>
        </template>
      </div>
    </div>

    <template #footer>
      <span class="hint">{{ paused ? 'Paused' : `Updates every ${interval} s` }}<i class="vsep" />charts hold the last {{ chartSpan }}</span>
      <span class="sp" />
      <button class="btn primary" @click="dialogs.monitor = null">Close</button>
    </template>
  </AppDialog>
</template>

<style scoped>
.monitor { display: grid; grid-template-columns: 190px 1fr; height: 640px; min-height: 0; }
.page { min-width: 0; min-height: 0; display: flex; flex-direction: column; }
.status { display: flex; align-items: center; gap: 10px; padding: 8px 12px; border-bottom: 1px solid var(--border); }
.state { width: 8px; height: 8px; border-radius: 50%; flex: none; background: var(--text-3); }
.state.ok { background: var(--ok); }
.state.warn { background: var(--warn); }
.state.error { background: var(--danger); }
.what { font-weight: 600; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.status .hint { white-space: nowrap; }
.sp { flex: 1; }
.find { width: 180px; }
.count { margin-left: auto; font-size: 11px; color: var(--text-3); }
.count.warn { color: var(--warn); font-weight: 600; }
.empty { flex: 1; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px; color: var(--text-3); text-align: center; padding: 0 40px; }
.scroll { flex: 1; min-height: 0; overflow: auto; }
.overview { flex: 1; min-height: 0; display: flex; flex-direction: column; }
/* one row of numbers, divided by hairlines */
.strip { display: flex; border-bottom: 1px solid var(--border-strong); }
.figure { flex: 1; min-width: 0; padding: 9px 14px; border-right: 1px solid var(--border); }
.figure:last-child { border-right: 0; }
.figure.wide { flex: 2; }
.fl { font-size: 11.5px; color: var(--text-2); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.fv { display: flex; align-items: center; gap: 10px; margin-top: 3px; font-size: 18px; font-weight: 600; white-space: nowrap; }
.figure.warn .fl, .figure.warn .fv { color: var(--warn); }
.meter { flex: 1; height: 6px; border-radius: 3px; background: var(--border); overflow: hidden; }
.meter i { display: block; height: 100%; background: var(--accent); }
/* two columns sharing hairlines, filling the height; an odd last chart takes the whole row */
.charts { flex: 1; min-height: 0; overflow: auto; display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); grid-auto-rows: minmax(150px, 1fr); gap: 1px; background: var(--border); }
.cell { padding: 10px 14px 4px; background: var(--bg-raised); }
.cell:last-child:nth-child(odd) { grid-column: 1 / -1; }
.none, .note { padding: 28px; text-align: center; color: var(--text-3); margin: 0; }
.note { display: flex; align-items: center; justify-content: center; gap: 6px; color: var(--warn); }
</style>
