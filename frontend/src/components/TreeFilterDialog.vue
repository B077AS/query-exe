<script setup lang="ts">
import { mdiDeleteOutline, mdiFilterVariant, mdiPlus } from '@mdi/js';
import { computed, nextTick, ref } from 'vue';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';

// The terms the connections tree is filtered by, one per row. Nothing changes in the tree until they are applied.
const props = defineProps<{
  terms: string[];
  /** How many objects of the tree a term finds. */
  count: (term: string) => number;
}>();
const emit = defineEmits<{ apply: [terms: string[]]; close: [] }>();

const rows = ref<string[]>(props.terms.length > 0 ? [...props.terms] : ['']);
const filled = computed(() => [...new Set(rows.value.map((s) => s.trim()).filter((s) => s !== ''))]);
const changed = computed(() => filled.value.join('\n') !== props.terms.join('\n'));
const found = computed(() => rows.value.map((s) => (s.trim() === '' ? null : props.count(s.trim()))));

const list = ref<HTMLElement>();
function focus(row: number): void {
  void nextTick(() => list.value?.querySelectorAll('input')[row]?.focus());
}

/** Goes to the empty row at the end, adding it when there is none. */
function add(): void {
  if (rows.value.at(-1)?.trim() !== '') rows.value.push('');
  focus(rows.value.length - 1);
}

function remove(row: number): void {
  rows.value.splice(row, 1);
  if (rows.value.length === 0) rows.value.push('');
}

function clear(): void {
  rows.value = [''];
}

/** Enter goes on to the next row; in an empty last row the list is finished, so it is applied. */
function enter(row: number): void {
  if (row < rows.value.length - 1) focus(row + 1);
  else if (rows.value[row].trim() === '') emit('apply', filled.value);
  else add();
}

function backspace(row: number, e: KeyboardEvent): void {
  if (rows.value[row] !== '' || rows.value.length === 1) return;
  e.preventDefault();
  rows.value.splice(row, 1);
  focus(Math.max(0, row - 1));
}

/** A pasted list (a column of names, or names with commas) becomes one row per name. */
function paste(row: number, e: ClipboardEvent): void {
  const names = (e.clipboardData?.getData('text') ?? '').split(/[,;\t\r\n]/).map((s) => s.trim()).filter((s) => s !== '');
  if (names.length < 2) return;
  e.preventDefault();
  rows.value.splice(rows.value[row].trim() === '' ? row : row + 1, rows.value[row].trim() === '' ? 1 : 0, ...names);
  rows.value = [...new Set(rows.value)];
  add();
}
</script>

<template>
  <AppDialog title="Filter the tree" :width="500" @close="emit('close')">
    <template #icon><Icon :path="mdiFilterVariant" style="color: var(--accent)" /></template>

    <div class="head">
      <p>Show only what contains any of these terms.</p>
      <button class="btn" @click="add"><Icon :path="mdiPlus" /> Add term</button>
    </div>

    <div ref="list" class="terms">
      <table class="dgrid edit static">
        <thead><tr><th class="g">#</th><th>Term</th><th class="num matches">Matches</th><th class="del" /></tr></thead>
        <tbody>
          <tr v-for="(_, i) in rows" :key="i">
            <td class="g">{{ i + 1 }}</td>
            <td><input v-model="rows[i]" class="input mono" placeholder="table, column or connection" spellcheck="false" :aria-label="'Term ' + (i + 1)"
              @paste="paste(i, $event)" @keydown.enter.prevent="enter(i)" @keydown.down.prevent="focus(i + 1)" @keydown.up.prevent="focus(i - 1)" @keydown.backspace="backspace(i, $event)" /></td>
            <td class="num matches" :class="{ zero: found[i] === 0 }">{{ found[i]?.toLocaleString() }}</td>
            <td class="del"><button class="ib sm" title="Remove term" @click="remove(i)"><Icon :path="mdiDeleteOutline" /></button></td>
          </tr>
        </tbody>
      </table>
    </div>

    <template #footer>
      <button class="btn ghost" :disabled="filled.length === 0" @click="clear">Clear all</button>
      <span class="sp" />
      <button class="btn" @click="emit('close')">Cancel</button>
      <button class="btn primary" :disabled="!changed" @click="emit('apply', filled)">Apply</button>
    </template>
  </AppDialog>
</template>

<style scoped>
.head { display: flex; align-items: center; gap: 12px; }
.head p { flex: 1; color: var(--text-2); }
/* a fixed height: the dialog keeps its size while terms come and go */
.terms { height: 272px; flex: none; overflow-y: auto; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg); }
.matches { width: 84px; }
td.matches { font-family: var(--mono); color: var(--text-2); }
td.matches.zero { color: var(--text-3); }
.del { width: 36px; }
.dgrid.edit td.del { text-align: center; }
/* the last column ends at the frame, which draws the line */
.dgrid th:last-child, .dgrid td:last-child { border-right: 0; }
</style>
