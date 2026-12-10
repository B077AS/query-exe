<script setup lang="ts">
import { mdiContentCopy, mdiContentCut, mdiContentPaste, mdiSelectAll } from '@mdi/js';
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue';
import { api } from '../api';
import Icon from './Icon.vue';

// One right-click menu for every text field in the app (Cut, Copy, Paste, Select all). The code editor and the result grid have
// menus of their own and are left alone. This menu never takes the focus: a text field hides its selection the moment it loses
// the focus, so the field stays focused (and its selection visible) the whole time the menu is open.
type Field = HTMLInputElement | HTMLTextAreaElement;
const TEXT_TYPES = new Set(['text', 'search', 'url', 'tel', 'email', 'password', 'number', '']);

const open = ref(false);
const menu = ref<HTMLElement>();
const pos = ref({ x: 0, y: 0 });
const field = ref<Field | null>(null);
const hasSelection = ref(false);
const editable = ref(true);
const secret = ref(false);
const hasText = ref(false);
const hot = ref(-1);

const items = computed(() => [
  { label: 'Cut', icon: mdiContentCut, key: 'Ctrl X', off: !editable.value || !hasSelection.value || secret.value, run: () => copy(true) },
  { label: 'Copy', icon: mdiContentCopy, key: 'Ctrl C', off: !hasSelection.value || secret.value, run: () => copy(false) },
  { label: 'Paste', icon: mdiContentPaste, key: 'Ctrl V', off: !editable.value, run: paste },
  { label: 'Select all', icon: mdiSelectAll, key: 'Ctrl A', off: !hasText.value, run: () => field.value?.select() },
]);

function onContextMenu(event: MouseEvent): void {
  if (event.defaultPrevented || !(event.target instanceof HTMLElement)) return;
  const target = event.target.closest('input, textarea') as Field | null;
  if (!target || target.closest('.cm-content') || (target instanceof HTMLInputElement && !TEXT_TYPES.has(target.type))) return;
  event.preventDefault();
  field.value = target;
  // a field that is not the one being edited gets focused and selected, like in most desktop apps; one with the caret in it is left alone
  if (document.activeElement !== target && !target.disabled) {
    target.focus({ preventScroll: true });
    target.select();
  }
  hasSelection.value = (target.selectionEnd ?? 0) > (target.selectionStart ?? 0);
  editable.value = !target.readOnly && !target.disabled;
  secret.value = target instanceof HTMLInputElement && target.type === 'password';
  hasText.value = target.value.length > 0;
  hot.value = -1;
  pos.value = { x: event.clientX, y: event.clientY };
  open.value = true;
  // keep the menu inside the window
  void nextTick(() => {
    const box = menu.value?.getBoundingClientRect();
    if (box) pos.value = { x: Math.max(4, Math.min(event.clientX, innerWidth - box.width - 4)), y: Math.max(4, Math.min(event.clientY, innerHeight - box.height - 4)) };
  });
}

/** Right-clicking must not move the caret or collapse the selection, as the browser would for a click elsewhere in the field. */
function onMouseDown(event: MouseEvent): void {
  if (event.button === 2 && event.target instanceof HTMLElement && event.target.closest('input, textarea')) event.preventDefault();
}

function close(): void {
  open.value = false;
}

function outside(event: Event): void {
  if (open.value && !menu.value?.contains(event.target as Node)) close();
}

function onKey(event: KeyboardEvent): void {
  if (!open.value) return;
  const move = event.key === 'ArrowDown' ? 1 : event.key === 'ArrowUp' ? -1 : 0;
  if (event.key === 'Escape') {
    event.preventDefault();
    event.stopPropagation(); // the dialog under the menu stays open
    close();
  } else if (move !== 0) {
    event.preventDefault();
    for (let i = 1; i <= items.value.length; i++) {
      const next = (hot.value + move * i + items.value.length * 4) % items.value.length;
      if (!items.value[next].off) { hot.value = next; break; }
    }
  } else if (event.key === 'Enter' && hot.value >= 0) {
    event.preventDefault();
    choose(hot.value);
  } else {
    close();
  }
}

function choose(i: number): void {
  const item = items.value[i];
  if (item.off) return;
  close();
  field.value?.focus({ preventScroll: true });
  void item.run();
}

onMounted(() => {
  document.addEventListener('contextmenu', onContextMenu);
  document.addEventListener('mousedown', onMouseDown, true);
  document.addEventListener('pointerdown', outside, true);
  document.addEventListener('keydown', onKey, true);
  addEventListener('blur', close);
  addEventListener('resize', close);
  document.addEventListener('scroll', close, true);
});
onBeforeUnmount(() => {
  document.removeEventListener('contextmenu', onContextMenu);
  document.removeEventListener('mousedown', onMouseDown, true);
  document.removeEventListener('pointerdown', outside, true);
  document.removeEventListener('keydown', onKey, true);
  removeEventListener('blur', close);
  removeEventListener('resize', close);
  document.removeEventListener('scroll', close, true);
});

/** execCommand keeps the field's undo history and fires the input event that v-model listens to. */
function insert(text: string): void {
  const f = field.value;
  if (!f) return;
  if (!document.execCommand('insertText', false, text)) {
    f.setRangeText(text, f.selectionStart ?? 0, f.selectionEnd ?? 0, 'end');
    f.dispatchEvent(new Event('input', { bubbles: true }));
  }
}

async function copy(cut: boolean): Promise<void> {
  const f = field.value;
  const text = f ? f.value.slice(f.selectionStart ?? 0, f.selectionEnd ?? 0) : '';
  if (!text) return;
  await navigator.clipboard.writeText(text);
  if (cut && editable.value) insert('');
}

async function paste(): Promise<void> {
  // the web view does not let the page read the clipboard (its permission request is denied), so Java reads it
  const text = await api.readClipboardText().catch(() => '');
  if (text) insert(text);
}
</script>

<template>
  <Teleport to="body">
    <!-- pointerdown is stopped here so that a dialog underneath does not take a click on the menu for a click outside it; mousedown is
         prevented so that the field keeps the focus -->
    <div v-if="open" ref="menu" class="menu" role="menu" :style="{ position: 'fixed', left: pos.x + 'px', top: pos.y + 'px', minWidth: '148px', zIndex: 300 }"
      @pointerdown.stop @mousedown.prevent @contextmenu.prevent>
      <div v-for="(item, i) in items" :key="item.label" class="menu-item" role="menuitem" :data-highlighted="hot === i && !item.off ? '' : undefined"
        :data-disabled="item.off ? '' : undefined" @mouseenter="hot = i" @mouseleave="hot = -1" @click="choose(i)">
        <Icon :path="item.icon" /> {{ item.label }} <span class="shortcut">{{ item.key }}</span>
      </div>
    </div>
  </Teleport>
</template>
