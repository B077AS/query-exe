<script setup lang="ts">
import { computed } from 'vue';

// The text an agent put in a tab, next to what was there: the user keeps it or undoes it.
const props = defineProps<{ before: string; after: string; client: string; fontSize: number }>();
defineEmits<{ keep: []; undo: [] }>();

interface Line { kind: '' | '-' | '+'; number?: number; text: string }

/** Lines in common are kept, the rest is removed and added (longest common subsequence). */
function diff(before: string[], after: string[]): Line[] {
  let head = 0;
  while (head < before.length && head < after.length && before[head] === after[head]) head++;
  let tail = 0;
  while (tail < before.length - head && tail < after.length - head && before[before.length - 1 - tail] === after[after.length - 1 - tail]) tail++;
  const a = before.slice(head, before.length - tail);
  const b = after.slice(head, after.length - tail);
  const middle: Line[] = [];
  if (a.length * b.length > 4_000_000) {
    // too much to compare line by line: all of the old, then all of the new
    a.forEach((text) => middle.push({ kind: '-', text }));
    b.forEach((text) => middle.push({ kind: '+', text }));
  } else {
    const width = b.length + 1;
    const common = new Uint32Array((a.length + 1) * width);
    for (let i = a.length - 1; i >= 0; i--) {
      for (let j = b.length - 1; j >= 0; j--) {
        common[i * width + j] = a[i] === b[j] ? common[(i + 1) * width + j + 1] + 1 : Math.max(common[(i + 1) * width + j], common[i * width + j + 1]);
      }
    }
    let i = 0;
    let j = 0;
    while (i < a.length || j < b.length) {
      if (i < a.length && j < b.length && a[i] === b[j]) {
        middle.push({ kind: '', text: a[i] });
        i++;
        j++;
      } else if (i < a.length && (j >= b.length || common[(i + 1) * width + j] >= common[i * width + j + 1])) {
        middle.push({ kind: '-', text: a[i++] });
      } else {
        middle.push({ kind: '+', text: b[j++] });
      }
    }
  }
  const same = (text: string): Line => ({ kind: '', text });
  const all = [...before.slice(0, head).map(same), ...middle, ...before.slice(before.length - tail).map(same)];
  let number = 0;
  return all.map((line) => (line.kind === '-' ? line : { ...line, number: ++number }));
}

const lines = computed(() => diff(props.before.split('\n'), props.after.split('\n')));
// a line rewritten counts once, though it shows as one removed and one added
const changed = computed(() => Math.max(lines.value.filter((l) => l.kind === '-').length, lines.value.filter((l) => l.kind === '+').length));
</script>

<template>
  <div class="diff" @contextmenu.prevent.stop>
    <div class="lines selectable" :style="{ fontSize: fontSize + 'px' }">
      <div v-for="(l, i) in lines" :key="i" class="l" :class="{ del: l.kind === '-', add: l.kind === '+' }">
        <span class="n">{{ l.number }}</span><span class="k">{{ l.kind }}</span><span class="t">{{ l.text }}</span>
      </div>
    </div>
    <div class="ask">
      <span>{{ client }} changed {{ changed }} {{ changed === 1 ? 'line' : 'lines' }}</span>
      <button class="btn sm" @click="$emit('undo')">Undo</button>
      <button class="btn sm primary" @click="$emit('keep')">Keep</button>
    </div>
  </div>
</template>

<style scoped>
.diff { position: absolute; inset: 0; z-index: 4; background: var(--bg); }
.lines { height: 100%; overflow: auto; padding: 8px 0; font-family: var(--mono); line-height: 1.65; user-select: text; }
.l { display: flex; min-width: max-content; }
.l.del { background: color-mix(in srgb, var(--danger) 18%, transparent); }
.l.add { background: color-mix(in srgb, var(--ok) 20%, transparent); }
.n { flex: none; width: 40px; text-align: right; color: var(--text-3); user-select: none; }
.k { flex: none; width: 24px; text-align: center; color: var(--text-2); user-select: none; }
.t { white-space: pre; padding-right: 16px; }
.ask { position: absolute; right: 16px; bottom: 12px; display: flex; align-items: center; gap: 10px; padding: 8px 10px 8px 14px; background: var(--bg-raised); border: 1px solid var(--border-strong); border-radius: var(--radius-lg); box-shadow: var(--shadow-menu); }
</style>
