<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { api, type GridRow, type GridSnapshot } from '../api';
import { textStyle } from '../grid/textStyle';
import { fail, toast } from '../ui';

// A result printed the way a command line client prints it. Java draws it: only Java has the bytes of binary values.
const props = defineProps<{
  grid: GridSnapshot;
  /** The rows in view (filtered and sorted). */
  rows: GridRow[];
}>();

const text = ref('');
const output = ref<HTMLPreElement>();
const ids = computed(() => props.rows.map((r) => r.id));
let latest = 0;

// also when the rows themselves are replaced (changes applied or reverted), not only when others are in view
watch([ids, () => props.grid.rows, textStyle], async () => {
  const request = ++latest;
  try {
    const result = await api.gridTextTable(props.grid.id, textStyle.value, ids.value);
    if (request === latest) text.value = result.text;
  } catch (e) {
    fail('Could not show the result as text', e);
  }
}, { immediate: true });

async function copy(): Promise<void> {
  try {
    await navigator.clipboard.writeText(text.value);
    toast('info', 'Table copied');
  } catch (e) {
    fail('Could not copy', e);
  }
}

/** Ctrl+A selects the table, not the whole window. */
function selectAll(): void {
  if (output.value) window.getSelection()?.selectAllChildren(output.value);
}
// the button for it is in the toolbar of the result, where it covers nothing
defineExpose({ copy });
</script>

<template>
  <div class="text-result">
    <pre ref="output" class="out mono selectable" tabindex="0" @keydown.ctrl.a.prevent="selectAll" @keydown.meta.a.prevent="selectAll">{{ text }}</pre>
  </div>
</template>

<style scoped>
.text-result { flex: 1; min-height: 0; display: flex; flex-direction: column; }
/* no space between the lines: the vertical box characters have to meet */
.out { flex: 1; min-height: 0; margin: 0; padding: 10px 12px; overflow: auto; white-space: pre; font-size: 12.5px; line-height: 1.25; outline: none; user-select: text; cursor: text; }
</style>
