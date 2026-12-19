import { reactive } from 'vue';
import { api } from './api';
import { onEvent } from './jolt';
import { mayQuitNow } from './store';
import { changeToast, dismissToast, errorText, fail, prefs, toast } from './ui';

// Updating the installed copy (jpack, on the Java side). Nothing happens by itself except one quiet look for a newer release a while
// after start-up, on every launch; downloading and restarting are always the user's decision.

export const updates = reactive({
  /** False in a build folder, or a copy whose folder cannot be written to; `reason` says which. */
  supported: false,
  reason: '',
  current: '',
  lastChecked: 0,
  checking: false,
  /** A newer release than the installed one exists. */
  available: false,
  latest: '',
  size: 0,
  downloading: false,
  received: 0,
  total: 0,
  /** The version that is downloaded and waits for a restart ('' = none). */
  ready: '',
  error: '',
});

/** How long after start-up the quiet check waits, so it never competes with the window appearing. */
const QUIET_DELAY_MS = 20_000;

let availableToast = 0;
let announcedReady = '';

export async function initUpdates(): Promise<void> {
  onEvent<{ received: number; total: number }>('update.progress', (p) => {
    updates.received = p.received;
    updates.total = p.total;
  });
  onEvent<{ version: string }>('update.ready', (p) => {
    updates.ready = p.version;
  });
  try {
    const s = await api.updateStatus();
    updates.supported = s.supported;
    updates.reason = s.reason ?? '';
    updates.current = s.version ?? '';
    updates.lastChecked = s.lastChecked ?? 0;
    updates.ready = s.downloaded ?? '';
  } catch (e) {
    updates.supported = false;
    updates.reason = errorText(e);
    return;
  }
  if (!updates.supported) return;
  if (updates.ready) announceReady();
  else if (prefs.autoUpdateCheck) setTimeout(() => void checkForUpdate(true), QUIET_DELAY_MS);
}

/** Asks whether a newer release exists. `auto` is the quiet check: it says nothing unless there is something to do. */
export async function checkForUpdate(auto = false): Promise<void> {
  if (updates.checking || updates.downloading) return;
  updates.checking = true;
  updates.error = '';
  try {
    const r = await api.updateCheck();
    updates.lastChecked = Date.now();
    updates.available = !!r.available;
    updates.latest = r.version ?? '';
    updates.size = r.size ?? 0;
    if (r.downloaded && updates.latest) updates.ready = updates.latest;
    if (updates.ready) announceReady();
    else if (updates.available) announceAvailable();
    else if (!auto) toast('ok', 'QueryExe is up to date', `Version ${updates.current}`);
  } catch (e) {
    updates.error = errorText(e);
    if (!auto) fail('Could not check for updates', e);
  } finally {
    updates.checking = false;
  }
}

function announceAvailable(): void {
  if (availableToast) return;
  availableToast = toast('info', `QueryExe ${updates.latest} is available`, `You have ${updates.current}. It downloads in the background; nothing changes until you restart.`, {
    actions: [
      { label: 'Download', primary: true, run: () => void downloadUpdate() },
      { label: 'Later', run: () => { dismissToast(availableToast); availableToast = 0; } },
    ],
  });
}

export async function downloadUpdate(): Promise<void> {
  if (updates.downloading || updates.ready) return;
  updates.downloading = true;
  updates.received = 0;
  updates.total = 0;
  updates.error = '';
  const title = `Downloading QueryExe ${updates.latest}`;
  let id = availableToast;
  if (id) changeToast(id, { title, text: undefined, actions: undefined, progress: null });
  else id = toast('info', title, undefined, { progress: null });
  availableToast = id;
  const watch = setInterval(() => {
    if (updates.total > 0) changeToast(id, { progress: updates.received / updates.total });
  }, 200);
  try {
    const r = await api.updateDownload();
    updates.ready = r.version || updates.latest;
    dismissToast(id);
    availableToast = 0;
    announceReady();
  } catch (e) {
    updates.error = errorText(e);
    dismissToast(id);
    availableToast = 0;
    fail('The update could not be downloaded', e);
  } finally {
    clearInterval(watch);
    updates.downloading = false;
  }
}

function announceReady(): void {
  if (announcedReady === updates.ready) return;
  announcedReady = updates.ready;
  let id = 0;
  id = toast('ok', `QueryExe ${updates.ready} is ready`, 'Restart to finish updating. Your connections and open tabs come back as they were.', {
    actions: [{ label: 'Restart now', primary: true, run: () => void restartToUpdate() }, { label: 'Later', run: () => dismissToast(id) }],
  });
}

/** Asks what closing the window would lose (unsaved work, open transactions), then restarts into the new version. */
export async function restartToUpdate(): Promise<void> {
  if (!(await mayQuitNow())) return;
  try {
    await api.updateRestart();
  } catch (e) {
    fail('Could not restart', e);
  }
}

// ---- release notes (the published GitHub releases, shown in Settings → Updates)

export interface ReleaseNote {
  version: string;
  date: string;
  body: string;
  url: string;
}

export const notes = reactive({ loading: false, loaded: false, error: '', releases: [] as ReleaseNote[] });

export async function loadNotes(refresh = false): Promise<void> {
  if (notes.loading || (notes.loaded && !refresh)) return;
  notes.loading = true;
  notes.error = '';
  try {
    notes.releases = (await api.updateNotes(refresh)).releases;
    notes.loaded = true;
  } catch (e) {
    notes.error = errorText(e);
  } finally {
    notes.loading = false;
  }
}
