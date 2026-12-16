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

interface Figure {
  key: string;
  value: string;
  label: string;
  /** Share of a limit in use (0 to 100), drawn as a small meter; null for a plain number. */
  share: number | null;
  warn: boolean;
}

const lowerFirst = (text: string): string => text.charAt(0).toLowerCase() + text.slice(1);

/**
 * The overview, one section per group the engine names. A section has a band with its headline numbers (a connection count and its
 * limit become one "of N used" figure with a meter) and the charts that belong to it.
 */
const sections = computed(() => {
  const limit = current('max_connections');
  const used = metrics.value.find((m) => m.key === 'total' || m.key === 'Threads_connected');
  const meter = used && limit ? used.key : null;
  const groupOfChart = (id: string | null): string => charts.value.find((c) => c.id === id)?.group || 'Overview';

  const names: string[] = [];
  const add = (name: string): void => {
    if (!names.includes(name)) names.push(name);
  };
  charts.value.forEach((c) => add(c.group || 'Overview'));

  const figureOf = (m: MonitorMetric): Figure => {
    const unit = m.chart ? charts.value.find((c) => c.id === m.chart)?.unit ?? '' : m.unit;
    const value = current(m.key);
    const text = value === null ? '—' : number(value) + (unit === 's' ? ' s' : '');
    const full = m.key === meter && value !== null;
    return {
      key: m.key,
      value: full ? number(value) : text,
      label: full ? `of ${number(limit!)} used` : lowerFirst(m.label),
      share: full ? Math.min(100, (value / limit!) * 100) : null,
      warn: value !== null && value > 0 && /waiting|blocked/i.test(m.label),
    };
  };

  const headline = metrics.value.filter((m) => m.headline && !(meter && m.key === 'max_connections'));
  const groupOfMetric = (m: MonitorMetric): string => (m.chart ? groupOfChart(m.chart) : m.group || 'Overview');
  headline.forEach((m) => add(groupOfMetric(m)));

  return names.map((name) => {
    const own = charts.value.filter((c) => (c.group || 'Overview') === name);
    return {
      name,
      figures: headline.filter((m) => groupOfMetric(m) === name).map(figureOf),
      // one, two or three across; four make two rows of two
      columns: own.length === 4 ? 2 : Math.min(3, Math.max(1, own.length)),
      cards: own.map((c) => ({
        chart: c,
        series: metrics.value.filter((m) => m.chart === c.id).map((m) => ({ key: m.key, label: m.label, values: history[m.key] ?? [] })),
      })),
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

// ---- tables ------------------------------------------------------------------------------------------------------------

const pretty = (column: string): string => column.charAt(0).toUpperCase() + column.slice(1).replace(/_/g, ' ');

const shownSessions = computed(() => {
  const q = filter.value.trim().toLowerCase();
  if (!q) return sessions.value.rows;
  return sessions.value.rows.filter((r) => r.some((c) => c !== null && c.toLowerCase().includes(q)));
});

const isQuery = (column: string): boolean => column === 'query' || column.endsWith('_query');

// ---- session timeline --------------------------------------------------------------------------------------------------
// Every session as a bar from the moment its statement started to now, so what has been going on for long stands out.

const WARN_AFTER = 30; // seconds: worth a look
const CRIT_AFTER = 300; // seconds: a problem

type Level = 'ok' | 'warning' | 'critical';
type Kind = 'running' | 'tx' | 'lock' | 'idle';
interface Entry {
  id: string;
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

const sampledAt = ref(Date.now());
const sessionView = ref<'timeline' | 'table'>('timeline');
const spanMinutes = ref<'15' | '60' | '180'>('60');
const oldestFirst = ref(true);
const showIdle = ref(false);

const viewOptions = [
  { value: 'timeline' as const, label: 'Timeline' },
  { value: 'table' as const, label: 'Table' },
];
const spans = [
  { value: '15' as const, label: '15 min' },
  { value: '60' as const, label: '1 h' },
  { value: '180' as const, label: '3 h' },
];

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
const clock = (ms: number, seconds = false): string =>
  new Date(ms).toLocaleTimeString([], seconds ? { hour: '2-digit', minute: '2-digit', second: '2-digit' } : { hour: '2-digit', minute: '2-digit' });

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
    const state = cell(r, iState);
    const query = cell(r, iQuery);
    const secs = Number(cell(r, iSecs)) || 0;
    const blockedBy = blockerOf.get(id) ?? null;
    const asleep = /^(idle|sleep|sleeping)$/i.test(state) || (!state && !query);
    const inTx = /idle in transaction/i.test(state) || (asleep && /^(true|1)$/i.test(cell(r, iUncommitted)));
    const kind: Kind = blockedBy ? 'lock' : inTx ? 'tx' : asleep ? 'idle' : 'running';
    const victims = behind(id);
    const level: Level =
      kind === 'idle' ? 'ok'
        : secs >= CRIT_AFTER || (kind === 'tx' && victims > 0 && secs >= WARN_AFTER) ? 'critical'
          : secs >= WARN_AFTER ? 'warning'
            : 'ok';
    return {
      id, user: cell(r, iUser), state, wait: cell(r, iWait), query, secs, kind, blockedBy, victims, level,
      started: sampledAt.value - secs * 1000,
      text: r.join(' ').toLowerCase(),
    };
  });
});

const windowSecs = computed(() => Number(spanMinutes.value) * 60);

/** Longest first (the oldest start at the top), or the reverse. Quiet idle sessions stay out unless asked for. */
const timeline = computed(() => {
  const q = filter.value.trim().toLowerCase();
  return entries.value
    .filter((e) => (showIdle.value || e.kind !== 'idle') && (!q || e.text.includes(q)))
    .sort((a, b) => (oldestFirst.value ? b.secs - a.secs : a.secs - b.secs));
});

const ticks = computed(() =>
  [0, 1, 2, 3, 4].map((i) => ({
    left: i * 25,
    label: i === 4 ? 'now' : clock(sampledAt.value - (windowSecs.value * 1000 * (4 - i)) / 4),
  })));

/** Where the "critical" limit falls on the time axis. */
const limitAt = computed(() => Math.max(0, 100 - (CRIT_AFTER / windowSecs.value) * 100));

const barWidth = (e: Entry): number => (Math.min(e.secs, windowSecs.value) / windowSecs.value) * 100;
const barStyle = (e: Entry): Record<string, string> => ({ left: `${100 - barWidth(e)}%`, width: `${barWidth(e)}%` });
const barNote = (e: Entry): string => (e.blockedBy ? `blocked by ${e.blockedBy}` : e.wait);
const kindText = (e: Entry): string => (e.kind === 'lock' ? 'waiting for lock' : e.state || (e.kind === 'idle' ? 'idle' : 'running'));

/** How bad a wait is, as a class for its cell in the lock list. */
const waitLevel = (column: string, value: string | null): string => {
  if (column !== 'waiting_seconds' || value === null) return '';
  const s = Number(value);
  return s >= CRIT_AFTER ? 'crit' : s >= WARN_AFTER ? 'caution' : '';
};

/** The figures above the lock list: how many wait, behind how many, for how long. */
const lockFigures = computed(() => {
  const l = locks.value;
  const iBlocker = col(l, 'blocking_pid', 'blocking_id');
  const iSecs = col(l, 'waiting_seconds');
  const waiting = new Set(l.rows.map((r) => r[0])).size;
  const blockers = iBlocker < 0 ? 0 : new Set(l.rows.map((r) => r[iBlocker])).size;
  const longest = iSecs < 0 ? 0 : Math.max(0, ...l.rows.map((r) => Number(r[iSecs] ?? 0)));
  const level = (s: number): Level => (s >= CRIT_AFTER ? 'critical' : s >= WARN_AFTER ? 'warning' : 'ok');
  return [
    { key: 'waiting', text: String(waiting), label: waiting === 1 ? 'session waiting' : 'sessions waiting', level: (waiting ? 'warning' : 'ok') as Level },
    { key: 'blockers', text: String(blockers), label: blockers === 1 ? 'session blocking' : 'sessions blocking', level: 'ok' as Level },
    { key: 'longest', text: longest ? span(longest) : '—', label: 'longest wait', level: level(longest) },
  ];
});

/** The figures to read first: the oldest of each kind of trouble. */
const kpis = computed(() => {
  const all = entries.value;
  const longest = (list: Entry[]): Entry | undefined => list.reduce<Entry | undefined>((m, e) => (!m || e.secs > m.secs ? e : m), undefined);
  const level = (e?: Entry): Level => (!e ? 'ok' : e.secs >= CRIT_AFTER ? 'critical' : e.secs >= WARN_AFTER ? 'warning' : 'ok');
  const tx = longest(all.filter((e) => e.kind === 'tx'));
  const query = longest(all.filter((e) => e.kind === 'running'));
  const wait = longest(all.filter((e) => e.kind === 'lock'));
  const over = all.filter((e) => e.kind !== 'idle' && e.secs >= CRIT_AFTER).length;
  const since = (e: Entry): string => `session ${e.id}, since ${clock(e.started, true)}`;
  return [
    { key: 'tx', label: 'Oldest open transaction', text: tx ? span(tx.secs) : '—', sub: tx ? since(tx) : 'none open', level: level(tx) },
    { key: 'query', label: 'Longest running query', text: query ? span(query.secs) : '—', sub: query ? since(query) : 'nothing running', level: level(query) },
    { key: 'wait', label: 'Longest lock wait', text: wait ? span(wait.secs) : '—', sub: wait ? `session ${wait.id}, behind ${wait.blockedBy}` : 'nobody waiting', level: level(wait) },
    { key: 'over', label: `Sessions over ${span(CRIT_AFTER)}`, text: String(over), sub: `${all.filter((e) => e.kind !== 'idle' && e.secs >= WARN_AFTER).length} over ${span(WARN_AFTER)}`, level: (over ? 'warning' : 'ok') as Level },
  ];
});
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

          <!-- overview: one section per group, a band with its numbers over its charts -->
          <div v-show="tab === 'overview'" class="overview">
            <section v-for="s in sections" :key="s.name" class="sec">
              <div class="band">
                <h3>{{ s.name }}</h3>
                <span class="sp" />
                <template v-for="f in s.figures" :key="f.key">
                  <span class="fig" :class="{ warn: f.warn }"><b class="mono">{{ f.value }}</b>{{ f.label }}</span>
                  <span v-if="f.share !== null" class="mini"><i :style="{ width: f.share + '%' }" /></span>
                </template>
              </div>
              <div class="cgrid" :class="'c' + s.columns">
                <MonitorChart v-for="c in s.cards" :key="c.chart.id" class="cell" :title="c.chart.title" :unit="c.chart.unit" :capacity="CAPACITY" :times="times" :series="c.series" />
              </div>
            </section>
          </div>

          <!-- sessions -->
          <div v-show="tab === 'sessions'" class="sessions">
            <p v-if="sessions.note" class="note selectable"><Icon :path="mdiAlertOutline" :size="14" /> {{ sessions.note }}</p>
            <template v-else>
              <!-- the oldest of each kind of trouble -->
              <div class="band">
                <h3>Longest running</h3>
                <span class="sp" />
                <span v-for="k in kpis" :key="k.key" class="fig" :class="k.level" :title="k.sub"><b class="mono">{{ k.text }}</b>{{ k.label }}</span>
              </div>
              <div class="tools">
                <Seg v-model="sessionView" :options="viewOptions" />
                <template v-if="sessionView === 'timeline'">
                  <span class="hint">Window</span>
                  <Seg v-model="spanMinutes" :options="spans" />
                  <button class="btn sm" :title="'Ordered by when the statement started'" @click="oldestFirst = !oldestFirst">{{ oldestFirst ? 'Oldest first' : 'Newest first' }}</button>
                  <button class="btn sm" :class="{ toggled: showIdle }" @click="showIdle = !showIdle">Idle sessions</button>
                  <span class="sp" />
                  <span class="legend hint">
                    <span><i class="sw running" />running</span>
                    <span><i class="sw tx" />idle in transaction</span>
                    <span><i class="sw lock" />waiting for a lock</span>
                    <span><i class="sw limit" />over {{ span(CRIT_AFTER) }}</span>
                  </span>
                </template>
              </div>

              <div v-if="sessionView === 'timeline'" class="scroll">
                <p v-if="!timeline.length" class="none">{{ filter ? 'No session matches.' : 'No active sessions.' }}</p>
                <div v-else class="tl">
                  <div class="hd">Session</div>
                  <div class="hd axis"><i v-for="t in ticks" :key="t.left" :style="{ left: t.left + '%' }">{{ t.label }}</i></div>
                  <div class="hd r">Running</div>
                  <template v-for="e in timeline" :key="e.id">
                    <div class="lab" :title="e.query">
                      <div class="t">
                        <b class="mono">{{ e.id }}</b> <span class="tg" :class="e.kind">{{ kindText(e) }}</span><span v-if="e.victims" class="tg lock">blocks {{ e.victims }}</span>
                        <div>{{ e.user }}<template v-if="e.query"> · {{ e.query }}</template></div>
                      </div>
                    </div>
                    <div class="trk">
                      <span class="limit" :style="{ left: limitAt + '%' }" />
                      <span class="bar" :class="[e.kind, { clip: e.secs > windowSecs }]" :style="barStyle(e)">
                        <span v-if="barNote(e)" class="n" :class="{ in: barWidth(e) >= 14 }">{{ barNote(e) }}</span>
                      </span>
                    </div>
                    <div class="d" :class="e.level">{{ span(e.secs) }}</div>
                  </template>
                </div>
              </div>

              <div v-else class="scroll">
                <table v-if="shownSessions.length" class="dgrid trunc">
                  <thead><tr><th class="g">#</th><th v-for="c in sessions.columns" :key="c">{{ pretty(c) }}</th></tr></thead>
                  <tbody>
                    <tr v-for="(r, i) in shownSessions" :key="i">
                      <td class="g">{{ i + 1 }}</td>
                      <td v-for="(c, k) in r" :key="k" :class="{ q: isQuery(sessions.columns[k]), mono: isQuery(sessions.columns[k]) }" :title="c ?? ''">{{ c ?? '' }}</td>
                    </tr>
                  </tbody>
                </table>
                <p v-else class="none">{{ filter ? 'No session matches.' : 'No other sessions.' }}</p>
              </div>
            </template>
          </div>

          <!-- locks: who waits for whom -->
          <div v-show="tab === 'locks'" class="sessions">
            <p v-if="locks.note" class="note selectable"><Icon :path="mdiAlertOutline" :size="14" /> {{ locks.note }}</p>
            <template v-else>
              <div class="band">
                <h3>Lock waits</h3>
                <span class="sp" />
                <span v-for="k in lockFigures" :key="k.key" class="fig" :class="k.level"><b class="mono">{{ k.text }}</b>{{ k.label }}</span>
              </div>
              <div class="scroll">
                <table v-if="locks.rows.length" class="dgrid trunc">
                  <thead><tr><th class="g">#</th><th v-for="c in locks.columns" :key="c">{{ pretty(c) }}</th></tr></thead>
                  <tbody>
                    <tr v-for="(r, i) in locks.rows" :key="i">
                      <td class="g">{{ i + 1 }}</td>
                      <td v-for="(c, k) in r" :key="k" :class="[{ q: isQuery(locks.columns[k]), mono: isQuery(locks.columns[k]) }, waitLevel(locks.columns[k], c)]" :title="c ?? ''">{{ c ?? '' }}</td>
                    </tr>
                  </tbody>
                </table>
                <p v-else class="none">Nothing is blocked.</p>
              </div>
            </template>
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
/* sections: a band with the name and the numbers that belong to it (the same band heads the sessions and locks views), then the content */
.overview { flex: 1; min-height: 0; overflow: auto; }
.sec { border-bottom: 1px solid var(--border-strong); }
.sec:last-child { border-bottom: 0; }
.band { display: flex; align-items: center; gap: 12px; min-height: 30px; padding: 0 14px; background: var(--bg-side); border-bottom: 1px solid var(--border); flex: none; }
.sec + .sec .band { border-top: 0; }
.band h3 { margin: 0; font-size: 11px; font-weight: 650; letter-spacing: 0.08em; text-transform: uppercase; color: var(--text-2); white-space: nowrap; }
.fig { display: inline-flex; align-items: baseline; gap: 6px; white-space: nowrap; font-size: 12px; color: var(--text-2); }
.fig b { font-size: 13px; font-weight: 600; color: var(--text); }
.fig.warn, .fig.warning, .fig.warn b, .fig.warning b { color: var(--warn); }
.fig.critical, .fig.critical b { color: var(--danger); }
.mini { width: 90px; height: 6px; border-radius: 3px; background: var(--border); overflow: hidden; flex: none; }
.mini i { display: block; height: 100%; background: var(--accent); }
/* charts share hairlines; a last chart that would sit alone fills the row */
.cgrid { display: grid; gap: 1px; background: var(--border); }
.cgrid.c1 { grid-template-columns: minmax(0, 1fr); }
.cgrid.c2 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.cgrid.c3 { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.cell { height: 176px; padding: 10px 14px 4px; background: var(--bg-raised); }
.c2 .cell:last-child:nth-child(odd) { grid-column: 1 / -1; }
.c3 .cell:last-child:nth-child(3n + 1) { grid-column: 1 / -1; }
.c3 .cell:last-child:nth-child(3n + 2) { grid-column: span 2; }
.sessions { flex: 1; min-height: 0; display: flex; flex-direction: column; }
.tools { display: flex; align-items: center; gap: 10px; padding: 7px 12px; border-bottom: 1px solid var(--border); flex-wrap: wrap; }
.dgrid td.crit { color: var(--danger); font-weight: 600; }
.dgrid td.caution { color: var(--warn); font-weight: 600; }
.btn.toggled { background: var(--bg-selected); border-color: var(--accent); }
.legend { display: flex; gap: 14px; align-items: center; }
.legend span { display: inline-flex; align-items: center; gap: 5px; white-space: nowrap; }
.sw { display: inline-block; width: 16px; height: 8px; border-radius: 2px; }
.sw.running { background: var(--accent); }
.sw.tx { background: var(--warn); }
.sw.lock { background: repeating-linear-gradient(135deg, var(--danger) 0 4px, color-mix(in srgb, var(--danger) 50%, var(--bg-raised)) 4px 8px); }
.sw.limit { width: 0; height: 10px; border-radius: 0; border-left: 1px dashed var(--danger); }
/* the timeline: session, the time axis with one bar per session, how long it has been going */
.tl { display: grid; grid-template-columns: 260px minmax(380px, 1fr) 84px; min-width: 760px; }
.hd { position: sticky; top: 0; z-index: 3; box-sizing: border-box; height: 29px; line-height: 16px; background: var(--th-bg); border-bottom: 1px solid var(--border-strong); padding: 6px 10px; font-size: 11px; color: var(--text-3); text-transform: uppercase; letter-spacing: 0.05em; }
.hd.r { text-align: right; }
.axis { padding: 0; }
.axis i { position: absolute; top: 7px; transform: translateX(-50%); font: normal 11px var(--mono); color: var(--text-3); white-space: nowrap; text-transform: none; letter-spacing: 0; }
.axis i:first-child { transform: none; margin-left: 6px; }
.axis i:last-child { transform: translateX(-100%); margin-left: -6px; }
.lab { display: flex; gap: 8px; align-items: center; padding: 5px 10px; min-width: 0; border-bottom: 1px solid var(--border); }
.lab .t { min-width: 0; flex: 1; }
.lab .t > div { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; color: var(--text-3); font-size: 11.5px; }
.tg { margin-left: 4px; font-size: 10.5px; padding: 0 5px; border-radius: 3px; white-space: nowrap; background: var(--bg-hover); color: var(--text-3); }
.tg.running { background: var(--accent-tint-strong); color: var(--accent); }
.tg.tx { background: color-mix(in srgb, var(--warn) 18%, var(--bg-raised)); color: var(--warn); }
.tg.lock { background: color-mix(in srgb, var(--danger) 16%, var(--bg-raised)); color: var(--danger); }
.trk { position: relative; min-height: 36px; border-bottom: 1px solid var(--border); border-left: 1px solid var(--border); background-image: linear-gradient(to right, var(--border) 1px, transparent 1px); background-size: 25% 100%; }
.trk > .limit { position: absolute; top: 0; bottom: 0; border-left: 1px dashed var(--danger); opacity: 0.7; pointer-events: none; }
.bar { --c: var(--accent); position: absolute; top: 11px; height: 14px; min-width: 3px; border-radius: 3px; background: var(--c); }
.bar.idle { --c: var(--border-strong); }
.bar.tx { --c: var(--warn); }
.bar.lock { --c: var(--danger); background: repeating-linear-gradient(135deg, var(--danger) 0 5px, color-mix(in srgb, var(--danger) 55%, var(--bg-raised)) 5px 10px); }
.bar.clip { border-top-left-radius: 0; border-bottom-left-radius: 0; }
.bar.clip::before { content: ''; position: absolute; left: -6px; top: 0; border: 7px solid transparent; border-left: 0; border-right-color: var(--c); }
.bar .n { position: absolute; right: calc(100% + 6px); top: -1px; font-size: 11px; color: var(--text-2); white-space: nowrap; }
.bar .n.in { right: auto; left: 6px; color: #fff; text-shadow: 0 0 2px rgba(0, 0, 0, 0.55); }
.d { display: flex; align-items: center; justify-content: flex-end; padding: 5px 10px; border-bottom: 1px solid var(--border); font: 12px var(--mono); }
.d.critical { color: var(--danger); font-weight: 600; }
.d.warning { color: var(--warn); font-weight: 600; }
.none, .note { padding: 28px; text-align: center; color: var(--text-3); margin: 0; }
.note { display: flex; align-items: center; justify-content: center; gap: 6px; color: var(--warn); }
</style>
