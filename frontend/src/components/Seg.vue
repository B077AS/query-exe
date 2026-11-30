<script setup lang="ts" generic="T extends string">
import Icon from './Icon.vue';

// A switch between a few views (styled by .seg in components.css).
defineProps<{ modelValue: T; options: { value: T; label: string; icon?: string; count?: number }[]; disabled?: boolean }>();
const emit = defineEmits<{ 'update:modelValue': [value: T] }>();
</script>

<template>
  <div class="seg">
    <button v-for="o in options" :key="o.value" :class="{ on: o.value === modelValue }" :disabled="disabled" @click="emit('update:modelValue', o.value)">
      <Icon v-if="o.icon" :path="o.icon" />
      <span>{{ o.label }}</span>
      <span v-if="o.count !== undefined" class="badge">{{ o.count }}</span>
    </button>
  </div>
</template>
