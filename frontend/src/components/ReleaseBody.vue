<script setup lang="ts">
// The parsed release notes (markdown.ts blocks) drawn with normal elements; used inline in Settings → Updates and in the reading dialog.
import type { Block } from '../markdown';

defineProps<{ blocks: Block[] }>();
</script>

<template>
  <template v-for="(b, i) in blocks" :key="i">
    <h5 v-if="b.kind === 'heading'"><template v-for="(s, j) in b.spans" :key="j"><code v-if="s.code">{{ s.text }}</code><b v-else-if="s.bold">{{ s.text }}</b><template v-else>{{ s.text }}</template></template></h5>
    <ul v-else-if="b.kind === 'list'">
      <li v-for="(item, k) in b.items" :key="k"><template v-for="(s, j) in item" :key="j"><code v-if="s.code">{{ s.text }}</code><b v-else-if="s.bold">{{ s.text }}</b><template v-else>{{ s.text }}</template></template></li>
    </ul>
    <p v-else><template v-for="(s, j) in b.spans" :key="j"><code v-if="s.code">{{ s.text }}</code><b v-else-if="s.bold">{{ s.text }}</b><template v-else>{{ s.text }}</template></template></p>
  </template>
</template>

<style scoped>
h5 { margin: 0 0 6px; font-size: 12.5px; font-weight: 600; }
h5:not(:first-child) { margin-top: 14px; }
ul { margin: 0; padding-left: 18px; color: var(--text-2); }
li { margin: 3px 0; }
p { margin: 0 0 8px; color: var(--text-2); }
b { color: var(--text); font-weight: 600; }
code { font-family: var(--mono); font-size: 11.5px; padding: 0 4px; border-radius: 3px; background: var(--bg-selected); color: var(--text); }
</style>
