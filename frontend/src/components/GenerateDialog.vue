<script setup lang="ts">
import { mdiClose, mdiPlus, mdiDiceMultipleOutline } from '@mdi/js';
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { api, events, type GenColumn, type GenFinished, type GenPreview, type GenRequest, type GenRule } from '../api';
import { app, dialogs, infoOf, openTable } from '../store';
import { confirm, errorText, fail, toast } from '../ui';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';
import Pick from './Pick.vue';

// Fills one table with generated rows: choose a generator per column, watch the run, then query the table or take the rows out.

/** As many rows as Java sends (GeneratorService). */
const PREVIEW_ROWS = 6;

const state = dialogs.generate!;
const tableName = state.container ? `${state.container}.${state.table}` : state.table;

const phase = ref<'setup' | 'running' | 'done'>('setup');
const columns = ref<GenColumn[]>([]);
const loading = ref(true);
const rowCount = ref(0);
const rules = ref<Record<string, GenRule>>({});
const selected = ref('');
const rowsText = ref('100,000');
const batchText = ref('1,000');
const seedText = ref('42');
const preview = ref<GenPreview | null>(null);
const problem = ref('');
const previewing = ref(false);
/** Set when reading the preview takes long enough to be worth a placeholder, so a quick answer does not flash one. */
const slow = ref(false);
const testing = ref(false);
const testResult = ref<{ ok: boolean; text: string } | null>(null);

const column = computed(() => columns.value.find((c) => c.name === selected.value) ?? null);
const rule = computed(() => rules.value[selected.value]);

const digits = (text: string): number => {
  const clean = text.replace(/[,\s_.]/g, '');
  return /^\d+$/.test(clean) ? Number(clean) : NaN;
};
const rows = computed(() => digits(rowsText.value));
const count = (n: number): string => n.toLocaleString('en-US');
const presets = [
  { value: '10000', label: '10k' },
  { value: '100000', label: '100k' },
  { value: '1000000', label: '1M' },
  { value: '10000000', label: '10M' },
];

const SPREADS = [{ value: 'even', label: 'Even' }, { value: 'skewed', label: 'Skewed' }, { value: 'heavy', label: 'Heavily skewed' }];
const HASHES = [{ value: 'md5', label: 'MD5' }, { value: 'sha1', label: 'SHA-1' }, { value: 'sha256', label: 'SHA-256' }, { value: 'sha512', label: 'SHA-512' }];
const ORDERS = [{ value: 'random', label: 'Random' }, { value: 'ordered', label: 'In order' }];

// ---- generators ---------------------------------------------------------------------------------------------------

const LABELS: Record<string, string> = {
  database: 'Left to the database', null: 'Always NULL', fk: 'Existing keys', sequence: 'Sequence', integer: 'Whole number',
  decimal: 'Decimal number', boolean: 'True or false', date: 'Date in a range', time: 'Time of day', list: 'Weighted list',
  words: 'Words', name: 'Full name', firstName: 'First name', lastName: 'Last name', email: 'Email address', city: 'City',
  country: 'Country', phone: 'Phone number', uuid: 'UUID', hash: 'Hash', text: 'Random letters', json: 'JSON object', constant: 'Same value',
};
const HINTS: Record<string, string> = {
  database: 'The column is not sent in the insert, so the database fills it.',
  fk: 'Uses keys that already exist. A skewed spread gives a few parent rows most of the new ones.',
  sequence: 'Continues after what the table holds and never repeats.',
  integer: 'A skewed spread makes low numbers far more common.',
  decimal: 'Stays within the precision of the column.',
  list: 'Weights decide how selective a filter on this column is, which changes whether an index gets used.',
  hash: 'Hex digest of random bytes, like a stored password hash or a checksum. Not the hash of anything real. MD5 is 32 characters, SHA-1 40, SHA-256 64, SHA-512 128.',
  date: 'In order gives newer rows later dates, like a log. Random scatters them across the table.',
};

function defaults(kind: string): Record<string, string> {
  const day = (yearsAgo: number): string => {
    const d = new Date();
    d.setFullYear(d.getFullYear() - yearsAgo);
    return d.toISOString().slice(0, 10);
  };
  switch (kind) {
    case 'integer': return { min: '0', max: '1000', spread: 'even' };
    case 'decimal': return { min: '0', max: '1000' };
    case 'boolean': return { truePercent: '50' };
    case 'date': return { from: day(2), to: day(0), order: 'random' };
    case 'fk': return { spread: 'even' };
    case 'sequence': return column.value && /int|serial|number/i.test(column.value.type) ? { start: '' } : { pattern: '{n}' };
    case 'list': return { values: '1\t' };
    case 'words': return { min: '1', max: '3' };
    case 'hash': return { algorithm: 'sha256' };
    case 'constant': return { value: '' };
    default: return {};
  }
}

const kindLabels = computed(() => column.value?.kinds.map((k) => LABELS[k] ?? k) ?? []);

function chooseKind(label: string): void {
  const kind = column.value?.kinds.find((k) => (LABELS[k] ?? k) === label);
  if (!kind || !column.value || kind === rule.value.kind) return;
  // going back to the suggested generator brings its suggested settings back
  const suggested = column.value.rule;
  const options = kind === suggested.kind ? { ...suggested.options } : defaults(kind);
  const nullPercent = kind === 'null' || kind === 'database' ? 0 : rule.value.nullPercent;
  rules.value[selected.value] = { kind, options, nullPercent };
}

function setNulls(text: string): void {
  rule.value.nullPercent = Math.max(0, Math.min(100, Math.round(Number(text) || 0)));
}

const nullable = computed(() => !!column.value && !column.value.notNull && !['null', 'database'].includes(rule.value?.kind ?? ''));

// the weighted list is kept as the text the backend reads: one "weight<tab>value" per line
const listRows = computed(() => (rule.value?.options.values ?? '').split('\n').filter((l) => l.includes('\t')).map((line) => {
  const tab = line.indexOf('\t');
  return { weight: line.slice(0, tab), value: line.slice(tab + 1) };
}));
const weightSum = computed(() => listRows.value.reduce((n, r) => n + (Number(r.weight) || 0), 0));
function writeList(list: { weight: string; value: string }[]): void {
  rule.value.options.values = list.map((r) => `${r.weight}\t${r.value.replace(/[\t\n]/g, ' ')}`).join('\n');
}
function editList(index: number, key: 'weight' | 'value', text: string): void {
  writeList(listRows.value.map((r, i) => (i === index ? { ...r, [key]: text } : r)));
}

function summary(c: GenColumn): string {
  const r = rules.value[c.name];
  const o = r.options;
  switch (r.kind) {
    case 'fk': return `Keys of ${c.references?.split('.').slice(0, -1).join('.') ?? 'the parent'}`;
    case 'integer':
    case 'decimal': return `Number ${o.min ?? ''} to ${o.max ?? ''}`;
    case 'date': return `Date ${o.from ?? ''} to ${o.to ?? ''}`;
    case 'sequence': return o.pattern ? `Sequence ${o.pattern}` : 'Sequence';
    case 'list': return `List of ${(o.values ?? '').split('\n').filter(Boolean).length}`;
    case 'words': return `Words, ${o.min} to ${o.max}`;
    case 'hash': return (o.algorithm || 'sha256').toUpperCase() + ' hash';
    case 'constant': return `Always "${o.value ?? ''}"`;
    default: return LABELS[r.kind] ?? r.kind;
  }
}

// ---- loading and preview ------------------------------------------------------------------------------------------

const settingsProblem = computed(() => {
  if (!(rows.value >= 1 && rows.value <= 100_000_000)) return 'Rows to add must be between 1 and 100,000,000.';
  const batch = digits(batchText.value);
  if (!(batch >= 1 && batch <= 50_000)) return 'Batch size must be between 1 and 50,000.';
  if (!/^-?\d{1,15}$/.test(seedText.value.trim())) return 'Seed must be a whole number.';
  return '';
});

function request(): GenRequest {
  return {
    connectionId: state.connectionId, container: state.container, table: state.table,
    rows: rows.value, batch: digits(batchText.value), seed: Number(seedText.value),
    rules: JSON.parse(JSON.stringify(rules.value)) as Record<string, GenRule>,
  };
}

let previewTimer: ReturnType<typeof setTimeout> | undefined;
let slowTimer: ReturnType<typeof setTimeout> | undefined;
let previewSeq = 0;

async function loadPreview(): Promise<void> {
  const seq = ++previewSeq;
  clearTimeout(slowTimer);
  slowTimer = setTimeout(() => (slow.value = true), 150);
  try {
    const fresh = await api.generatePreview(request());
    if (seq !== previewSeq) return;
    preview.value = fresh;
    problem.value = '';
  } catch (e) {
    if (seq !== previewSeq) return;
    preview.value = null;
    problem.value = errorText(e);
  }
  clearTimeout(slowTimer);
  slow.value = false;
  previewing.value = false;
}

/** The placeholder shows while there is nothing to look at yet, or while a slow read replaces what is there. */
const skeleton = computed(() => previewing.value && (!preview.value || slow.value));
const skeletonColumns = computed(() => preview.value?.columns ?? columns.value.filter((c) => rules.value[c.name]?.kind !== 'database').map((c) => c.name));

/** Any change makes the preview stale; it is read again once the typing pauses. */
function refresh(): void {
  if (loading.value) return;
  clearTimeout(previewTimer);
  clearTimeout(slowTimer);
  slow.value = false;
  previewSeq++;
  testResult.value = null;
  if (settingsProblem.value) {
    previewing.value = false;
    problem.value = settingsProblem.value;
    return;
  }
  previewing.value = true;
  previewTimer = setTimeout(() => void loadPreview(), 400);
}

watch([rules, rowsText, batchText, seedText], refresh, { deep: true });

async function load(): Promise<void> {
  loading.value = true;
  try {
    const description = await api.generateDescribe(state.connectionId, state.container, state.table);
    columns.value = description.columns;
    rowCount.value = description.rowCount;
    rules.value = Object.fromEntries(description.columns.map((c) => [c.name, { ...c.rule, options: { ...c.rule.options } }]));
    selected.value = (description.columns.find((c) => c.rule.kind !== 'database') ?? description.columns[0])?.name ?? '';
    loading.value = false;
    refresh();
  } catch (e) {
    fail('Could not read the table', e);
    dialogs.generate = null;
  }
}

const size = computed(() => {
  if (!preview.value || !(rows.value > 0)) return '';
  const mb = (preview.value.bytesPerRow * rows.value) / 1e6;
  return `About ${mb >= 1000 ? `${(mb / 1000).toFixed(1)} GB` : mb >= 1 ? `${Math.round(mb)} MB` : 'under 1 MB'} of table data, before indexes`;
});

const ready = computed(() => !loading.value && !previewing.value && !problem.value && !testing.value);

async function test(): Promise<void> {
  testing.value = true;
  testResult.value = null;
  try {
    const result = await api.generateTest(request());
    testResult.value = { ok: true, text: `${result.rows} test rows were accepted and rolled back.` };
  } catch (e) {
    testResult.value = { ok: false, text: errorText(e) };
  } finally {
    testing.value = false;
  }
}

// ---- running ------------------------------------------------------------------------------------------------------

let jobId = '';
const target = ref(0);
const inserted = ref(0);
const elapsed = ref(0);
const stopping = ref(false);
const result = ref<GenFinished | null>(null);
const removing = ref(false);
const removed = ref<number | null>(null);
let startedAt = 0;
let clock: ReturnType<typeof setInterval> | undefined;

async function start(): Promise<void> {
  const info = infoOf(state.connectionId);
  const asked = request();
  const where = info ? `"${info.name}" (${info.target})` : 'this connection';
  if (!(await confirm('Add generated rows?', `${count(asked.rows)} rows will be written to ${tableName} on ${where}.`, 'Generate'))) return;
  jobId = `g${Date.now().toString(36)}${Math.random().toString(36).slice(2, 8)}`;
  target.value = asked.rows;
  inserted.value = 0;
  elapsed.value = 0;
  stopping.value = false;
  result.value = null;
  removed.value = null;
  startedAt = Date.now();
  clock = setInterval(() => (elapsed.value = Date.now() - startedAt), 500);
  phase.value = 'running';
  dialogs.generate!.running = true;
  try {
    await api.generateRun(jobId, asked);
  } catch (e) {
    ended();
    phase.value = 'setup';
    fail('Could not start', e);
  }
}

function ended(): void {
  clearInterval(clock);
  if (dialogs.generate) dialogs.generate.running = false;
}

async function stop(): Promise<void> {
  stopping.value = true;
  await api.generateCancel(jobId).catch((e) => fail('Could not stop', e));
}

const rate = computed(() => (elapsed.value > 0 ? Math.round((inserted.value * 1000) / elapsed.value) : 0));
const clockText = (millis: number): string => `${Math.floor(millis / 60_000)}:${String(Math.floor(millis / 1000) % 60).padStart(2, '0')}`;
const remaining = computed(() => (rate.value > 0 ? clockText(((target.value - inserted.value) / rate.value) * 1000) : '…'));
const percent = computed(() => (target.value ? Math.min(100, Math.floor((inserted.value / target.value) * 100)) : 0));

const outcome = computed(() => {
  const r = result.value;
  if (!r) return '';
  const took = r.millis < 1000 ? `${r.millis} ms` : r.millis < 60_000 ? `${(r.millis / 1000).toFixed(1)} s` : clockText(r.millis);
  const added = `${count(r.inserted)} ${r.inserted === 1 ? 'row' : 'rows'} added in ${took}.`;
  if (r.status === 'failed') return r.inserted ? `${added} Then it failed: ${r.error}` : `No rows were added: ${r.error}`;
  const statistics = r.statistics ? ' Table statistics refreshed, so query plans reflect the new size.'
    : r.inserted ? ' The table statistics could not be refreshed.' : '';
  return (r.status === 'stopped' ? `Stopped. ${added}` : added) + statistics;
});

async function removeRows(): Promise<void> {
  const range = result.value?.range;
  if (!range) return;
  const span = range.from === undefined ? `up to ${range.upTo}` : `above ${range.from} and up to ${range.upTo}`;
  if (!(await confirm('Remove these rows?', `Every row of ${tableName} with ${range.column} ${span} is deleted, including any added by others in that range.`, 'Remove rows', true))) return;
  removing.value = true;
  try {
    removed.value = (await api.generateRemoveRows(jobId)).deleted;
    toast('ok', 'Rows removed', `${count(removed.value)} deleted from ${state.table}`);
  } catch (e) {
    fail('Could not remove the rows', e);
  } finally {
    removing.value = false;
  }
}

/** Back to the settings, reading the table again: it has changed. */
function again(): void {
  void api.generateForget(jobId).catch(() => undefined);
  phase.value = 'setup';
  void load();
}

function close(): void {
  if (phase.value === 'running') return;
  if (jobId) void api.generateForget(jobId).catch(() => undefined);
  dialogs.generate = null;
}

async function query(): Promise<void> {
  const session = app.sessions[state.connectionId];
  close();
  if (session) await openTable(session, state.container, state.table);
}

const unsubscribe: (() => void)[] = [];
onMounted(() => {
  unsubscribe.push(
    events.onGenerateProgress((e) => {
      if (e.jobId !== jobId) return;
      inserted.value = e.inserted;
      elapsed.value = e.millis;
      startedAt = Date.now() - e.millis;
    }),
    events.onGenerateFinished((e) => {
      if (e.jobId !== jobId) return;
      ended();
      inserted.value = e.inserted;
      result.value = e;
      phase.value = 'done';
    }),
  );
  void load();
});
onBeforeUnmount(() => {
  clearTimeout(previewTimer);
  clearTimeout(slowTimer);
  clearInterval(clock);
  unsubscribe.forEach((off) => off());
});

const title = computed(() => (phase.value === 'setup' ? 'Generate data' : phase.value === 'running' ? 'Generating rows'
  : result.value?.status === 'failed' ? 'Generating failed' : result.value?.status === 'stopped' ? 'Stopped' : 'Rows added'));
</script>

<template>
  <AppDialog :title="title" :width="phase === 'setup' ? 1000 : 600" :closable="phase !== 'running'" flush @close="close">
    <template #icon><Icon :path="mdiDiceMultipleOutline" style="color: var(--accent)" /></template>
    <template #head>
      <span class="pill">{{ infoOf(state.connectionId)?.name }}</span>
      <span class="pill">{{ tableName }}</span>
    </template>

    <!-- the same boxes as the loaded dialog, at the same heights, so nothing moves when the table has been read -->
    <div v-if="phase === 'setup' && loading" class="loading" aria-busy="true" aria-label="Reading the table">
      <div class="top">
        <div class="field" style="width: 150px"><span class="label">Rows to add</span><span class="bar tall" /></div>
        <div class="choices"><span v-for="n in 4" :key="n" class="bar tall" style="width: 58px" /></div>
        <span class="sp" />
        <div class="field" style="width: 110px"><span class="label">Batch size</span><span class="bar tall" /></div>
        <div class="field" style="width: 110px"><span class="label">Seed</span><span class="bar tall" /></div>
      </div>
      <div class="split">
        <div class="cols">
          <table class="dgrid trunc static skeleton">
            <thead><tr><th>Column</th><th>Type</th><th>Generator</th><th class="num">Empty</th></tr></thead>
            <tbody>
              <tr v-for="n in 9" :key="n">
                <td v-for="i in 4" :key="i"><span class="bar" :style="{ width: 40 + ((n * 17 + i * 29) % 50) + '%', animationDelay: ((n + i) % 3) * 0.1 + 's' }" /></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="panel">
          <span class="bar tall" style="width: 50%" />
          <div class="field"><span class="label">Generator</span><span class="bar tall" /></div>
          <div class="field"><span class="label">Options</span><span class="bar tall" /></div>
          <div class="field"><span class="bar tall" /></div>
        </div>
      </div>
      <div class="sub">Preview of the first rows</div>
      <div class="preview">
        <table class="dgrid trunc static skeleton">
          <thead><tr><th v-for="n in 4" :key="n">&nbsp;</th></tr></thead>
          <tbody>
            <tr v-for="n in PREVIEW_ROWS" :key="n">
              <td v-for="i in 4" :key="i"><span class="bar" :style="{ width: 40 + ((n * 17 + i * 29) % 50) + '%', animationDelay: ((n + i) % 3) * 0.1 + 's' }" /></td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <template v-else-if="phase === 'setup'">
      <div class="top">
        <label class="field" style="width: 150px"><span class="label">Rows to add</span><input v-model="rowsText" class="input mono" inputmode="numeric" autofocus /></label>
        <div class="choices">
          <button v-for="p in presets" :key="p.value" class="btn" :class="{ on: String(rows) === p.value }" :aria-pressed="String(rows) === p.value" @click="rowsText = count(Number(p.value))">{{ p.label }}</button>
        </div>
        <span class="hint now">{{ count(rowCount) }} rows now</span>
        <span class="sp" />
        <label class="field" style="width: 110px" title="Rows written between two commits"><span class="label">Batch size</span><input v-model="batchText" class="input mono" inputmode="numeric" /></label>
        <label class="field" style="width: 110px" title="The same seed on the same table gives the same rows"><span class="label">Seed</span><input v-model="seedText" class="input mono" inputmode="numeric" /></label>
      </div>

      <div class="split">
        <div class="cols">
          <table class="dgrid trunc">
            <thead><tr><th>Column</th><th>Type</th><th>Generator</th><th class="num">Empty</th></tr></thead>
            <tbody>
              <tr v-for="c in columns" :key="c.name" class="pick" :class="{ on: c.name === selected }" tabindex="0" @click="selected = c.name"
                @keydown.enter.prevent="selected = c.name" @keydown.space.prevent="selected = c.name">
                <td :title="c.name">{{ c.name }}<span v-if="c.primaryKey" class="badge">PK</span><span v-if="c.references" class="badge">FK</span><span v-if="c.unique && !c.primaryKey" class="badge">UQ</span></td>
                <td class="no" :title="c.type">{{ c.type }}</td>
                <td class="gen" :title="summary(c)">{{ summary(c) }}</td>
                <td class="num">{{ c.notNull || rules[c.name].kind === 'database' ? '' : rules[c.name].kind === 'null' ? '100%' : `${rules[c.name].nullPercent}%` }}</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="column && rule" class="panel">
          <h3>{{ column.name }}</h3>
          <div class="field">
            <span class="label">Generator</span>
            <Pick :model-value="LABELS[rule.kind] ?? rule.kind" :options="kindLabels" :disabled="column.kinds.length < 2" @update:model-value="chooseKind" />
          </div>
          <span v-if="column.references && rule.kind === 'fk'" class="hint">References {{ column.references }}</span>

          <div v-if="rule.kind === 'integer' || rule.kind === 'decimal' || rule.kind === 'words'" class="row">
            <label class="field"><span class="label">{{ rule.kind === 'words' ? 'At least' : 'From' }}</span><input v-model="rule.options.min" class="input mono" /></label>
            <label class="field"><span class="label">{{ rule.kind === 'words' ? 'At most' : 'To' }}</span><input v-model="rule.options.max" class="input mono" /></label>
          </div>
          <div v-if="rule.kind === 'integer' || rule.kind === 'fk'" class="field">
            <span class="label">Spread</span>
            <div class="choices">
              <button v-for="o in SPREADS" :key="o.value" class="btn sm" :class="{ on: (rule.options.spread || 'even') === o.value }" :aria-pressed="(rule.options.spread || 'even') === o.value" @click="rule.options.spread = o.value">{{ o.label }}</button>
            </div>
          </div>
          <template v-if="rule.kind === 'date'">
            <div class="row">
              <label class="field"><span class="label">From</span><input v-model="rule.options.from" class="input mono" placeholder="2025-01-31" /></label>
              <label class="field"><span class="label">To</span><input v-model="rule.options.to" class="input mono" placeholder="2026-01-31" /></label>
            </div>
            <div class="field">
              <span class="label">Order</span>
              <div class="choices">
                <button v-for="o in ORDERS" :key="o.value" class="btn sm" :class="{ on: (rule.options.order || 'random') === o.value }" :aria-pressed="(rule.options.order || 'random') === o.value" @click="rule.options.order = o.value">{{ o.label }}</button>
              </div>
            </div>
          </template>
          <div v-if="rule.kind === 'hash'" class="field">
            <span class="label">Algorithm</span>
            <div class="choices">
              <button v-for="o in HASHES" :key="o.value" class="btn sm" :class="{ on: (rule.options.algorithm || 'sha256') === o.value }" :aria-pressed="(rule.options.algorithm || 'sha256') === o.value" @click="rule.options.algorithm = o.value">{{ o.label }}</button>
            </div>
          </div>
          <label v-if="rule.kind === 'boolean'" class="field"><span class="label">Share of true (%)</span><input v-model="rule.options.truePercent" class="input mono" inputmode="numeric" /></label>
          <template v-if="rule.kind === 'sequence'">
            <label v-if="'pattern' in rule.options" class="field"><span class="label">Pattern, with {n} or {0000} for the number</span><input v-model="rule.options.pattern" class="input mono" /></label>
            <label v-else class="field"><span class="label">Start at</span><input v-model="rule.options.start" class="input mono" placeholder="After the highest value" /></label>
          </template>
          <label v-if="rule.kind === 'constant'" class="field"><span class="label">Value</span><input v-model="rule.options.value" class="input mono" /></label>
          <template v-if="rule.kind === 'list'">
            <div class="list">
              <span class="label">Value</span><span class="label">Weight</span><span class="label share">Share</span><span />
              <template v-for="(r, i) in listRows" :key="i">
                <input class="input mono" :value="r.value" :aria-label="`Value ${i + 1}`" @input="editList(i, 'value', ($event.target as HTMLInputElement).value)" />
                <input class="input mono" :value="r.weight" :aria-label="`Weight of value ${i + 1}`" inputmode="numeric" @input="editList(i, 'weight', ($event.target as HTMLInputElement).value)" />
                <span class="share mono">{{ weightSum ? Math.round(((Number(r.weight) || 0) / weightSum) * 100) : 0 }}%</span>
                <button class="ib sm" aria-label="Remove value" :disabled="listRows.length < 2" @click="writeList(listRows.filter((_, n) => n !== i))"><Icon :path="mdiClose" /></button>
              </template>
            </div>
            <button class="btn sm add" @click="writeList([...listRows, { weight: '1', value: '' }])"><Icon :path="mdiPlus" />Add value</button>
          </template>

          <label v-if="nullable" class="field"><span class="label">Rows left NULL (%)</span><input class="input mono" inputmode="numeric" :value="rule.nullPercent" @change="setNulls(($event.target as HTMLInputElement).value)" /></label>
          <span v-if="HINTS[rule.kind]" class="hint">{{ HINTS[rule.kind] }}</span>
        </div>
      </div>

      <div class="sub">Preview of the first rows</div>
      <div class="preview" :aria-busy="skeleton">
        <table v-if="skeleton && skeletonColumns.length" class="dgrid trunc static skeleton">
          <thead><tr><th v-for="c in skeletonColumns" :key="c">{{ c }}</th></tr></thead>
          <tbody>
            <tr v-for="n in PREVIEW_ROWS" :key="n">
              <td v-for="(c, i) in skeletonColumns" :key="c"><span class="bar" :style="{ width: 40 + ((n * 17 + i * 29) % 50) + '%', animationDelay: ((n + i) % 3) * 0.1 + 's' }" /></td>
            </tr>
          </tbody>
        </table>
        <div v-else-if="problem" class="error-text msg">{{ problem }}</div>
        <table v-else-if="preview && preview.columns.length" class="dgrid trunc static" :class="{ stale: previewing }">
          <thead><tr><th v-for="c in preview.columns" :key="c">{{ c }}</th></tr></thead>
          <tbody>
            <tr v-for="(r, n) in preview.rows" :key="n">
              <td v-for="(v, i) in r" :key="i" :class="{ nul: v === null }" :title="v ?? 'NULL'">{{ v ?? 'NULL' }}</td>
            </tr>
          </tbody>
        </table>
        <div v-else-if="preview" class="hint msg">Every column is left to the database.</div>
      </div>
      <div v-if="testResult" class="note" :class="testResult.ok ? 'ok' : 'bad'" role="status">{{ testResult.text }}</div>
    </template>

    <div v-else-if="phase === 'running'" class="progress">
      <div class="track" role="progressbar" :aria-valuenow="percent" aria-valuemin="0" aria-valuemax="100"><i :style="{ width: percent + '%' }" /></div>
      <div class="stats">
        <div><b>{{ count(inserted) }}</b>of {{ count(target) }}</div>
        <div><b>{{ count(rate) }}</b>rows per second</div>
        <div><b>{{ clockText(elapsed) }}</b>elapsed</div>
        <div><b>{{ remaining }}</b>remaining</div>
      </div>
      <div class="note">Each batch is committed as it goes. Stopping keeps the rows already written.</div>
    </div>

    <div v-else-if="result" class="progress">
      <div class="note" :class="result.status === 'failed' ? 'bad' : result.status === 'done' ? 'ok' : ''" role="status">{{ outcome }}</div>
      <div class="stats">
        <div v-if="removed !== null"><b>{{ count(removed) }}</b>rows removed</div>
        <div v-else-if="result.rowCount !== undefined"><b>{{ count(result.rowCount) }}</b>rows now</div>
        <div v-if="removed === null && result.sizeMb !== undefined"><b>{{ result.sizeMb.toFixed(2) }} MB</b>table size</div>
      </div>
      <p v-if="result.range && removed === null" class="hint">
        The new rows have <span class="mono">{{ result.range.column }}</span> {{ result.range.from === undefined ? 'up to' : `above ${result.range.from}, up to` }} {{ result.range.upTo }}.
        Removing them deletes that range, including anything else inserted into it.
      </p>
      <p v-else-if="result.inserted && removed === null" class="hint">This table has no growing number as its key, so the new rows can't be told apart and removed from here.</p>
    </div>

    <template #footer>
      <template v-if="phase === 'setup'">
        <span class="hint">{{ size }}</span><span class="sp" />
        <button class="btn" @click="close">Cancel</button>
        <button class="btn" :disabled="!ready" title="Inserts up to 100 rows and rolls them back. Auto-increment numbers they used are not given back." @click="test">{{ testing ? 'Testing…' : 'Test 100 rows' }}</button>
        <button class="btn primary" :disabled="!ready" @click="start">{{ rows > 0 ? `Generate ${count(rows)} ${rows === 1 ? 'row' : 'rows'}` : 'Generate' }}</button>
      </template>
      <button v-else-if="phase === 'running'" class="btn danger" :disabled="stopping" @click="stop">{{ stopping ? 'Stopping…' : 'Stop' }}</button>
      <template v-else>
        <button v-if="result?.range && removed === null" class="btn danger" :disabled="removing" @click="removeRows">{{ removing ? 'Removing…' : 'Remove these rows' }}</button>
        <span class="sp" />
        <button class="btn" @click="again">Back to setup</button>
        <button class="btn" @click="close">Close</button>
        <button class="btn primary" @click="query">Open query tab</button>
      </template>
    </template>
  </AppDialog>
</template>

<style scoped>
.top { display: flex; align-items: flex-end; flex-wrap: wrap; gap: 14px; padding: 12px 16px; border-bottom: 1px solid var(--border); }
.now { line-height: 28px; }
/* the two panes keep one height, so picking another column never makes the dialog jump */
.split { display: grid; grid-template-columns: minmax(0, 1fr) 320px; height: 300px; flex: none; }
.cols { overflow: auto; min-width: 0; }
/* the borders of a sticky header stay with it only when they are not collapsed */
.cols .dgrid, .preview .dgrid { border-collapse: separate; border-spacing: 0; }
/* The centred dialog can sit between two screen pixels (display scaling), leaving a sliver above the stuck header where the
   scrolled rows show through: the header paints over it. */
.cols .dgrid th, .preview .dgrid th { box-shadow: 0 -2px 0 var(--th-bg); }
.pick { cursor: pointer; }
.dgrid tbody tr.pick.on td { background: var(--accent-tint-strong); }
.pick:focus-visible { outline: 2px solid var(--accent); outline-offset: -2px; }
.dgrid td.gen { font-family: var(--font); }
.badge { margin-left: 6px; }
.panel { border-left: 1px solid var(--border); padding: 12px 14px; display: flex; flex-direction: column; gap: 11px; overflow: auto; }
.panel h3 { margin: 0; font-size: 14px; font-weight: 600; overflow-wrap: anywhere; }
.panel > * { flex: none; }
.list { display: grid; grid-template-columns: minmax(0, 1fr) 62px 36px 22px; gap: 6px; align-items: center; }
.share { text-align: right; font-size: 11.5px; }
.add { align-self: flex-start; }
.sub { padding: 7px 16px; font-size: 11.5px; color: var(--text-2); border-block: 1px solid var(--border); }
/* the header, six rows and room for a sideways scrollbar */
.preview { height: 194px; flex: none; overflow: auto; }
.preview td { max-width: 200px; }
/* the same pulsing blocks as the driver versions of the connection dialog */
.skeleton { pointer-events: none; }
.loading { display: contents; }
.bar.tall { display: block; height: 28px; width: 100%; border-radius: var(--radius); background: var(--bg-hover); animation: pulse 1.2s ease-in-out infinite; }
.skeleton .bar { display: block; height: 10px; min-width: 32px; border-radius: 3px; background: var(--bg-hover); animation: pulse 1.2s ease-in-out infinite; }
@keyframes pulse { 50% { opacity: 0.45; } }
/* separate buttons, not one joined group; the chosen one is tinted */
.choices { display: flex; flex-wrap: wrap; gap: 6px; }
.choices .btn.on { background: var(--accent-tint-strong); border-color: var(--accent); }
.stale { opacity: 0.55; }
.msg { padding: 12px 16px; }
.note { border: 1px solid color-mix(in srgb, var(--warn) 55%, var(--border)); border-radius: var(--radius); background: var(--bg); padding: 8px 12px; font-size: 12px; color: var(--text-2); user-select: text; overflow-wrap: anywhere; max-height: 130px; overflow: auto; flex: none; }
.note.ok { border-color: color-mix(in srgb, var(--ok) 55%, var(--border)); }
.note.bad { border-color: color-mix(in srgb, var(--danger) 55%, var(--border)); }
.progress { padding: 16px; display: flex; flex-direction: column; gap: 14px; }
.progress p { margin: 0; }
.track { height: 8px; background: var(--bg); border: 1px solid var(--border); border-radius: 3px; overflow: hidden; }
.track i { display: block; height: 100%; background: var(--accent); transition: width 0.2s linear; }
.stats { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; font-variant-numeric: tabular-nums; }
.stats div { font-size: 11.5px; color: var(--text-3); }
.stats b { display: block; font: 600 17px var(--mono); color: var(--text); }
</style>
