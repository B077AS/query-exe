import { ref, watch } from 'vue';
import type { TextStyle } from '../api';

// How the text view draws a result. It is the user's taste, not the result's: every text view shows the one picked last.

export const TEXT_STYLES: { value: TextStyle; label: string }[] = [{ value: 'mysql', label: 'MySQL' }, { value: 'psql', label: 'psql' }, { value: 'box', label: 'Box' }];

function stored(): TextStyle {
  try {
    const value = localStorage.getItem('textStyle');
    return TEXT_STYLES.find((s) => s.value === value)?.value ?? 'mysql';
  } catch {
    return 'mysql';
  }
}

export const textStyle = ref<TextStyle>(stored());

watch(textStyle, (value) => {
  try {
    localStorage.setItem('textStyle', value);
  } catch {
    // remembering it is only a convenience
  }
});
