<script setup lang="ts">
import {
  mdiAccountMultipleOutline, mdiAccountOutline, mdiAlertOutline, mdiApplicationOutline, mdiChartAreaspline, mdiChartLine, mdiClockAlertOutline, mdiCodeBraces,
  mdiDatabaseOutline, mdiIdentifier, mdiLanConnect, mdiLockAlertOutline, mdiLockOutline, mdiPulse, mdiTextBoxOutline, mdiTimerOutline, mdiCheck, mdiChevronDown, mdiChevronRight, mdiContentCopy, mdiMagnify, mdiPause, mdiPlay,
} from '@mdi/js';
import { ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuTrigger, PopoverContent, PopoverPortal, PopoverRoot, PopoverTrigger } from 'reka-ui';
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue';
import { api, type MonitorChartDef, type MonitorMetric, type MonitorTable } from '../api';
import { app, dialogs } from '../store';
import { errorText, toast } from '../ui';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';
import MonitorChart from './MonitorChart.vue';
import MonitorFigure from './MonitorFigure.vue';
import Seg from './Seg.vue';

// Live view of a database server: big tiles for the figures with a trend (a click opens it in a window), a quiet row for the rest, and the sessions as one table in which the
// sessions that wait for a lock stand under the one that blocks them. What is shown comes from the engine (see the ServerMonitor
// classes): the page only draws what it is told.
const CAPACITY = 90; // samples kept and drawn

const state = dialogs.monitor!;
const connectionId = state.connectionId;
const name = computed(() => app.sessions[connectionId]?.info.name ?? '');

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
const sampledAt = ref(Date.now());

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
    sampledAt.value = Date.now();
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

/** How much time the charts hold at the chosen interval. */
const chartSpan = computed(() => {
  const seconds = CAPACITY * Number(interval.value);
  return seconds < 120 ? `${seconds} s` : `${Math.round(seconds / 60)} min`;
});

// ---- helpers -----------------------------------------------------------------------------------------------------------

const WARN_AFTER = 30; // seconds: worth a look
const CRIT_AFTER = 300; // seconds: a problem

type Level = 'ok' | 'warning' | 'critical';
type Kind = 'running' | 'tx' | 'lock' | 'idle';

const number = (v: number): string => v.toLocaleString(undefined, { maximumFractionDigits: 1 });
const pretty = (column: string): string => column.charAt(0).toUpperCase() + column.slice(1).replace(/_/g, ' ');
const isQuery = (column: string): boolean => column === 'query' || column.endsWith('_query');

const col = (t: MonitorTable, ...names: string[]): number => {
  for (const n of names) {
    const i = t.columns.indexOf(n);
    if (i >= 0) return i;
  }
  return -1;
};
const cell = (r: (string | null)[], i: number): string => (i >= 0 ? r[i] ?? '' : '');

/** Length of time in words: 45 s, 12m 04s, 2h 05m. */
const span = (s: number): string => {
  const two = (n: number): string => String(n).padStart(2, '0');
  if (s >= 3600) return `${Math.floor(s / 3600)}h ${two(Math.floor(s / 60) % 60)}m`;
  if (s >= 60) return `${Math.floor(s / 60)}m ${two(s % 60)}s`;
  return `${s} s`;
};
const clock = (ms: number): string => new Date(ms).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
const levelOf = (secs: number): Level => (secs >= CRIT_AFTER ? 'critical' : secs >= WARN_AFTER ? 'warning' : 'ok');

// ---- sessions ----------------------------------------------------------------------------------------------------------

interface Entry {
  id: string;
  row: (string | null)[];
  user: string;
  state: string;
  wait: string;
  query: string;
  secs: number;
  kind: Kind;
  blockedBy: string | null;
  victims: number;
  level: Level;
  started: number;
  text: string;
}

/** The session list read generically (each engine names its columns a little differently), joined with the lock list for who waits for whom. */
const entries = computed<Entry[]>(() => {
  const t = sessions.value;
  const iUser = col(t, 'user_name');
  const iState = col(t, 'state', 'status', 'command');
  const iWait = col(t, 'wait');
  const iSecs = col(t, 'seconds');
  const iQuery = col(t, 'query');
  const iUncommitted = col(t, 'uncommitted');

  const l = locks.value;
  const iBlocker = col(l, 'blocking_pid', 'blocking_id');
  const blockerOf = new Map<string, string>();
  const waiters = new Map<string, string[]>();
  if (iBlocker >= 0) {
    for (const r of l.rows) {
      const waiting = r[0];
      const blocking = r[iBlocker];
      if (!waiting || !blocking) continue;
      if (!blockerOf.has(waiting)) blockerOf.set(waiting, blocking);
      waiters.set(blocking, [...(waiters.get(blocking) ?? []), waiting]);
    }
  }
  /** Everyone stuck behind a session, directly or through someone else. */
  const behind = (id: string, seen = new Set<string>()): number => {
    let n = 0;
    for (const w of waiters.get(id) ?? []) {
      if (seen.has(w)) continue;
      seen.add(w);
      n += 1 + behind(w, seen);
    }
    return n;
  };

  return t.rows.map((r) => {
    const id = r[0] ?? '';
    const stateText = cell(r, iState);
    const query = cell(r, iQuery);
    const secs = Number(cell(r, iSecs)) || 0;
    const blockedBy = blockerOf.get(id) ?? null;
    const asleep = /^(idle|sleep|sleeping)$/i.test(stateText) || (!stateText && !query);
    const inTx = /idle in transaction/i.test(stateText) || (asleep && /^(true|1)$/i.test(cell(r, iUncommitted)));
    const kind: Kind = blockedBy ? 'lock' : inTx ? 'tx' : asleep ? 'idle' : 'running';
    const victims = behind(id);
    const level: Level =
      kind === 'idle' ? 'ok'
        : secs >= CRIT_AFTER || (kind === 'tx' && victims > 0 && secs >= WARN_AFTER) ? 'critical'
          : secs >= WARN_AFTER ? 'warning'
            : 'ok';
    return {
      id, row: r, user: cell(r, iUser), state: stateText, wait: cell(r, iWait), query, secs, kind, blockedBy, victims, level,
      started: sampledAt.value - secs * 1000,
      text: r.join(' ').toLowerCase(),
    };
  });
});

// ---- the table: filter, sort, lock tree --------------------------------------------------------------------------------

const hideIdle = ref(false);
const onlyLong = ref(false);
/** The column the list is sorted by (an index into the engine's columns), or the duration when null. */
const sortBy = ref<number | null>(null);
const sortDesc = ref(true);
const expanded = reactive(new Set<string>());

const secsColumn = computed(() => col(sessions.value, 'seconds'));
const sortColumn = computed(() => sortBy.value ?? secsColumn.value);

function sortOn(i: number): void {
  if (sortColumn.value === i) sortDesc.value = !sortDesc.value;
  else {
    sortBy.value = i;
    sortDesc.value = i === secsColumn.value;
  }
}

function compare(a: Entry, b: Entry): number {
  const i = sortColumn.value;
  let d: number;
  if (i < 0 || i === secsColumn.value) d = a.secs - b.secs;
  else d = (a.row[i] ?? '').localeCompare(b.row[i] ?? '', undefined, { numeric: true });
  return sortDesc.value ? -d : d;
}

interface Line {
  key: string;
  /** A heading between two groups of rows. */
  head?: { title: string; note: string };
  entry?: Entry;
  depth: number;
}

const lines = computed<Line[]>(() => {
  const q = filter.value.trim().toLowerCase();
  const matches = (e: Entry): boolean => !q || e.text.includes(q);
  const out: Line[] = [];
  const all = entries.value;
  const byId = new Map(all.map((e) => [e.id, e]));
  const shown = new Set<string>();

  {
    const children = (id: string): Entry[] => all.filter((e) => e.blockedBy === id).sort(compare);
    // the heads of the chains: sessions that block someone and wait for nobody we can see
    const isRoot = (e: Entry): boolean => e.victims > 0 && (!e.blockedBy || !byId.has(e.blockedBy));
    const chains: { root: Entry; rows: Line[] }[] = [];
    const walk = (e: Entry, depth: number, rows: Line[], seen: Set<string>): void => {
      if (seen.has(e.id)) return;
      seen.add(e.id);
      rows.push({ key: 'c' + e.id, entry: e, depth });
      for (const c of children(e.id)) walk(c, depth + 1, rows, seen);
    };
    for (const root of all.filter(isRoot).sort(compare)) {
      const rows: Line[] = [];
      walk(root, 0, rows, shown);
      chains.push({ root, rows });
    }
    // sessions waiting in a circle (a deadlock the server has not broken yet) have no head: show them flat
    for (const e of all.filter((x) => x.blockedBy && !shown.has(x.id)).sort(compare)) {
      shown.add(e.id);
      chains.push({ root: e, rows: [{ key: 'c' + e.id, entry: e, depth: 0 }] });
    }
    const visible = chains.filter((c) => c.rows.some((r) => matches(r.entry!)));
    if (visible.length) {
      const rows = visible.flatMap((c) => c.rows);
      const waiting = rows.filter((r) => r.entry!.blockedBy).length;
      out.push({ key: 'h-chain', depth: 0, head: { title: 'Blocking chain', note: `${visible.length === 1 ? '1 session holds up' : `${visible.length} sessions hold up`} ${waiting}` } });
      out.push(...rows);
    }
  }

  const rest = all
    .filter((e) => !shown.has(e.id) && matches(e) && !(hideIdle.value && e.kind === 'idle') && !(onlyLong.value && (e.kind === 'idle' || e.secs < WARN_AFTER)))
    .sort(compare);
  if (rest.length) {
    if (out.length) out.push({ key: 'h-rest', depth: 0, head: { title: 'Everything else', note: String(rest.length) } });
    for (const e of rest) out.push({ key: 'r' + e.id, entry: e, depth: 0 });
  }
  return out;
});

const rowCount = computed(() => lines.value.filter((l) => l.entry).length);

// ---- the vitals --------------------------------------------------------------------------------------------------------

const current = (key: string): number | null => {
  const list = history[key];
  return list && list.length ? list[list.length - 1] : null;
};

interface Chip {
  key: string;
  label: string;
  value: string;
  unit: string;
  sub: string;
  /** Share of a limit in use (0 to 100), drawn as a small meter; null for a plain number. */
  share: number | null;
  /** What the ring means: a limit that fills up, or a ratio. */
  ringKind: 'limit' | 'ratio';
  level: 'ok' | 'warning' | 'critical';
  chart: MonitorChartDef | null;
}

const kpiChips = computed<Chip[]>(() => {
  const all = entries.value;
  const longest = (list: Entry[]): Entry | undefined => list.reduce<Entry | undefined>((m, e) => (!m || e.secs > m.secs ? e : m), undefined);
  const make = (key: string, label: string, e: Entry | undefined, none: string): Chip => ({
    key, label, value: e ? span(e.secs) : '—', unit: '', share: null, ringKind: 'limit', chart: null,
    sub: e ? `session ${e.id}, since ${clock(e.started)}` : none, level: e ? levelOf(e.secs) : 'ok',
  });
  return [
    make('tx', 'Oldest transaction', longest(all.filter((e) => e.kind === 'tx')), 'none open'),
    make('query', 'Longest query', longest(all.filter((e) => e.kind === 'running')), 'nothing running'),
  ];
});

/** One chip per chart (its headline number, the trend in its own window) and one per headline number that has no chart. */
const metricChips = computed<Chip[]>(() => {
  const limit = current('max_connections');
  const used = metrics.value.find((m) => m.key === 'total' || m.key === 'Threads_connected');
  const meter = used && limit ? used.key : null;
  const format = (m: MonitorMetric, unit: string): { value: string; unit: string } => {
    const v = current(m.key);
    if (v === null) return { value: '—', unit: '' };
    return { value: number(v), unit: unit === 's' ? 's' : unit === '/s' ? '/ s' : unit === 'B/s' ? 'B/s' : '' };
  };
  const out: Chip[] = [];
  for (const c of charts.value) {
    const own = metrics.value.filter((m) => m.chart === c.id);
    const m = own.find((x) => x.headline) ?? own[0];
    if (!m) continue;
    const full = m.key === meter && current(m.key) !== null;
    const f = format(m, c.unit);
    const v = current(m.key);
    // a share of 100 (a hit ratio, a usage) is drawn as a ring too
    const ratio = !full && v !== null && v >= 0 && v <= 100 && !c.unit && /ratio|hit rate|usage|utili[sz]ation|percent|%/i.test(`${c.title} ${m.label}`);
    out.push({
      key: 'chart:' + c.id, label: c.title, value: f.value, unit: full ? `of ${number(limit!)}` : ratio ? '%' : f.unit,
      sub: '', ringKind: full ? 'limit' : 'ratio',
      share: full ? Math.min(100, (v! / limit!) * 100) : ratio ? Math.max(0, Math.min(100, v!)) : null,
      level: v !== null && v > 0 && /waiting|blocked/i.test(m.label) ? 'warning' : 'ok', chart: c,
    });
  }
  for (const m of metrics.value) {
    if (m.chart || !m.headline || (meter && m.key === 'max_connections')) continue;
    const f = format(m, m.unit);
    const v = current(m.key);
    out.push({ key: 'm:' + m.key, label: m.label, value: f.value, unit: f.unit, sub: '', share: null, ringKind: 'limit', chart: null,
      level: v !== null && v > 0 && /waiting|blocked/i.test(m.label) ? 'warning' : 'ok' });
  }
  return out;
});

/** The figures with a trend come first and are the big ones, the connection count at the head; the rest is a quieter row below. */
const trendChips = computed(() => {
  const list = metricChips.value.filter((c) => c.chart);
  return [...list.filter((c) => c.ringKind === 'limit' && c.share !== null), ...list.filter((c) => !(c.ringKind === 'limit' && c.share !== null))];
});
const plainChips = computed(() => [...kpiChips.value, ...metricChips.value.filter((c) => !c.chart)]);

/** The chart open in its own small window (its id), or null. */
const trendId = ref<string | null>(null);
const trendChart = computed(() => charts.value.find((c) => c.id === trendId.value) ?? null);

const seriesOf = (c: MonitorChartDef): { key: string; label: string; values: (number | null)[] }[] =>
  metrics.value.filter((m) => m.chart === c.id).map((m) => ({ key: m.key, label: m.label, values: history[m.key] ?? [] }));

// ---- status ------------------------------------------------------------------------------------------------------------

/** Whether anyone is blocked, in words: from the lock list, or from the engine's counter when the list cannot be read. */
const status = computed<{ level: 'ok' | 'warn' | 'unknown'; text: string }>(() => {
  const { columns, rows, note } = locks.value;
  // the first column is the waiting session; one that waits for several others has a row for each
  const listed = new Set(rows.map((r) => r[0])).size;
  const counter = metrics.value.find((m) => /waiting|blocked/i.test(m.label));
  const counted = counter ? current(counter.key) : null;
  const waiting = listed || counted || 0;
  if (waiting > 0) {
    const column = columns.indexOf('waiting_seconds');
    const longest = column < 0 ? 0 : Math.max(0, ...rows.map((r) => Number(r[column] ?? 0)));
    const blockers = col(locks.value, 'blocking_pid', 'blocking_id');
    const heads = blockers < 0 ? 0 : new Set(rows.map((r) => r[blockers])).size;
    return {
      level: 'warn',
      text: `${heads ? `${heads} blocking, ` : ''}${waiting} waiting${longest > 0 ? `, longest ${span(longest)}` : ''}`,
    };
  }
  if (note && counted === null) return { level: 'unknown', text: 'Lock information is not available' };
  return { level: 'ok', text: 'Nobody is waiting for a lock' };
});

const overLong = computed(() => entries.value.filter((e) => e.kind !== 'idle' && e.secs >= CRIT_AFTER).length);

// ---- cells -------------------------------------------------------------------------------------------------------------

/** Short columns get a fixed width; the query has none and takes the rest. */
const widthOf = (column: string, i: number): string | undefined => {
  if (isQuery(column)) return undefined;
  if (i === 0) return '120px';
  if (i === secsColumn.value) return '150px';
  return /^(state|status|command)$/.test(column) ? '150px' : '120px';
};
const stateClass = (e: Entry): string => (e.kind === 'lock' || e.kind === 'tx' ? 'caution' : e.kind === 'running' ? 'good' : 'quiet');
const bar = (e: Entry): { width: string; background: string } => ({
  width: Math.min(100, (e.secs / CRIT_AFTER) * 100) + '%',
  background: e.level === 'critical' ? 'var(--danger)' : e.level === 'warning' ? 'var(--warn)' : 'var(--ok)',
});

/** What the lock list says about one session: the rows where it is the waiting one, as label and value. */
function lockDetails(e: Entry): [string, string][][] {
  const l = locks.value;
  return l.rows.filter((r) => r[0] === e.id).map((r) => r.map((v, i) => [pretty(l.columns[i]), v ?? ''] as [string, string]).slice(1).filter(([, v]) => v !== ''));
}

/** A small icon for a column of the session list, by what its name says it holds. */
function iconFor(column: string, i: number): string {
  if (i === 0) return mdiIdentifier;
  if (i === secsColumn.value) return mdiTimerOutline;
  if (/^(user|user_name|login)$/.test(column)) return mdiAccountOutline;
  if (/host|client|address|ip|port/.test(column)) return mdiLanConnect;
  if (/^(db|database|schema)/.test(column)) return mdiDatabaseOutline;
  if (/^(state|status|command)$/.test(column)) return mdiPulse;
  if (/wait/.test(column)) return mdiClockAlertOutline;
  if (/app|program/.test(column)) return mdiApplicationOutline;
  return mdiTextBoxOutline;
}

interface Field {
  label: string;
  value: string;
  icon: string;
  mono?: boolean;
  hot?: boolean;
}

/** What the opened row says about a session: every column but the query, then when its statement started. */
function sessionFields(e: Entry): Field[] {
  const out: Field[] = [];
  sessions.value.columns.forEach((c, i) => {
    if (isQuery(c)) return;
    out.push({ label: i === secsColumn.value ? 'For' : pretty(c), value: i === secsColumn.value ? span(e.secs) : e.row[i] || '—', icon: iconFor(c, i), mono: i === 0 });
  });
  out.push({ label: 'Started', value: clock(e.started), icon: mdiTimerOutline, mono: true });
  return out;
}

/** What it waits for or holds up, then the engine's own lock details. */
function lockFieldsOf(e: Entry): Field[] {
  const out: Field[] = [];
  if (e.blockedBy) out.push({ label: 'Waiting on', value: e.blockedBy, icon: mdiLockAlertOutline, mono: true, hot: true });
  if (e.victims) out.push({ label: 'Holding up', value: `${e.victims} ${e.victims === 1 ? 'session' : 'sessions'}`, icon: mdiAccountMultipleOutline, hot: true });
  for (const group of lockDetails(e)) for (const [label, value] of group) out.push({ label, value, icon: mdiLockOutline, mono: true });
  return out;
}

/** A list cut into `n` runs of about the same length (the fields of a row with nothing beside them go side by side). */
function chunks<T>(list: T[], n: number): T[][] {
  const size = Math.ceil(list.length / n);
  return Array.from({ length: n }, (_, k) => list.slice(k * size, (k + 1) * size)).filter((c) => c.length > 0);
}

// the right-click menu of the opened row: copy what is selected, or the value under the pointer, and select all
const hovered = ref('');
const hasSelection = ref(false);
function noteTarget(event: MouseEvent): void {
  const cell = (event.target as HTMLElement).closest<HTMLElement>('td, th, pre');
  hovered.value = cell?.innerText.trim() ?? '';
  hasSelection.value = !!window.getSelection()?.toString();
}
function selectAll(event: Event): void {
  const panel = (event.currentTarget as HTMLElement | null)?.closest('.panel') ?? document.querySelector('.panel');
  if (panel) window.getSelection()?.selectAllChildren(panel);
}
async function copyChosen(): Promise<void> {
  const text = window.getSelection()?.toString() || hovered.value;
  if (text) await copy(text);
}

function toggle(e: Entry): void {
  if (expanded.has(e.id)) expanded.delete(e.id);
  else expanded.add(e.id);
}

async function copy(text: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text);
    toast('info', 'Copied', text.length > 80 ? text.slice(0, 80) + '…' : text);
  } catch (e) {
    toast('error', 'Could not copy', errorText(e));
  }
}
</script>

<template>
  <AppDialog title="Server monitor" :width="1180" flush @close="dialogs.monitor = null">
    <template #icon><Icon :path="mdiChartLine" style="color: var(--accent)" /></template>
    <template #head><span class="pill">{{ name }}</span></template>

    <div class="monitor">
      <div v-if="loading" class="empty">Connecting…</div>
      <div v-else-if="fatal" class="empty">
        <Icon :path="mdiAlertOutline" :size="22" />
        <div class="selectable">{{ fatal }}</div>
      </div>

      <template v-else>
        <!-- the figures with a trend are the big tiles (a click opens the chart); the plain ones are a quieter row -->
        <div v-if="trendChips.length" class="tiles" :style="{ '--n': trendChips.length }">
          <button v-for="c in trendChips" :key="c.key" class="tile" :title="'Open the trend of ' + c.label.toLowerCase()" @click="trendId = c.chart!.id">
            <MonitorFigure large :label="c.label" :value="c.value" :unit="c.unit" :sub="c.sub" :ring="c.share" :ring-kind="c.ringKind" :level="c.level" />
            <Icon :path="mdiChartAreaspline" :size="16" class="tile-ic" />
          </button>
        </div>
        <div v-if="plainChips.length" class="plain">
          <div v-for="c in plainChips" :key="c.key" class="pf" :class="c.level" :title="c.sub ? `${c.label}: ${c.sub}` : c.label">
            <span class="pl">{{ c.label }}</span>
            <span class="pv"><b>{{ c.value }}</b><small v-if="c.unit">{{ c.unit }}</small></span>
          </div>
        </div>

        <div class="tools">
          <button class="check" role="checkbox" :aria-checked="hideIdle" @click="hideIdle = !hideIdle"><span class="chk" :class="{ on: hideIdle }"><Icon v-if="hideIdle" :path="mdiCheck" :size="12" /></span>Hide idle</button>
          <button class="check" role="checkbox" :aria-checked="onlyLong" :title="`Only sessions that have been running for ${WARN_AFTER} s or more`" @click="onlyLong = !onlyLong"><span class="chk" :class="{ on: onlyLong }"><Icon v-if="onlyLong" :path="mdiCheck" :size="12" /></span>Over {{ WARN_AFTER }} s</button>
          <span class="pill" :class="status.level"><i class="dot" />{{ status.text }}</span>
          <span v-if="overLong" class="pill critical" :title="`Sessions that have been running for ${span(CRIT_AFTER)} or more`"><i class="dot" />{{ overLong }} over {{ span(CRIT_AFTER) }}</span>
          <span class="sp" />
          <input v-model="filter" class="input find" placeholder="Filter sessions…" spellcheck="false" />
          <Seg v-model="interval" :options="intervals" @update:model-value="schedule" />
          <button class="ib" :title="paused ? 'Resume' : 'Pause'" @click="togglePause"><Icon :path="paused ? mdiPlay : mdiPause" /></button>
        </div>

        <p v-if="problem" class="banner selectable"><Icon :path="mdiAlertOutline" :size="14" /> {{ problem }}</p>
        <p v-else-if="locks.note && !sessions.note" class="banner selectable"><Icon :path="mdiAlertOutline" :size="14" /> {{ locks.note }}</p>

        <div class="scroll">
          <p v-if="sessions.note" class="none selectable"><Icon :path="mdiAlertOutline" :size="14" /> {{ sessions.note }}</p>
          <table v-else-if="lines.length" class="dgrid sessions">
            <!-- fixed widths for the short columns, the query takes what is left: the table never scrolls sideways -->
            <colgroup><col v-for="(c, i) in sessions.columns" :key="c" :style="{ width: widthOf(c, i) }" /></colgroup>
            <thead>
              <tr>
                <th v-for="(c, i) in sessions.columns" :key="c" class="sort" :class="{ on: sortColumn === i }" @click="sortOn(i)">
                  {{ i === secsColumn ? 'For' : pretty(c) }}<span v-if="sortColumn === i" class="caret">{{ sortDesc ? '▼' : '▲' }}</span>
                </th>
              </tr>
            </thead>
            <tbody>
              <template v-for="l in lines" :key="l.key">
                <tr v-if="l.head" class="head">
                  <td :colspan="sessions.columns.length">{{ l.head.title }}<span class="count">{{ l.head.note }}</span></td>
                </tr>
                <template v-else-if="l.entry">
                  <tr class="item" :class="{ open: expanded.has(l.entry.id) }" @click="toggle(l.entry)">
                    <td v-for="(c, i) in sessions.columns" :key="c" :class="{ q: isQuery(c) }" :title="isQuery(c) ? l.entry.row[i] ?? '' : undefined">
                      <template v-if="i === 0">
                        <span class="lead" :style="{ paddingLeft: l.depth * 18 + 'px' }">
                          <Icon :path="expanded.has(l.entry.id) ? mdiChevronDown : mdiChevronRight" :size="14" class="chev" />
                          <span v-if="l.depth" class="elbow">└</span>
                          <b class="mono">{{ l.entry.row[0] }}</b>
                        </span>
                      </template>
                      <template v-else-if="i === secsColumn">
                        <span class="dur" :class="l.entry.level"><span class="t">{{ span(l.entry.secs) }}</span><span class="b"><i :style="bar(l.entry)" /></span></span>
                      </template>
                      <template v-else-if="c === 'state' || c === 'status' || c === 'command'">
                        <span :class="stateClass(l.entry)">{{ l.entry.kind === 'lock' && !l.entry.state ? 'waiting for lock' : l.entry.row[i] }}</span>
                        <span v-if="l.entry.blockedBy" class="by"> ▸ {{ l.entry.blockedBy }}</span>
                      </template>
                      <span v-else-if="isQuery(c)" class="qc">
                        <span class="txt">{{ l.entry.row[i] ?? '' }}</span>
                        <PopoverRoot v-if="l.entry.row[i]">
                          <PopoverTrigger class="ib sm look" title="See the full query" @click.stop><Icon :path="mdiMagnify" :size="14" /></PopoverTrigger>
                          <PopoverPortal>
                            <PopoverContent class="popover fullq" side="bottom" align="end" :side-offset="4" :collision-padding="8">
                              <div class="fq-head"><b class="mono">{{ l.entry.row[0] }}</b><span class="dim">{{ l.entry.user }}</span><span class="sp" />
                                <button class="btn sm" @click="copy(l.entry.row[i]!)"><Icon :path="mdiContentCopy" /> Copy</button></div>
                              <pre class="sql selectable">{{ l.entry.row[i] }}</pre>
                            </PopoverContent>
                          </PopoverPortal>
                        </PopoverRoot>
                      </span>
                      <template v-else>{{ l.entry.row[i] ?? '' }}</template>
                    </td>
                  </tr>
                  <tr v-if="expanded.has(l.entry.id)" class="detail">
                    <td :colspan="sessions.columns.length">
                      <ContextMenuRoot>
                        <ContextMenuTrigger as-child>
                          <div class="panel" :class="{ solo: !l.entry.blockedBy && !l.entry.victims && !l.entry.query }" @contextmenu.capture="noteTarget">
                            <div class="side">
                              <table v-for="(part, k) in chunks(sessionFields(l.entry), !l.entry.blockedBy && !l.entry.victims && !l.entry.query ? 3 : 1)" :key="k" class="kv">
                                <tbody>
                                  <tr v-for="f in part" :key="f.label">
                                    <th><span class="lbl"><Icon :path="f.icon" :size="14" />{{ f.label }}</span></th>
                                    <td class="selectable" :class="{ mono: f.mono }">{{ f.value }}</td>
                                  </tr>
                                </tbody>
                              </table>
                            </div>
                            <div v-if="l.entry.blockedBy || l.entry.victims || l.entry.query" class="main">
                              <table v-if="l.entry.blockedBy || l.entry.victims" class="kv">
                                <tbody>
                                  <tr v-for="f in lockFieldsOf(l.entry)" :key="f.label" :class="{ hot: f.hot }">
                                    <th><span class="lbl"><Icon :path="f.icon" :size="14" />{{ f.label }}</span></th>
                                    <td class="selectable" :class="{ mono: f.mono }">{{ f.value }}</td>
                                  </tr>
                                </tbody>
                              </table>
                              <section v-if="l.entry.query">
                                <h4>Query<span class="sp" /><button class="btn sm" @click.stop="copy(l.entry.query)"><Icon :path="mdiContentCopy" /> Copy</button></h4>
                                <pre class="sql selectable">{{ l.entry.query }}</pre>
                              </section>
                            </div>
                          </div>
                        </ContextMenuTrigger>
                        <ContextMenuPortal>
                          <ContextMenuContent class="menu" :side-offset="2" align="start">
                            <ContextMenuItem class="menu-item" :disabled="!hasSelection && !hovered" @select="copyChosen"><Icon :path="mdiContentCopy" /> {{ hasSelection ? 'Copy' : 'Copy value' }}</ContextMenuItem>
                            <ContextMenuItem class="menu-item" @select="selectAll"><Icon :path="mdiTextBoxOutline" /> Select all</ContextMenuItem>
                          </ContextMenuContent>
                        </ContextMenuPortal>
                      </ContextMenuRoot>
                    </td>
                  </tr>
                </template>
              </template>
            </tbody>
          </table>
          <p v-else class="none">{{ filter || hideIdle || onlyLong ? 'No session matches.' : 'No other sessions.' }}</p>
        </div>
      </template>
    </div>

    <AppDialog v-if="trendChart" :title="trendChart.title" :width="640" @close="trendId = null">
      <template #icon><Icon :path="mdiChartAreaspline" style="color: var(--accent)" /></template>
      <template #head><span class="pill">{{ name }}</span></template>
      <MonitorChart :title="trendChart.title" :unit="trendChart.unit" :capacity="CAPACITY" :times="times" :series="seriesOf(trendChart)" class="trend-chart" />
      <template #footer>
        <span class="hint">The last {{ chartSpan }}<i class="vsep" />{{ paused ? 'Paused' : `updates every ${interval} s` }}</span>
        <span class="sp" />
        <button class="btn primary" @click="trendId = null">Close</button>
      </template>
    </AppDialog>

    <template #footer>
      <span class="hint">{{ paused ? 'Paused' : `Updates every ${interval} s` }}<i class="vsep" />{{ rowCount }} {{ rowCount === 1 ? 'session' : 'sessions' }}</span>
      <span class="sp" />
      <button class="btn primary" @click="dialogs.monitor = null">Close</button>
    </template>
  </AppDialog>
</template>

<style scoped>
.monitor { height: 640px; min-height: 0; display: flex; flex-direction: column; }
.sp { flex: 1; }
.empty { flex: 1; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px; color: var(--text-3); text-align: center; padding: 0 40px; }

/* the vitals: one row of figures on the side-bar surface; those with a trend are buttons */
/* the big tiles: the figures with a trend, equal slots, an icon in the corner says they open */
.tiles { display: grid; grid-template-columns: repeat(var(--n), minmax(0, 1fr)); flex: none; background: var(--bg-side); border-bottom: 1px solid var(--border); }
.tile { position: relative; display: flex; align-items: center; gap: 14px; min-width: 0; height: 78px; padding: 0 20px; border-right: 1px solid var(--border); text-align: left; color: var(--text); }
.tile:last-child { border-right: 0; }
.tile:hover { background: var(--bg-hover); }
.tile-ic { position: absolute; top: 8px; right: 10px; color: var(--text-3); }
.tile:hover .tile-ic { color: var(--accent); }
/* the plain figures: a quiet row of label and value, nothing to click */
.plain { display: flex; flex-wrap: wrap; flex: none; overflow: hidden; }
/* every cell has the same shape: the name on the left, the value on the right, a hairline after it and under it (the last one is clipped) */
.pf { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex: 1 1 200px; min-width: 0; height: 32px; padding: 0 16px; margin-right: -1px; border-right: 1px solid var(--border); border-bottom: 1px solid var(--border); font-size: 12px; }
.pf .pl { color: var(--text-3); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pf .pv { flex: none; white-space: nowrap; font-variant-numeric: tabular-nums; }
.pf b { font-weight: 600; color: var(--text); }
.pf small { margin-left: 4px; color: var(--text-3); font-size: 11px; }
.pf.warning b { color: var(--warn); }
.pf.critical b { color: var(--danger); }
.trend-chart { height: 300px; padding: 12px 16px 6px; }

.tools { display: flex; align-items: center; gap: 8px; padding: 7px 12px; border-bottom: 1px solid var(--border); flex: none; }
.check { display: inline-flex; align-items: center; gap: 6px; height: 24px; padding: 0 4px; color: var(--text-2); white-space: nowrap; border-radius: var(--radius); }
.check:hover { color: var(--text); }
.pill .dot { width: 7px; height: 7px; border-radius: 50%; background: currentColor; display: inline-block; margin-right: 6px; }
.pill.ok { color: var(--ok); }
.pill.warn { color: var(--warn); }
.pill.unknown { color: var(--text-3); }
.pill.critical { color: var(--danger); }
.find { width: 190px; }
.banner { display: flex; align-items: center; gap: 6px; margin: 0; padding: 7px 14px; color: var(--warn); border-bottom: 1px solid var(--border); flex: none; }

.scroll { flex: 1; min-height: 0; overflow: auto; }
.none { display: flex; align-items: center; justify-content: center; gap: 6px; padding: 28px; margin: 0; color: var(--text-3); text-align: center; }

/* the table: the dialog grid, but proportional text, no cell borders between columns, and rows that open */
.sessions { table-layout: fixed; }
.sessions td { font-family: var(--font); border-right: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.sessions td.q { font-family: var(--mono); color: var(--text-2); }
.sessions th { border-right: 0; }
.sessions th.sort { cursor: default; user-select: none; }
.sessions th.sort:hover { color: var(--text); }
.caret { margin-left: 5px; font-size: 9px; color: var(--text-3); }
.sessions tr.item { cursor: default; }
.sessions tr.item.open td { background: var(--bg-selected); }
.sessions tr.head td { height: 28px; background: var(--th-bg); font-weight: 600; color: var(--text-2); max-width: none; }
.count { margin-left: 8px; font-weight: 400; color: var(--text-3); }
.lead { display: inline-flex; align-items: center; gap: 4px; }
.chev { color: var(--text-3); flex: none; }
.elbow { color: var(--text-3); font-family: var(--mono); }
.good { color: var(--ok); }
.caution { color: var(--warn); }
.quiet { color: var(--text-3); }
.by { color: var(--text-3); font-family: var(--mono); }
.bad { color: var(--danger); }
.dur { display: inline-flex; align-items: center; gap: 8px; }
.dur .t { min-width: 54px; text-align: right; font-family: var(--mono); color: var(--text-2); }
.dur.warning .t { color: var(--warn); font-weight: 600; }
.dur.critical .t { color: var(--danger); font-weight: 600; }
.dur .b { width: 64px; height: 5px; border-radius: 2px; background: var(--border); overflow: hidden; }
.dur .b i { display: block; height: 100%; }

.qc { display: flex; align-items: center; gap: 4px; min-width: 0; }
.qc .txt { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.look { flex: none; color: var(--text-3); }
.look:hover, .look[data-state="open"] { color: var(--text); }
.fq-head { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.popover.fullq { width: 640px; max-width: calc(100vw - 32px); }
.popover.fullq .sql { max-height: 320px; }
.sessions tr.detail > td, .sessions tbody tr.detail:hover > td:not(.g) { height: auto; max-width: none; padding: 14px 18px 16px 36px; background: var(--bg-raised); white-space: normal; border-bottom: 1px solid var(--border-strong); }
/* the opened row: bordered key/value tables (a tinted label column, like a read-only form). The session on the left; its locks and query on the right */
.panel { display: grid; grid-template-columns: 340px minmax(0, 1fr); gap: 18px; }
.panel.solo { grid-template-columns: minmax(0, 1fr); }
.panel.solo .side { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 18px; }
.main { min-width: 0; display: flex; flex-direction: column; gap: 12px; }
.panel h4 { display: flex; align-items: center; height: 22px; margin: 0 0 6px; font-size: 12px; font-weight: 600; color: var(--text-2); }
.panel h4 .btn { height: 22px; font-weight: 400; }
.kv { width: 100%; table-layout: fixed; border: 1px solid var(--border-strong); border-radius: var(--radius); border-collapse: separate; border-spacing: 0; overflow: hidden; align-self: start; }
.sessions .kv th, .sessions .kv td { height: 28px; padding: 0 10px; border-bottom: 1px solid var(--border); font-size: 12px; text-align: left; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.sessions .kv tr:last-child th, .sessions .kv tr:last-child td { border-bottom: 0; }
.sessions .kv th { position: static; width: 124px; font-weight: 400; color: var(--text-3); background: var(--th-bg); border-right: 1px solid var(--border); }
.sessions .kv td { font-family: var(--font); color: var(--text); background: var(--bg-raised); user-select: text; }
.sessions .kv td.mono { font-family: var(--mono); }
.sessions .kv tr:hover td:not(.g) { background: var(--bg-raised); }
.kv .lbl { display: flex; align-items: center; gap: 7px; }
.kv .lbl svg { flex: none; }
.kv tr.hot th, .kv tr.hot td { color: var(--danger); }
.sql { margin: 0; padding: 8px 10px; font: 12px/1.5 var(--mono); color: var(--text-2); background: var(--bg-field); border: 1px solid var(--border); border-radius: var(--radius); white-space: pre-wrap; word-break: break-word; max-height: 160px; overflow: auto; }
</style>
