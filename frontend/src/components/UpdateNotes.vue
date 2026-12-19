<script setup lang="ts">
// Settings → Updates: the release notes of the installed version and, when there is one, of the newer release (from GitHub). The box
// takes all the room the page has left and scrolls inside itself; with nothing to read it shrinks to one row.
import { mdiOpenInNew, mdiRefresh } from '@mdi/js';
import { computed, onMounted, ref, watch } from 'vue';
import { api } from '../api';
import { parseMarkdown } from '../markdown';
import { fail } from '../ui';
import { loadNotes, notes, updates } from '../updates';
import Icon from './Icon.vue';
import Seg from './Seg.vue';

const target = computed(() => updates.ready || (updates.available ? updates.latest : ''));
const tabs = computed(() => {
  const list = [{ value: updates.current, label: 'This version', badge: updates.current }];
  if (target.value && target.value !== updates.current) list.push({ value: target.value, label: 'Available', badge: target.value });
  return list;
});
const picked = ref('');
const shown = computed(() => (tabs.value.some((t) => t.value === picked.value) ? picked.value : tabs.value[tabs.value.length - 1].value));
watch(target, () => (picked.value = ''));

const release = computed(() => notes.releases.find((r) => r.version === shown.value) ?? null);
const blocks = computed(() => (release.value?.body.trim() ? parseMarkdown(release.value.body) : []));
const published = computed(() => (release.value?.date ? new Date(release.value.date).toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' }) : ''));
// nothing to read (could not load, or no notes for this version): one quiet row instead of a tall empty box
const compact = computed(() => !notes.loading && (!!notes.error || !blocks.value.length));

onMounted(() => void loadNotes());

async function open(url: string): Promise<void> {
  try {
    await api.openExternal(url);
  } catch (e) {
    fail('Could not open the link', e);
  }
}
</script>

<template>
  <div class="notes-wrap" :class="{ compact }">
    <div class="head">
      <div class="label">Release notes</div>
      <div v-if="tabs.length > 1" class="seg">
        <button v-for="t in tabs" :key="t.value" :class="{ on: t.value === shown }" @click="picked = t.value">
          <span>{{ t.label }}</span><span class="badge mono">{{ t.badge }}</span>
        </button>
      </div>
    </div>
    <div class="box">
      <div v-if="notes.loading" class="body"><div v-for="w in [30, 80, 65, 72, 40]" :key="w" class="sk" :style="{ width: w + '%' }" /></div>
      <div v-else-if="notes.error" class="state">
        <span class="msg">{{ notes.error }}</span>
        <button class="btn sm" @click="loadNotes(true)"><Icon :path="mdiRefresh" />Try again</button>
      </div>
      <div v-else class="body selectable">
        <template v-if="blocks.length">
          <template v-for="(b, i) in blocks" :key="i">
            <h5 v-if="b.kind === 'heading'"><template v-for="(s, j) in b.spans" :key="j"><code v-if="s.code">{{ s.text }}</code><b v-else-if="s.bold">{{ s.text }}</b><template v-else>{{ s.text }}</template></template></h5>
            <ul v-else-if="b.kind === 'list'">
              <li v-for="(item, k) in b.items" :key="k"><template v-for="(s, j) in item" :key="j"><code v-if="s.code">{{ s.text }}</code><b v-else-if="s.bold">{{ s.text }}</b><template v-else>{{ s.text }}</template></template></li>
            </ul>
            <p v-else><template v-for="(s, j) in b.spans" :key="j"><code v-if="s.code">{{ s.text }}</code><b v-else-if="s.bold">{{ s.text }}</b><template v-else>{{ s.text }}</template></template></p>
          </template>
        </template>
        <p v-else class="hint">{{ release ? 'No release notes were written for this version.' : `There is no published release for ${shown} on GitHub.` }}</p>
      </div>
      <div v-if="release && !notes.loading && !notes.error" class="foot">
        <span>Published {{ published }}</span>
        <span class="grow" />
        <button class="open" @click="open(release.url)"><Icon :path="mdiOpenInNew" :size="13" />View on GitHub</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.notes-wrap { flex: 1; min-height: 150px; display: flex; flex-direction: column; margin-top: 16px; }
.notes-wrap.compact { flex: none; min-height: 0; }
.head { display: flex; align-items: center; margin-bottom: 8px; }
.head .label { flex: 1; }
.box { flex: 1; min-height: 0; display: flex; flex-direction: column; border: 1px solid var(--border); border-radius: var(--radius-lg); background: var(--bg-raised); }
.compact .box { flex: none; }
.body { flex: 1; min-height: 0; overflow: auto; padding: 14px 16px; }
.compact .body { flex: none; padding: 11px 16px; }
.body h5 { margin: 0 0 6px; font-size: 12.5px; font-weight: 600; }
.body h5:not(:first-child) { margin-top: 14px; }
.body ul { margin: 0; padding-left: 18px; color: var(--text-2); }
.body li { margin: 3px 0; }
.body p { margin: 0 0 8px; color: var(--text-2); }
.compact .body p { margin: 0; }
.body b { color: var(--text); font-weight: 600; }
.body code { font-family: var(--mono); font-size: 11.5px; padding: 0 4px; border-radius: 3px; background: var(--bg-selected); color: var(--text); }
.sk { height: 10px; margin: 9px 0; border-radius: 2px; background: var(--bg-selected); }
.state { display: flex; align-items: center; gap: 12px; padding: 11px 16px; }
.msg { flex: 1; color: var(--text-2); }
.foot { display: flex; align-items: center; padding: 8px 16px; border-top: 1px solid var(--border); color: var(--text-3); font-size: 11.5px; }
.grow { flex: 1; }
.open { display: inline-flex; align-items: center; gap: 5px; color: var(--text-2); }
.open:hover { color: var(--text); text-decoration: underline; }
</style>
