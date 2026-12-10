<script setup lang="ts">
// The app icon (.github/assets/logo.svg, drawn into the .ico by tools/AppIcon.java): a Q with a cursor tail in white on the neutral grey
// tile, which never follows the accent. `bare` draws only the glyph, with no tile, in the accent (for places where the logo sits
// straight on the page).
withDefaults(defineProps<{ size?: number; bare?: boolean }>(), { size: 24, bare: false });
</script>

<template>
  <!-- The tile view is the icon's own 48 unit canvas. The bare view is cropped to the glyph plus its stroke, with a little room. -->
  <svg class="logo" :width="size" :height="size" :viewBox="bare ? '5.75 5 38 38' : '0 0 48 48'" shape-rendering="geometricPrecision" aria-hidden="true">
    <rect v-if="!bare" width="48" height="48" rx="6" fill="#555555" />
    <g fill="none" :class="bare ? 'accent' : undefined" :stroke="bare ? undefined : '#ffffff'" :stroke-width="bare ? 3.6 : 4.6"
      stroke-linecap="round" stroke-linejoin="round">
      <circle cx="22" cy="21" r="12.5" />
      <path d="M30 39.5H40" />
    </g>
  </svg>
</template>

<style scoped>
.logo { display: block; flex: none; }
.accent { stroke: var(--accent); }
</style>
