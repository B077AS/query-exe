// The terminal panel's state and what the rest of the page asks of it. Jolt runs the programs (jolt.terminal, Java starts the
// database clients, SSH and the agent: see api.ts), xterm.js draws them. The xterm objects stay outside the reactive state.
import { FitAddon } from '@xterm/addon-fit';
import { Terminal } from '@xterm/xterm';
import { nextTick, reactive, watch } from 'vue';
import { api, type TerminalProgram } from './api';
import { dialogs, infoOf } from './store';
import { scheme, theme } from './theme';
import { confirm, dismissToast, fail, prefs, toast } from './ui';

export interface Shell { id: string; name: string }

interface Session {
  shell: Shell;
  attach(term: Terminal): unknown;
  write(data: string): void;
  onExit(callback: (code: number) => void): void;
  close(): void;
}

interface JoltTerminals {
  shells(): Promise<Shell[]>;
  open(id?: string): Promise<Session>;
  onOpen(callback: (session: Session) => void): void;
}

export type TerminalKind = 'shell' | 'db' | 'ssh' | 'agent';

export interface TerminalTab {
  key: number;
  name: string;
  kind: TerminalKind;
  /** The connection of a database or SSH terminal; empty for the others. */
  connectionId: string;
  exit: number | null;
}

interface Running {
  session: Session;
  term: Terminal;
  fit: FitAddon;
  opened: boolean;
  /** When the program last printed, 0 before it has. */
  printed: number;
}

export const panel = reactive({
  supported: false,
  open: false,
  maximized: false,
  active: 0,
  tabs: [] as TerminalTab[],
  shells: [] as Shell[],
  programs: [] as TerminalProgram[],
  /** Where new shells start; null is the home folder. */
  directory: null as string | null,
});

const running = new Map<number, Running>();
const waiting = new Map<string, (key: number) => void>();
let nextKey = 1;

const jolt = (): JoltTerminals | undefined => (window as unknown as { jolt?: { terminal?: JoltTerminals } }).jolt?.terminal;

export const programPath = (name: string): string | null => panel.programs.find((p) => p.name === name)?.path ?? null;

/** The client a connection of this engine opens in, or null when there is none. */
export function clientOf(engine: string): string | null {
  const names: Record<string, string[]> = { PostgreSQL: ['psql'], MySQL: ['mysql'], MariaDB: ['mariadb', 'mysql'], SQLServer: ['sqlcmd'], SQLite: ['sqlite3'], Redis: ['redis-cli'] };
  const candidates = names[engine];
  if (!candidates) return null;
  return candidates.find((n) => programPath(n)) ?? candidates[0];
}

// ---- the look ------------------------------------------------------------------------------------------------------

const css = (name: string): string => getComputedStyle(document.documentElement).getPropertyValue(name).trim();

function colors() {
  const dark = scheme.value === 'dark';
  return {
    background: css('--bg'), foreground: css('--text'), cursor: css('--accent'), cursorAccent: css('--bg'),
    selectionBackground: dark ? '#214283' : '#c7d7f7',
    // the default yellows, whites and greens cannot be read on a light background
    ...(dark ? {} : { yellow: '#8a6100', brightYellow: '#8a6100', white: '#55554f', brightWhite: '#1c1c1a', green: '#2f7d3f', brightGreen: '#2f7d3f', cyan: '#0b7a8a', brightCyan: '#0b7a8a' }),
  };
}

// one frame later: theme.ts has set the CSS variables by then
watch([scheme, () => theme.accent], () => requestAnimationFrame(() => running.forEach((r) => (r.term.options.theme = colors()))));
watch(() => prefs.terminalFontSize, (size) => {
  running.forEach((r) => (r.term.options.fontSize = size));
  fitActive();
});

// ---- tabs ----------------------------------------------------------------------------------------------------------

export function fitActive(): void {
  const r = running.get(panel.active);
  // a hidden terminal has no size to measure
  if (r?.opened && panel.open && r.term.element?.offsetParent) r.fit.fit();
}

export function focusActive(): void {
  running.get(panel.active)?.term.focus();
}

export function select(key: number): void {
  panel.active = key;
  panel.open = true;
  void nextTick(() => {
    fitActive();
    focusActive();
  });
}

function adopt(session: Session): void {
  const id = session.shell.id;
  const kind: TerminalKind = id === 'agent' ? 'agent' : id.startsWith('db:') ? 'db' : id.startsWith('ssh:') ? 'ssh' : 'shell';
  const term = new Terminal({ fontFamily: css('--mono'), fontSize: prefs.terminalFontSize, theme: colors(), cursorBlink: true, scrollback: 5000 });
  const fit = new FitAddon();
  term.loadAddon(fit);
  term.attachCustomKeyEventHandler((e) => {
    if (e.type !== 'keydown' || !e.ctrlKey || e.altKey) return true;
    if (e.code === 'Backquote') return false; // the app's toggle
    const key = e.key.toLowerCase();
    if (key === 'c' && term.hasSelection()) {
      copySelection(term);
      e.preventDefault();
      return false;
    }
    return key !== 'v'; // the browser's own paste event reaches xterm
  });
  const key = nextKey++;
  const r: Running = { session, term, fit, opened: false, printed: 0 };
  running.set(key, r);
  term.onWriteParsed(() => (r.printed = Date.now()));
  panel.tabs.push({ key, name: session.shell.name, kind, connectionId: kind === 'db' || kind === 'ssh' ? id.slice(id.indexOf(':') + 1) : '', exit: null });
  session.onExit((code) => {
    const tab = panel.tabs.find((t) => t.key === key);
    if (!tab) return;
    tab.exit = code;
    term.write(`\r\n\x1b[2m[ended with ${code}]\x1b[0m\r\n`);
  });
  select(key);
  waiting.get(id)?.(key);
  waiting.delete(id);
}

/** Puts a terminal on screen, once its element exists and is visible. */
export function mount(key: number, element: HTMLElement): void {
  const r = running.get(key);
  if (!r || r.opened) return;
  r.opened = true;
  r.term.open(element);
  r.fit.fit();
  r.session.attach(r.term);
  if (panel.active === key) r.term.focus();
}

/** Closes a tab, which ends its program. A database or SSH session that is still running is asked about first. */
export async function closeTerminal(key: number): Promise<void> {
  const tab = panel.tabs.find((t) => t.key === key);
  if (!tab) return;
  if ((tab.kind === 'db' || tab.kind === 'ssh') && tab.exit === null) {
    const name = infoOf(tab.connectionId)?.name;
    const on = name ? ` on "${name}"` : '';
    const text = tab.kind === 'db'
      ? `The session${on} ends. An unfinished transaction is rolled back, but a statement that is still running may finish.`
      : `The SSH session${on} ends, and programs running in it are usually stopped.`;
    if (!(await confirm(`Close ${tab.name}?`, text, 'Close', true))) {
      focusActive();
      return;
    }
  }
  // looked up now: tabs may have changed while the question was open
  const index = panel.tabs.findIndex((t) => t.key === key);
  if (index < 0) return;
  running.get(key)?.session.close();
  running.get(key)?.term.dispose();
  running.delete(key);
  panel.tabs.splice(index, 1);
  if (panel.tabs.length === 0) {
    panel.open = false;
    panel.maximized = false;
  } else if (panel.active === key) {
    select(panel.tabs[Math.min(index, panel.tabs.length - 1)].key);
  }
}

// ---- opening -------------------------------------------------------------------------------------------------------

export async function openShell(id?: string): Promise<void> {
  const terminals = jolt();
  if (!terminals) return;
  const wanted = id ?? (panel.shells.some((s) => s.id === prefs.terminalShell) ? prefs.terminalShell : undefined);
  try {
    adopt(await terminals.open(wanted));
  } catch (e) {
    fail('Could not open a terminal', e);
  }
}

export function togglePanel(): void {
  if (!panel.supported) return;
  if (panel.open) {
    panel.open = false;
    panel.maximized = false;
  } else if (panel.tabs.length === 0) {
    panel.open = true;
    void openShell();
  } else {
    select(panel.active);
  }
}

function showSettings(section: 'terminal' | 'agents'): void {
  dialogs.settingsSection = section;
  dialogs.settings = true;
}

function missing(program: string): void {
  const id: number = toast('error', `${program} was not found`, 'Install it, or point QueryExe at the program.', {
    actions: [
      { label: 'Choose program', primary: true, run: () => { dismissToast(id); void chooseProgram(program); } },
      { label: 'Open a shell', run: () => { dismissToast(id); void openShell(); } },
    ],
  });
}

/** A terminal Java starts arrives through onOpen; this waits for the one with this shell id. */
async function started(id: string, request: () => Promise<boolean>): Promise<number | null> {
  const arrival = new Promise<number>((resolve) => waiting.set(id, resolve));
  if (!(await request())) {
    waiting.delete(id);
    return null;
  }
  const timeout = new Promise<null>((resolve) => setTimeout(resolve, 10000, null));
  return Promise.race([arrival, timeout]);
}

async function openRemote(kind: 'db' | 'ssh', connectionId: string): Promise<number | null> {
  try {
    return await started(`${kind}:${connectionId}`, async () => {
      const answer = kind === 'db' ? await api.openClientTerminal(connectionId) : await api.openSshTerminal(connectionId);
      if (answer.missing) missing(answer.missing);
      return !answer.missing;
    });
  } catch (e) {
    fail(kind === 'db' ? 'Could not open the database client' : 'Could not open the SSH shell', e);
    return null;
  }
}

export const openClient = (connectionId: string): Promise<number | null> => openRemote('db', connectionId);
export const openSsh = (connectionId: string): Promise<number | null> => openRemote('ssh', connectionId);

export async function openAgent(): Promise<number | null> {
  try {
    return await started('agent', async () => {
      const { disabled } = await api.openAgentTerminal();
      if (disabled) {
        const id: number = toast('info', 'Agent access is off', 'Switch it on and choose which connections an agent may use.', {
          actions: [{ label: 'Open settings', primary: true, run: () => { dismissToast(id); showSettings('agents'); } }],
        });
      }
      return !disabled;
    });
  } catch (e) {
    fail('Could not start the agent', e);
    return null;
  }
}

export async function copyCommandLine(connectionId: string): Promise<void> {
  try {
    await navigator.clipboard.writeText((await api.terminalCommandLine(connectionId)).line);
    toast('ok', 'Command copied', infoOf(connectionId)?.ssh ? 'Without the password, and without the SSH tunnel.' : 'Without the password.');
  } catch (e) {
    fail('Could not copy the command', e);
  }
}

// ---- typing into a terminal -----------------------------------------------------------------------------------------

/**
 * What may be pasted. Control characters are taken out: an escape sequence inside a statement or a server's error message could
 * end the paste early and have the rest typed as commands.
 */
const clean = (text: string): string => text.replace(/\r\n?/g, '\n').replace(/\t/g, '    ').replace(/[\x00-\x09\x0b-\x1f\x7f-\x9f]/g, '').trim();

/** Waits until the program has printed and then been quiet for a while; false if that does not come. */
function settled(key: number, quiet: number, timeout: number, ready: (r: Running) => boolean = () => true): Promise<boolean> {
  const until = Date.now() + timeout;
  return new Promise((resolve) => {
    const check = (): void => {
      const r = running.get(key);
      if (!r || panel.tabs.find((t) => t.key === key)?.exit !== null) resolve(false);
      else if (r.opened && r.printed > 0 && Date.now() - r.printed >= quiet && ready(r)) resolve(true);
      else if (Date.now() > until) resolve(false);
      else setTimeout(check, 200);
    };
    check();
  });
}

const alive = (kind: TerminalKind, connectionId = ''): TerminalTab | undefined => {
  const fits = (t: TerminalTab) => t.kind === kind && t.connectionId === connectionId && t.exit === null;
  return panel.tabs.find((t) => t.key === panel.active && fits(t)) ?? panel.tabs.find(fits);
};

/** What makes a client run what it was given: a statement cut out of a script has no terminator. */
function terminated(text: string, engine: string): string {
  if (engine === 'Redis' || text.startsWith('\\') || text.startsWith('.')) return text; // the clients' own commands
  const last = text.slice(text.lastIndexOf('\n') + 1);
  if (engine === 'SQLServer') return /^\s*GO\s*$/i.test(last) ? text : `${text}\nGO`;
  if (text.endsWith(';')) return text;
  return /--|#/.test(last) ? `${text}\n;` : `${text};`; // not inside a comment
}

const asksForPassword = (term: Terminal): boolean => /password[^\n]*:\s*$/i.test(screenText(term).trimEnd());

/** Runs a statement in the client of this connection, and never in another's: a client is opened when there is none. */
export async function sendToClient(connectionId: string, statement: string): Promise<void> {
  const cleaned = clean(statement);
  if (cleaned === '') return;
  const text = terminated(cleaned, infoOf(connectionId)?.type ?? '');
  let key = alive('db', connectionId)?.key ?? null;
  if (key === null) {
    key = await openClient(connectionId);
    if (key === null) return;
    if (!(await settled(key, 1200, 20000, (r) => !asksForPassword(r.term)))) {
      toast('info', 'Not sent', 'The client was not ready for the statement. Send it again once it shows its prompt.');
      return;
    }
  } else {
    select(key);
  }
  const r = running.get(key);
  if (!r) return;
  if (asksForPassword(r.term)) {
    toast('info', 'Not sent', 'The client is asking for a password.');
    return;
  }
  r.term.paste(text);
  r.session.write('\r');
}

function screenText(term: Terminal): string {
  const buffer = term.buffer.active;
  const lines: string[] = [];
  for (let i = buffer.baseY; i < buffer.baseY + term.rows; i++) lines.push(buffer.getLine(i)?.translateToString(true) ?? '');
  return lines.join('\n');
}

/** Types a question into the agent's prompt and leaves it there: the user reads it and presses Enter. */
export async function askAgent(question: string): Promise<void> {
  const text = clean(question) + '\n';
  let key = alive('agent')?.key ?? null;
  if (key === null) key = await openAgent();
  else select(key);
  if (key === null) return;
  // not before its prompt takes a paste as one: without that every line break would send what is there
  const ready = await settled(key, 1500, 120000, (r) => r.term.modes.bracketedPasteMode && !/trust this folder/i.test(screenText(r.term)));
  const r = running.get(key);
  if (ready && r) {
    r.term.paste(text);
    r.term.focus();
  } else if (r) {
    await navigator.clipboard.writeText(text).catch(() => {});
    toast('info', 'Question copied', 'The agent was not ready for it. Paste it with Ctrl+V.');
  }
}

// ---- the panel's right-click menu -----------------------------------------------------------------------------------

function copySelection(term: Terminal): void {
  navigator.clipboard.writeText(term.getSelection()).catch((e) => fail('Could not copy', e));
  term.clearSelection();
}

export const hasSelection = (): boolean => running.get(panel.active)?.term.hasSelection() ?? false;

export function copyActive(): void {
  const r = running.get(panel.active);
  if (r) copySelection(r.term);
}

export async function pasteActive(): Promise<void> {
  try {
    running.get(panel.active)?.term.paste(await api.readClipboardText());
  } catch (e) {
    fail('Could not paste', e);
  }
}

export const selectAllActive = (): void => running.get(panel.active)?.term.selectAll();
export const clearActive = (): void => running.get(panel.active)?.term.clear();

// ---- settings and start-up ------------------------------------------------------------------------------------------

async function info(request: Promise<{ programs: TerminalProgram[]; directory: string | null }>): Promise<void> {
  try {
    const answer = await request;
    panel.programs = answer.programs;
    panel.directory = answer.directory;
  } catch (e) {
    fail('Terminal settings', e);
  }
}

export const refreshTerminalInfo = (): Promise<void> => info(api.terminalInfo());
export const chooseProgram = (name: string): Promise<void> => info(api.chooseTerminalProgram(name));
export const resetProgram = (name: string): Promise<void> => info(api.resetTerminalProgram(name));
export const chooseDirectory = (): Promise<void> => info(api.chooseTerminalDirectory());
export const resetDirectory = (): Promise<void> => info(api.resetTerminalDirectory());

let initialised = false;

export async function initTerminals(): Promise<void> {
  const terminals = jolt();
  if (!terminals || initialised) return;
  initialised = true;
  panel.supported = true;
  terminals.onOpen(adopt);
  try {
    panel.shells = await terminals.shells();
  } catch (e) {
    console.warn('No terminals:', e);
    panel.supported = false;
    return;
  }
  await refreshTerminalInfo();
}

/** The running sessions whose end would lose something, for the question before the window closes. */
export async function busyTerminals(): Promise<string[]> {
  if (!panel.supported || !panel.tabs.some((t) => t.exit === null)) return [];
  try {
    return (await api.busyTerminals()).names;
  } catch (e) {
    console.warn('Could not ask for the running terminals:', e);
    return [];
  }
}
