<script setup lang="ts">
import { mdiSigma } from '@mdi/js';
import { PopoverContent, PopoverPortal, PopoverRoot, PopoverTrigger } from 'reka-ui';
import { computed, ref, watch } from 'vue';
import type { GridColumn, GridRow, GridSnapshot } from '../api';
import { kindOf } from '../grid/filter';
import { summarize, type Figure, type Stats } from '../grid/stats';
import { app } from '../store';
import { fail, toast } from '../ui';
import Icon from './Icon.vue';

// The bar under a result: how many rows are shown, the aggregates of the selected cells, and a per-column summary.
const props = defineProps<{
  grid: GridSnapshot;
  /** The rows in view (filtered and sorted). */
  rows: GridRow[];
  filtered: boolean;
  /** The selected block of cells or whole columns; null when there is none. */
  cells: { rows: GridRow[]; cols: number[] } | null;
  selectedRows: GridRow[];
}>();

const columns = computed<GridColumn[]>(() => props.grid.columns);
const n = (value: number, what: string): string => `${value.toLocaleString()} ${what}${value === 1 ? '' : 's'}`;

const rowsLabel = computed(() => {
  const total = props.grid.rows.length;
  const text = props.filtered ? `${props.rows.length.toLocaleString()} of ${n(total, 'row')}` : n(total, 'row');
  return text + (props.grid.truncated ? ' (limit reached)' : '');
});

// ---- the selected cells -------------------------------------------------------------------------------------------
const stats = computed<Stats | null>(() => {
  const c = props.cells;
  // one cell is not a selection to add up
  if (!c || c.rows.length * c.cols.length < 2) return null;
  return summarize(c.rows, columns.value, c.cols);
});

interface Item { label: string; figure: Figure }
const plain = (value: number): Figure => ({ text: value.toLocaleString(), raw: String(value) });
const items = computed<Item[]>(() => {
  const s = stats.value;
  if (!s) return [];
  const out: Item[] = [];
  const add = (label: string, figure: Figure | null): void => {
    if (figure) out.push({ label, figure });
  };
  add('Sum', s.sum);
  add('Avg', s.avg);
  add('Min', s.min);
  add('Max', s.max);
  add('Count', plain(s.count));
  add('Distinct', plain(s.distinct));
  if (s.nulls > 0) add('NULL', plain(s.nulls));
  return out;
});

async function copy(text: string, what: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text);
    toast('info', `${what} copied`, text.length > 80 ? undefined : text);
  } catch (e) {
    fail('Could not copy', e);
  }
}

// ---- the summary --------------------------------------------------------------------------------------------------
const open = ref(false);
// a hidden query tab must not leave its popover floating over another one
watch(() => app.activeTab, () => (open.value = false));

const scope = computed(() => {
  const c = props.cells;
  if (c && c.rows.length * c.cols.length > 1) return { rows: c.rows, cols: c.cols, title: `${n(c.cols.length, 'column')} over ${n(c.rows.length, 'selected row')}` };
  const all = columns.value.map((_, i) => i);
  if (props.selectedRows.length > 1) return { rows: props.selectedRows, cols: all, title: n(props.selectedRows.length, 'selected row') };
  return { rows: props.rows, cols: all, title: props.filtered ? n(props.rows.length, 'filtered row') : `all ${n(props.rows.length, 'row')}` };
});

// computed only while the popover is open: it walks every cell in scope
const summary = computed(() => (open.value
  ? scope.value.cols.map((col) => ({ col, column: columns.value[col], kind: kindOf(columns.value[col]), s: summarize(scope.value.rows, columns.value, [col], true) }))
  : []));

const HEADINGS = ['Column', 'Values', 'NULL', 'Distinct', 'Min', 'Max', 'Sum', 'Average', 'Median'];
const cellsOf = (s: Stats): (Figure | null)[] => [plain(s.count), plain(s.nulls), plain(s.distinct), s.min, s.max, s.sum, s.avg, s.median];

function copySummary(): void {
  const lines = summary.value.map((r) => [r.column.label, ...cellsOf(r.s).map((f) => f?.raw ?? '')].join('\t'));
  void copy([HEADINGS.join('\t'), ...lines].join('\n'), 'Summary');
}
</script>

<template>
  <div class="status">
    <span class="left">
      <span :class="{ on: filtered }">{{ rowsLabel }}</span><template v-if="grid.table"><i class="vsep" />{{ grid.table }}</template><i class="vsep" />Query {{ grid.millis }} ms
    </span>
    <span class="sp" />
    <span v-if="items.length" class="figures">
      <button v-for="item in items" :key="item.label" class="fig" :title="`${item.label}: ${item.figure.text} (click to copy)`" @click="copy(item.figure.raw, item.label)">
        <span class="k">{{ item.label }}</span><span class="v">{{ item.figure.text }}</span>
      </button>
    </span>
    <span v-else-if="selectedRows.length > 1" class="picked">{{ n(selectedRows.length, 'row') }} selected</span>
    <PopoverRoot v-model:open="open">
      <PopoverTrigger class="btn sm ghost" :disabled="rows.length === 0" title="Count, sum, average and more for every column"><Icon :path="mdiSigma" :size="14" /> Summary</PopoverTrigger>
      <PopoverPortal>
        <PopoverContent class="popover summary" side="top" align="end" :side-offset="6" :collision-padding="8">
          <div class="shead">
            <span class="t">Summary</span><i class="vsep" /><span class="hint">{{ scope.title }}</span>
            <template v-if="grid.truncated"><i class="vsep" /><span class="warn">loaded rows only</span></template>
            <span class="sp" />
            <button class="btn sm" @click="copySummary">Copy table</button>
          </div>
          <div class="swrap">
            <table class="dgrid trunc">
              <thead><tr><th v-for="(h, i) in HEADINGS" :key="h" :class="{ num: i > 0 }">{{ h }}</th></tr></thead>
              <tbody>
                <tr v-for="r in summary" :key="r.col">
                  <td :title="`${r.column.label} | ${r.column.typeName}`">{{ r.column.label }}</td>
                  <td v-for="(f, i) in cellsOf(r.s)" :key="i" class="num" :class="{ nul: !f, copy: !!f }" :title="f?.text" @click="f && copy(f.raw, HEADINGS[i + 1])">{{ f ? f.text : '' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </PopoverContent>
      </PopoverPortal>
    </PopoverRoot>
  </div>
</template>

<style scoped>
.status { display: flex; align-items: center; gap: 8px; height: 28px; padding: 0 6px 0 10px; border-top: 1px solid var(--border); background: var(--bg-side); font-size: 11.5px; color: var(--text-3); flex: none; min-width: 0; }
.left { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; flex: 0 1 auto; min-width: 0; }
.left .on { color: var(--accent); font-weight: 600; }
.picked { white-space: nowrap; }
.figures { display: flex; align-items: center; justify-content: flex-start; overflow: hidden; flex: 0 1000 auto; min-width: 0; height: 100%; }
.fig { display: flex; align-items: center; gap: 5px; height: 100%; padding: 0 8px; flex: none; border-radius: 0; white-space: nowrap; }
.fig:hover { background: var(--bg-hover); }
.fig .k { color: var(--text-3); }
.fig .v { color: var(--text); font: 11.5px var(--mono); max-width: 220px; overflow: hidden; text-overflow: ellipsis; }
.status .btn { flex: none; }
.shead { display: flex; align-items: center; }
.shead .t { font-weight: 600; }
.warn { color: var(--warn); font-size: 11.5px; }
.swrap { overflow: auto; min-height: 0; border-top: 1px solid var(--border); border-left: 1px solid var(--border); }
.dgrid td.copy { cursor: pointer; }
.dgrid tbody td.copy:hover { background: var(--accent-tint-strong); }
</style>

<style>
.popover.summary { display: flex; flex-direction: column; gap: 8px; max-width: min(960px, calc(100vw - 32px)); max-height: min(460px, var(--reka-popover-content-available-height)); }
</style>
