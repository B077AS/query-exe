<script setup lang="ts">
// Settings → Updates: the release notes of the installed version and, when there is one, of the newer release (from GitHub). The box
// takes all the room the page has left and scrolls inside itself; with nothing to read it shrinks to one row.
import { mdiArrowExpand, mdiOpenInNew, mdiRefresh } from '@mdi/js';
import { computed, onMounted, ref, watch } from 'vue';
import { api } from '../api';
import { parseMarkdown } from '../markdown';
import { fail } from '../ui';
import { loadNotes, notes, updates } from '../updates';
import AppDialog from './AppDialog.vue';
import Icon from './Icon.vue';
import ReleaseBody from './ReleaseBody.vue';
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

const reading = ref(false);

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
      <button v-if="blocks.length && !notes.loading && !notes.error" class="ib sm read" title="Read in a larger window" aria-label="Read in a larger window" @click="reading = true"><Icon :path="mdiArrowExpand" /></button>
    </div>
    <div class="box">
      <div v-if="notes.loading" class="body"><div v-for="w in [30, 80, 65, 72, 40]" :key="w" class="sk" :style="{ width: w + '%' }" /></div>
      <div v-else-if="notes.error" class="state">
        <span class="msg">{{ notes.error }}</span>
        <button class="btn sm" @click="loadNotes(true)"><Icon :path="mdiRefresh" />Try again</button>
      </div>
      <div v-else class="body selectable">
        <template v-if="blocks.length">
          <ReleaseBody :blocks="blocks" />
        </template>
        <p v-else class="hint">{{ release ? 'No release notes were written for this version.' : `There is no published release for ${shown} on GitHub.` }}</p>
      </div>
      <div v-if="release && !notes.loading && !notes.error" class="foot">
        <span>Published {{ published }}</span>
        <span class="grow" />
        <button class="open" @click="open(release.url)"><Icon :path="mdiOpenInNew" :size="13" />View on GitHub</button>
      </div>
    </div>
    <AppDialog v-if="reading" :title="`Release notes ${shown}`" :width="760" @close="reading = false">
      <div class="reader selectable"><ReleaseBody :blocks="blocks" /></div>
      <template #footer>
        <span class="published">Published {{ published }}</span>
        <span class="grow" />
        <button v-if="release" class="open" @click="open(release.url)"><Icon :path="mdiOpenInNew" :size="13" />View on GitHub</button>
      </template>
    </AppDialog>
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
.body p { margin: 0 0 8px; color: var(--text-2); }
.compact .body p { margin: 0; }
.sk { height: 10px; margin: 9px 0; border-radius: 2px; background: var(--bg-selected); }
.state { display: flex; align-items: center; gap: 12px; padding: 11px 16px; }
.msg { flex: 1; color: var(--text-2); }
.foot { display: flex; align-items: center; padding: 8px 16px; border-top: 1px solid var(--border); color: var(--text-3); font-size: 11.5px; }
.grow { flex: 1; }
.read { margin-left: 8px; }
.reader { font-size: 13px; line-height: 1.55; }
.published { color: var(--text-3); font-size: 11.5px; }
.open { display: inline-flex; align-items: center; gap: 5px; color: var(--text-2); }
.open:hover { color: var(--text); text-decoration: underline; }
</style>
