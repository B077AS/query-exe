<script setup lang="ts">
import { mdiCheck, mdiClose, mdiMagnify, mdiMinus, mdiSortAscending, mdiSortDescending } from '@mdi/js';
import { computed, nextTick, onMounted, ref } from 'vue';
import type { GridColumn } from '../api';
import { compile, kindOf, operands, operatorsFor, shownValue, type ColumnFilter, type Op, type ValueCount } from '../grid/filter';
import Icon from './Icon.vue';
import Pick from './Pick.vue';
import Seg from './Seg.vue';

// The contents of a column's filter popover. Every change applies at once; there is no OK button.
const props = defineProps<{
  column: GridColumn;
  filter: ColumnFilter | undefined;
  /** The column's values among the rows the other filters let through. */
  values: ValueCount[];
  sort: 'asc' | 'desc' | null;
}>();
const emit = defineEmits<{ change: [filter: ColumnFilter | null]; sort: [dir: 'asc' | 'desc' | null]; close: [] }>();

/** More values than this are not listed: the search box narrows them down. */
const LISTED = 200;

const kind = kindOf(props.column);
const operators = operatorsFor(kind);
// a column of mostly different values (keys, names, amounts) is filtered by condition, one with repeats by picking values
const mostlyUnique = props.values.length > 50 && props.values.length > props.values.reduce((n, v) => n + v.count, 0) / 2;
const tab = ref<'values' | 'condition'>(props.filter?.type ?? (mostlyUnique ? 'condition' : 'values'));
const tabs = [{ value: 'values' as const, label: 'Values' }, { value: 'condition' as const, label: 'Condition' }];

// ---- values -------------------------------------------------------------------------------------------------------
const query = ref('');
const matching = computed(() => {
  const q = query.value.toLowerCase();
  return q === '' ? props.values : props.values.filter((v) => (v.value ?? 'null').toLowerCase().includes(q));
});
const listed = computed(() => matching.value.slice(0, LISTED));
const picked = computed(() => (props.filter?.type === 'values' ? props.filter : null));
const chosen = computed(() => new Set(picked.value?.values));
const isChecked = (value: string | null): boolean => (picked.value ? chosen.value.has(value) === (picked.value.mode === 'in') : true);

function setValues(mode: 'in' | 'notIn', values: (string | null)[]): void {
  emit('change', mode === 'notIn' && values.length === 0 ? null : { type: 'values', mode, values });
}

function toggle(value: string | null): void {
  const mode = picked.value?.mode ?? 'notIn';
  const next = new Set(chosen.value);
  if (next.has(value)) next.delete(value);
  else next.add(value);
  setValues(mode, [...next]);
}

const allState = computed<'all' | 'some' | 'none'>(() => {
  const on = matching.value.filter((v) => isChecked(v.value)).length;
  return on === 0 ? 'none' : on === matching.value.length ? 'all' : 'some';
});

/** The box above the list: checks or clears everything, or only what the search found. */
function toggleAll(): void {
  const check = allState.value !== 'all';
  if (query.value === '') return setValues(check ? 'notIn' : 'in', []);
  const mode = picked.value?.mode ?? 'notIn';
  const next = new Set(chosen.value);
  for (const { value } of matching.value) {
    if (check === (mode === 'in')) next.add(value);
    else next.delete(value);
  }
  setValues(mode, [...next]);
}

/** Enter in the search box: keep exactly what was found. */
function keepMatching(): void {
  if (query.value === '' || matching.value.length === 0) return;
  setValues('in', matching.value.map((v) => v.value));
  emit('close');
}

// ---- condition ----------------------------------------------------------------------------------------------------
const initial = props.filter?.type === 'condition' ? props.filter : null;
const draft = ref({ type: 'condition' as const, op: initial?.op ?? operators[0].op, a: initial?.a ?? '', b: initial?.b ?? '', matchCase: initial?.matchCase ?? false });
const opLabel = computed({
  get: () => operators.find((o) => o.op === draft.value.op)?.label ?? '',
  set: (label: string) => {
    draft.value.op = operators.find((o) => o.label === label)!.op as Op;
    changed();
  },
});

/** After picking an operator the next thing to do is typing its value. */
function onOperatorPicked(event: Event): void {
  if (!first.value) return;
  event.preventDefault();
  first.value.focus();
}
const count = computed(() => operands(draft.value.op));
const textual = computed(() => kind === 'text' && count.value > 0);
const placeholder = computed(() => (draft.value.op === 'regex' ? '^abc.*$' : draft.value.op === 'contains' || kind === 'text' ? 'Value' : kind === 'number' ? 'Number' : 'yyyy-mm-dd'));
const problem = computed(() => {
  const result = compile(draft.value, kind);
  return typeof result === 'function' ? '' : result.problem;
});

function changed(): void {
  const result = compile(draft.value, kind);
  if (typeof result === 'function') emit('change', { ...draft.value });
  // an unfinished or wrong condition filters nothing rather than keeping an older one on screen; picked values stay until
  // the condition is complete enough to replace them
  else if (props.filter?.type === 'condition') emit('change', null);
}

function clear(): void {
  draft.value.a = '';
  draft.value.b = '';
  query.value = '';
  emit('change', null);
}

// ---- focus --------------------------------------------------------------------------------------------------------
const search = ref<HTMLInputElement>();
const first = ref<HTMLInputElement>();
function focus(): void {
  (tab.value === 'values' ? search.value : first.value)?.focus();
}
function setTab(next: 'values' | 'condition'): void {
  tab.value = next;
  void nextTick(focus);
}
onMounted(() => void nextTick(focus));
defineExpose({ focus });
</script>

<template>
  <div class="cf">
    <div class="top">
      <span class="name" :title="column.label">{{ column.label }}</span>
      <small>{{ column.typeName.toLowerCase() }}</small>
      <span class="sp" />
      <button class="ib sm" :class="{ active: sort === 'asc' }" title="Sort ascending" @click="emit('sort', sort === 'asc' ? null : 'asc')"><Icon :path="mdiSortAscending" /></button>
      <button class="ib sm" :class="{ active: sort === 'desc' }" title="Sort descending" @click="emit('sort', sort === 'desc' ? null : 'desc')"><Icon :path="mdiSortDescending" /></button>
      <button class="ib sm" title="Close (Esc)" @click="emit('close')"><Icon :path="mdiClose" /></button>
    </div>

    <Seg :model-value="tab" :options="tabs" class="tabs" @update:model-value="setTab" />

    <template v-if="tab === 'values'">
      <label class="find"><Icon :path="mdiMagnify" :size="14" /><input ref="search" v-model="query" placeholder="Search values" @keydown.enter.prevent="keepMatching" /></label>
      <button class="val all" :disabled="matching.length === 0" @click="toggleAll">
        <span class="chk" :class="{ on: allState !== 'none' }"><Icon v-if="allState !== 'none'" :path="allState === 'all' ? mdiCheck : mdiMinus" :size="12" /></span>
        <span class="text">{{ query ? 'All found' : 'All values' }}</span>
        <span class="n">{{ matching.length.toLocaleString() }}</span>
      </button>
      <div class="list">
        <div v-for="v in listed" :key="v.value ?? '\u0000null'" class="line">
          <button class="val" role="checkbox" :aria-checked="isChecked(v.value)" :title="v.value ?? 'NULL'" @click="toggle(v.value)">
            <span class="chk" :class="{ on: isChecked(v.value) }"><Icon v-if="isChecked(v.value)" :path="mdiCheck" :size="12" /></span>
            <span class="text mono" :class="{ dim: v.value === null || v.value === '' }">{{ shownValue(v.value, 120) }}</span>
            <span class="n">{{ v.count.toLocaleString() }}</span>
          </button>
          <button class="only" title="Show only this value" @click="setValues('in', [v.value])">only</button>
        </div>
        <div v-if="matching.length === 0" class="none">No value matches.</div>
        <div v-else-if="matching.length > LISTED" class="none">{{ (matching.length - LISTED).toLocaleString() }} more: search to find them.</div>
      </div>
      <div v-if="query && matching.length > 0" class="hint">Press Enter to show only what was found.</div>
    </template>

    <template v-else>
      <Pick v-model="opLabel" :options="operators.map((o) => o.label)" @closed="onOperatorPicked" />
      <input v-if="count > 0" ref="first" v-model="draft.a" class="input mono" :placeholder="placeholder" spellcheck="false" @input="changed" @keydown.enter="emit('close')" />
      <template v-if="count === 2">
        <span class="hint and">and</span>
        <input v-model="draft.b" class="input mono" :placeholder="placeholder" spellcheck="false" @input="changed" @keydown.enter="emit('close')" />
      </template>
      <button v-if="textual" class="check-row" @click="draft.matchCase = !draft.matchCase; changed()">
        <span class="chk" :class="{ on: draft.matchCase }"><Icon v-if="draft.matchCase" :path="mdiCheck" :size="12" /></span>Match case
      </button>
      <div v-if="problem" class="error-text">{{ problem }}</div>
      <div v-else-if="count > 0" class="hint">NULL never matches a comparison.</div>
    </template>

    <div class="foot">
      <span class="sp" />
      <button class="btn sm" :disabled="!filter" @click="clear">Clear filter</button>
    </div>
  </div>
</template>

<style scoped>
.cf { display: flex; flex-direction: column; gap: 8px; width: 280px; }
.top { display: flex; align-items: center; gap: 4px; min-width: 0; }
.name { font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.top small { color: var(--text-3); font: 400 10.5px var(--mono); margin: 0 4px; white-space: nowrap; }
.tabs { display: flex; }
.tabs :deep(button) { flex: 1; justify-content: center; }
.find { display: flex; align-items: center; gap: 6px; height: 28px; padding: 0 8px; border: 1px solid var(--border-strong); border-radius: var(--radius); background: var(--bg); color: var(--text-3); }
.find:focus-within { border-color: var(--accent); }
.find input { flex: 1; min-width: 0; border: 0; outline: none; background: none; color: var(--text); font-size: 12.5px; }
.list { height: 216px; overflow: auto; border-top: 1px solid var(--border); border-bottom: 1px solid var(--border); margin-top: -8px; }
.line { display: flex; align-items: center; position: relative; }
.line:hover { background: var(--bg-hover); }
.val { display: flex; align-items: center; gap: 8px; width: 100%; height: 24px; padding: 0 8px; text-align: left; min-width: 0; }
.val.all { border-top: 0; color: var(--text-2); }
.val:disabled { opacity: 0.5; cursor: default; }
.text { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: pre; font-size: 12px; }
.text.dim { color: var(--text-3); font-style: italic; }
.n { color: var(--text-3); font: 11px var(--mono); }
.only { position: absolute; right: 4px; height: 20px; padding: 0 7px; border: 1px solid var(--border-strong); border-radius: var(--radius); background: var(--bg-raised); font-size: 11px; color: var(--accent); opacity: 0; }
.line:hover .only, .only:focus-visible { opacity: 1; }
.none { padding: 10px 8px; color: var(--text-3); font-size: 12px; }
.and { margin: -4px 0; }
.foot { display: flex; align-items: center; }
</style>
