<script setup lang="ts">
// The app icon (.github/assets/logo.svg, drawn into the .ico by tools/AppIcon.java): the database outline in white on the neutral grey
// tile, which never follows the accent. `bare` draws only the outline, with no tile, in the accent (for places where the logo sits
// straight on the page).
withDefaults(defineProps<{ size?: number; bare?: boolean }>(), { size: 24, bare: false });
</script>

<template>
  <!-- The tile view is the icon's own 48 unit canvas, the outline placed at 1.6x and centred. The bare view is cropped to the 24 unit
       glyph box plus one unit of room for the stroke on every side. -->
  <svg class="logo" :width="size" :height="size" :viewBox="bare ? '-1 -1 26 26' : '0 0 48 48'" shape-rendering="geometricPrecision" aria-hidden="true">
    <rect v-if="!bare" width="48" height="48" rx="6" fill="#555555" />
    <g :transform="bare ? undefined : 'translate(4 4.96) scale(1.6)'" fill="none" :class="bare ? 'accent' : undefined" :stroke="bare ? undefined : '#ffffff'"
      :stroke-width="bare ? 1.7 : 2.5" stroke-linecap="round" stroke-linejoin="round">
      <ellipse cx="12" cy="5" rx="9" ry="3" />
      <path d="M3 5V19A9 3 0 0 0 15 21.84" />
      <path d="M21 5V8" />
      <path d="M21 12L18 17H22L19 22" />
      <path d="M3 12A9 3 0 0 0 14.59 14.87" />
    </g>
  </svg>
</template>

<style scoped>
.logo { display: block; flex: none; }
.accent { stroke: var(--accent); }
</style>
