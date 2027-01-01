import { reactive, watch } from 'vue';

// Small shared UI state: toasts, a confirmation dialog, and the saved UI preferences.
import { api } from './api';

export interface Toast {
  id: number;
  kind: 'info' | 'ok' | 'error';
  title: string;
  text?: string;
  /** Buttons under the text. A toast with buttons stays until it is dismissed or acted on. */
  actions?: { label: string; run: () => void; primary?: boolean }[];
  /** 0 to 1 draws a progress bar; null a bar that has no end yet. */
  progress?: number | null;
}

export const toasts = reactive<Toast[]>([]);
let nextToast = 1;

export function toast(kind: Toast['kind'], title: string, text?: string, extra?: Pick<Toast, 'actions' | 'progress'>): number {
  const item: Toast = { id: nextToast++, kind, title, text, ...extra };
  toasts.push(item);
  if (!extra?.actions && extra?.progress === undefined) setTimeout(() => dismissToast(item.id), kind === 'error' ? 9000 : 4000);
  return item.id;
}

/** Changes a toast that is still on screen (a download's progress, the buttons that come when it is done). */
export function changeToast(id: number, patch: Partial<Omit<Toast, 'id'>>): void {
  const item = toasts.find((t) => t.id === id);
  if (item) Object.assign(item, patch);
}

export function dismissToast(id: number): void {
  const index = toasts.findIndex((t) => t.id === id);
  if (index >= 0) toasts.splice(index, 1);
}

export function errorText(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

export function fail(title: string, e: unknown): void {
  toast('error', title, errorText(e));
}

// ---- confirm ------------------------------------------------------------------------------------------------------

export const confirmState = reactive({
  open: false,
  title: '',
  text: '',
  action: 'Confirm',
  danger: false,
  resolve: null as null | ((ok: boolean) => void),
});

export function confirm(title: string, text: string, action = 'Confirm', danger = false): Promise<boolean> {
  return new Promise((resolve) => {
    Object.assign(confirmState, { open: true, title, text, action, danger, resolve });
  });
}

export function answerConfirm(ok: boolean): void {
  const resolve = confirmState.resolve;
  confirmState.open = false;
  confirmState.resolve = null;
  resolve?.(ok);
}

// ---- an open transaction: commit, roll back or back out --------------------------------------------------------------

export type TxAnswer = 'commit' | 'rollback';

export const txAsk = reactive({
  open: false,
  title: '',
  text: '',
  verb: 'close',
  resolve: null as null | ((answer: TxAnswer | null) => void),
});

/** Asks what to do with changes waiting in a transaction before something ends it; null = the user backed out. */
export function askTransaction(title: string, text: string, verb: string): Promise<TxAnswer | null> {
  return new Promise((resolve) => {
    Object.assign(txAsk, { open: true, title, text, verb, resolve });
  });
}

export function answerTransaction(answer: TxAnswer | null): void {
  const resolve = txAsk.resolve;
  txAsk.open = false;
  txAsk.resolve = null;
  resolve?.(answer);
}

// ---- remembered UI preferences ------------------------------------------------------------------------------------

const saved = window.__QUERYEXE__?.ui ?? {};

export const prefs = reactive({
  treeWidth: typeof saved.treeWidth === 'number' ? saved.treeWidth : 256,
  resultHeight: typeof saved.resultHeight === 'number' ? saved.resultHeight : 300,
  terminalHeight: typeof saved.terminalHeight === 'number' ? saved.terminalHeight : 260,
  terminalFontSize: typeof saved.terminalFontSize === 'number' ? saved.terminalFontSize : 13,
  /** The id of the shell the + button opens; empty is the system's first. */
  terminalShell: typeof saved.terminalShell === 'string' ? saved.terminalShell : '',
  /** Look for a new release a while after start-up (at most twice a day). */
  autoUpdateCheck: saved.autoUpdateCheck !== false,
  connectionsView: (saved.connectionsView === 'list' ? 'list' : 'grid') as 'grid' | 'list',
  editorFontSize: typeof saved.editorFontSize === 'number' ? saved.editorFontSize : 13,
  wordWrap: saved.wordWrap === true,
  /** The coloured bar on top of the front query tab, in the colour of its connection or folder. On unless turned off. */
  tabStrip: saved.tabStrip !== false,
  /** 'all': every connection is a root of the tree. 'focus': one connection at a time fills the tree, with a way back. */
  treeMode: (saved.treeMode === 'focus' ? 'focus' : 'all') as 'all' | 'focus',
  /** The code colours: 'auto' follows the theme (classic in light, vivid in dark), or one palette in both. */
  // 'intellij' is what the vivid palette was saved as before its rename
  syntax: (saved.syntax === 'intellij' ? 'vivid' : saved.syntax === 'classic' || saved.syntax === 'vivid' ? saved.syntax : 'auto') as 'auto' | 'classic' | 'vivid',
});

// tokens.css picks the palette from data-syntax; without it the colours follow the theme
watch(() => prefs.syntax, (syntax) => {
  if (syntax === 'auto') delete document.documentElement.dataset.syntax;
  else document.documentElement.dataset.syntax = syntax;
}, { immediate: true });

export function savePref<K extends keyof typeof prefs>(key: K, value: (typeof prefs)[K]): void {
  prefs[key] = value;
  api.setUi(key, value as string | number | boolean).catch((e) => console.warn('Could not save the setting:', e));
}

// ---- prompt (one line of text) ------------------------------------------------------------------------------------

export const promptState = reactive({
  open: false,
  title: '',
  label: '',
  value: '',
  action: 'OK',
  resolve: null as null | ((value: string | null) => void),
});

export function prompt(title: string, label: string, value = '', action = 'OK'): Promise<string | null> {
  return new Promise((resolve) => {
    Object.assign(promptState, { open: true, title, label, value, action, resolve });
  });
}

export function answerPrompt(value: string | null): void {
  const resolve = promptState.resolve;
  promptState.open = false;
  promptState.resolve = null;
  resolve?.(value);
}

// ---- new folder (a name and a colour) ----------------------------------------------------------------------------

export interface FolderAnswer {
  name: string;
  color: string | null;
}

export const folderState = reactive({
  open: false,
  name: '',
  color: null as string | null,
  resolve: null as null | ((answer: FolderAnswer | null) => void),
});

export function askFolder(): Promise<FolderAnswer | null> {
  return new Promise((resolve) => {
    Object.assign(folderState, { open: true, name: '', color: null, resolve });
  });
}

export function answerFolder(answer: FolderAnswer | null): void {
  const resolve = folderState.resolve;
  folderState.open = false;
  folderState.resolve = null;
  resolve?.(answer);
}

/** The two letters shown for an engine (tree, menus). */
export function engineBadge(type: string): string {
  return ({ PostgreSQL: 'PG', MySQL: 'MY', MariaDB: 'MA', SQLServer: 'MS', SQLite: 'SQ', H2: 'H2', Redis: 'RD' } as Record<string, string>)[type] ?? type.slice(0, 2).toUpperCase();
}

/** A long name cut in the middle: names often differ only at the end ("billing-prod", "billing-test"). */
export function shortName(name: string, max = 20): string {
  if (name.length <= max) return name;
  const head = Math.ceil((max - 1) / 2);
  return name.slice(0, head).trimEnd() + '…' + name.slice(name.length - (max - 1 - head)).trimStart();
}
