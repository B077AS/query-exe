<script setup lang="ts">
import { mdiChevronDown, mdiConsole, mdiTableLarge } from '@mdi/js';
import { DropdownMenuContent, DropdownMenuItem, DropdownMenuPortal, DropdownMenuRoot, DropdownMenuTrigger } from 'reka-ui';
import { computed } from 'vue';
import type { GridSnapshot } from '../api';
import { TEXT_STYLES, textStyle } from '../grid/textStyle';
import { viewOf } from '../grid/view';
import Icon from './Icon.vue';

// Grid or text, for the result in front: two small icons, and in text view the style it is drawn in.
const props = defineProps<{ grid: GridSnapshot }>();

const view = computed(() => viewOf(props.grid));
const styleLabel = computed(() => TEXT_STYLES.find((s) => s.value === textStyle.value)!.label);
</script>

<template>
  <div class="switch">
    <DropdownMenuRoot v-if="view.asText && grid.source !== 'redis'">
      <DropdownMenuTrigger class="style" title="Text style">{{ styleLabel }}<Icon :path="mdiChevronDown" :size="13" /></DropdownMenuTrigger>
      <DropdownMenuPortal>
        <DropdownMenuContent class="menu flat" align="end" :side-offset="4">
          <DropdownMenuItem v-for="s in TEXT_STYLES" :key="s.value" class="menu-item" :class="{ on: s.value === textStyle }" @select="textStyle = s.value">{{ s.label }}</DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenuPortal>
    </DropdownMenuRoot>
    <button class="ib sm" :class="{ active: !view.asText }" title="Show as a grid" :aria-pressed="!view.asText" @click="view.asText = false"><Icon :path="mdiTableLarge" :size="15" /></button>
    <button class="ib sm" :class="{ active: view.asText }" title="Show as text, like a command line client" :aria-pressed="view.asText" @click="view.asText = true"><Icon :path="mdiConsole" :size="15" /></button>
  </div>
</template>

<style scoped>
.switch { display: flex; align-items: center; gap: 2px; flex: none; }
.style { display: flex; align-items: center; gap: 3px; height: 22px; padding: 0 4px 0 7px; margin-right: 4px; border-radius: var(--radius); color: var(--text-3); font-size: 11.5px; }
.style:hover, .style[data-state='open'] { background: var(--bg-hover); color: var(--text); }
</style>
