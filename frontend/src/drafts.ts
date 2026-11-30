import { watch } from 'vue';
import { api, type SavedTabs } from './api';
import { fail } from './ui';

// Autosave of the open tabs. Every change is written shortly after the typing stops (and at least every few seconds while
// it goes on), one write at a time so an older state can never land after a newer one.

const IDLE_MS = 500;
const MAX_WAIT_MS = 3000;

let snapshot: (() => SavedTabs) | null = null;
let timer: number | undefined;
/** When the oldest change that is not written yet was made. */
let waitingSince: number | null = null;
let written = '';
let failing = false;
let queue: Promise<boolean> = Promise.resolve(true);

async function write(): Promise<boolean> {
  const state = snapshot!();
  const json = JSON.stringify(state);
  if (json === written) return true;
  try {
    await api.saveTabs(state);
    written = json;
    failing = false;
    return true;
  } catch (e) {
    // said once, not on every key press while the disk stays full or the folder read-only
    if (!failing) fail('Could not autosave the tabs', e);
    failing = true;
    return false;
  }
}

/** Writes what is open now. False when it is not safely on disk (or autosave never started). */
export function flushDrafts(): Promise<boolean> {
  window.clearTimeout(timer);
  waitingSince = null;
  if (!snapshot) return Promise.resolve(false);
  queue = queue.then(write);
  return queue;
}

function schedule(): void {
  const now = Date.now();
  waitingSince ??= now;
  window.clearTimeout(timer);
  timer = window.setTimeout(() => void flushDrafts(), Math.max(0, Math.min(IDLE_MS, waitingSince + MAX_WAIT_MS - now)));
}

/** Starts following the tabs; `read` must read everything it saves, so that Vue sees what to watch. */
export function startAutosave(read: () => SavedTabs): void {
  snapshot = read;
  watch(read, schedule);
}
