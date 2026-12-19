<script setup lang="ts">
import { mdiCheck, mdiMinus } from '@mdi/js';
import { CheckboxIndicator, CheckboxRoot } from 'reka-ui';
import Icon from './Icon.vue';

// A checkbox drawn by us (Reka UI's CheckboxRoot underneath: keyboard, focus and aria), so it looks the same in WebView2 and
// WebKitGTK, which draw a native one differently. The default slot is the label; the whole row is the click target.
// Classes, title and so on fall through to the row. Box styling: .chk in components.css.
defineProps<{ modelValue: boolean | 'indeterminate'; disabled?: boolean }>();
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>();
</script>

<template>
  <CheckboxRoot class="check-row" :model-value="modelValue" :disabled="disabled" @update:model-value="(v) => emit('update:modelValue', v === true)">
    <span class="chk" :class="{ on: modelValue !== false }">
      <CheckboxIndicator as-child><Icon :path="modelValue === 'indeterminate' ? mdiMinus : mdiCheck" :size="12" /></CheckboxIndicator>
    </span>
    <slot />
  </CheckboxRoot>
</template>
