<script lang="ts">
/** The dialogs on screen, the oldest first. */
const open: object[] = [];
</script>

<script setup lang="ts">
import { mdiClose } from '@mdi/js';
import { onBeforeUnmount } from 'vue';
import { DialogClose, DialogContent, DialogDescription, DialogOverlay, DialogPortal, DialogRoot, DialogTitle } from 'reka-ui';
import Icon from './Icon.vue';

// A modal dialog: a title bar, a scrolling body and an optional footer. Closing (X, Escape, click outside) emits `close`.
// keepOnOutside: a click beside the dialog does nothing (the X and Escape still close it)
withDefaults(defineProps<{ title: string; width?: number; closable?: boolean; flush?: boolean; keepOnOutside?: boolean }>(), { width: 520, closable: true, flush: false, keepOnOutside: false });
const emit = defineEmits<{ close: [] }>();

// A dialog opened over another one (a chart over the monitor, a question over a form) must stand above it, scrim included, so that
// the scrim darkens the dialog underneath too: every dialog open at the same time takes the next level and lifts both layers by ten.
const token = {};
const level = open.push(token) - 1;
const lift = level * 10;
onBeforeUnmount(() => open.splice(open.indexOf(token), 1));

/**
 * A dialog opens with the focus on the field that asks for it, else on the dialog itself. Left alone it goes to the first
 * control, the close button, which then wears the focus ring as if it were selected.
 */
function onOpenFocus(event: Event): void {
  event.preventDefault();
  const dialog = event.target as HTMLElement;
  // a field may have taken it already
  if (!dialog.contains(document.activeElement)) (dialog.querySelector<HTMLElement>('[autofocus]') ?? dialog).focus();
}
</script>

<template>
  <DialogRoot :open="true" @update:open="(open: boolean) => !open && emit('close')">
    <DialogPortal>
      <DialogOverlay class="scrim" :style="{ zIndex: 50 + lift }" />
      <DialogContent class="dlg" :style="{ width: width + 'px', zIndex: 51 + lift }" @open-auto-focus="onOpenFocus" @interact-outside="(e: Event) => (closable && !keepOnOutside) || e.preventDefault()"
        @escape-key-down="(e: Event) => closable || e.preventDefault()">
        <div class="dlg-head">
          <slot name="icon" />
          <DialogTitle as="h2">{{ title }}</DialogTitle>
          <slot name="head" />
          <span class="sp" />
          <DialogClose v-if="closable" class="ib sm" aria-label="Close"><Icon :path="mdiClose" /></DialogClose>
        </div>
        <DialogDescription class="sr-only" style="display: none">{{ title }}</DialogDescription>
        <div class="dlg-body" :style="flush ? { padding: 0, gap: 0 } : undefined"><slot /></div>
        <div v-if="$slots.footer" class="dlg-foot"><slot name="footer" /></div>
      </DialogContent>
    </DialogPortal>
  </DialogRoot>
</template>
