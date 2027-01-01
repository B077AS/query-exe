import { reactive, watch } from 'vue';
import {
  api,
  events,
  type AgentAccess,
  type AgentStatus,
  type AgentStep,
  type BinaryValue,
  type ConnectionInfo,
  type EngineType,
  type GridPatch,
  type GridSnapshot,
  type QueryFinishedEvent,
  type QueryResultEvent,
  type RecentFile,
  type SavedTabs,
  type SchemaTree,
  type TreeContainer,
} from './api';
import { onCloseRequest, type CloseRequest } from './jolt';
import { busyTerminals } from './terminal';
import { loadRedis, type RedisTree } from './redis/keys';
import { flushDrafts, startAutosave } from './drafts';
import { answerConfirm, answerTransaction, askTransaction, confirm, confirmState, fail, prefs, toast, txAsk } from './ui';

// The application state: saved connections, the open connections ("sessions": their tree and current database), the query
// tabs (each belongs to one connection) and the dialogs. There is a single view: connections are the roots of the tree.

export type ResultItem =
  | { key: number; kind: 'grid'; sql: string; grid: GridSnapshot }
  | { key: number; kind: 'count'; sql: string; count: number; millis: number }
  | { key: number; kind: 'text'; sql: string; text: string; millis: number }
  | { key: number; kind: 'error'; sql: string; message: string; from: number; to: number };

export interface QueryTab {
  id: string;
  connectionId: string;
  title: string;
  text: string;
  savedText: string;
  path: string | null;
  running: boolean;
  items: ResultItem[];
  active: number;
  /** Set by a failed statement: where in the text it is, so the editor can mark it. */
  errorRange: { from: number; to: number } | null;
  lastMillis: number | null;
  lastOk: boolean | null;
  /** Set once the script finished, to show "n results". */
  ran: boolean;
  /** Commit mode: in manual mode changes wait in a transaction (pending = how many statements) until committed or rolled back. */
  tx: { manual: boolean; pending: number };
  /** An agent has opened, changed or run it. */
  agent: boolean;
  /** Text an agent put there that the user has not kept or undone yet. */
  agentEdit: { before: string; client: string } | null;
}

export interface Session {
  connectionId: string;
  info: ConnectionInfo;
  tree: SchemaTree | null;
  loadingTree: boolean;
  current: string | null;
  /** Set for a Redis connection, which has databases of keys instead of a tree of tables. */
  redis?: RedisTree;
}

export const app = reactive({
  /** What agents are allowed and did, as Java last said. */
  agents: null as AgentStatus | null,
  /** The AI agents connected now. */
  agentNames: [] as string[],
  /** What an agent is doing, or did a moment ago, for the status bar. */
  agentStep: null as (AgentStep & { running: boolean }) | null,
  ready: false,
  types: [] as EngineType[],
  connections: [] as ConnectionInfo[],
  folders: [] as string[],
  collapsedFolders: [] as string[],
  /** Accent key chosen for a folder (see accents.ts), by folder name. */
  folderColors: {} as Record<string, string>,
  /** The arrangement made by dragging: connection ids and folder names in order. Empty = alphabetical. */
  order: [] as string[],
  folderOrder: [] as string[],
  recent: [] as RecentFile[],
  sessions: {} as Record<string, Session>,
  tabs: [] as QueryTab[],
  activeTab: null as string | null,
  /** The connection the tree has selected (or that was used last): where "New query" goes. */
  selected: null as string | null,
  /** In the one-connection-at-a-time tree: the connection that fills the tree (null shows the list of connections). */
  focused: null as string | null,
  connecting: {} as Record<string, boolean>,
});

export const dialogs = reactive({
  connection: null as null | { id?: string; type?: string; folder?: string },
  password: null as null | { info: ConnectionInfo; error: string },
  settings: false,
  /** Which page of the settings window is showing. */
  settingsSection: 'appearance' as 'appearance' | 'editor' | 'connections' | 'terminal' | 'agents' | 'shortcuts' | 'updates' | 'about',
  tableEditor: null as null | { connectionId: string; container: string; table?: string },
  tableInfo: null as null | { connectionId: string; container: string; table: string },
  columnInfo: null as null | { connectionId: string; container: string; table: string; column: string },
  /** Filling a table with generated rows; `running` while they are being written. */
  generate: null as null | { connectionId: string; container: string; table: string; running?: boolean },
  script: null as null | { title: string; sql: string },
  /** A grid cell opened in the value viewer, with its full text (null = SQL NULL). */
  value: null as null | { grid: GridSnapshot; rowId: number; column: number; title: string; typeName: string; text: string | null; editable: boolean; binary?: BinaryValue },
  diagram: null as null | { connectionId: string; container: string },
  monitor: null as null | { connectionId: string },
  /** The execution plan of a statement: which tab asked, and what it asked about. */
  explain: null as null | { tabId: string; connectionId: string; title: string; request: RunRequest },
  newContainer: null as null | { connectionId: string; kind: string },
  activeConnections: false,
  /** What AI agents can do with each connection. */
  agentAccess: false,
  /** Script files dropped on the window while no connection was selected: asks which one they open on. */
  dropFiles: null as null | { files: { path: string; name: string }[] },
});

// Tab ids must not repeat after a reload: late events of the earlier page's tabs would land in the new ones.
const pageId = Math.random().toString(36).slice(2, 8);
let tabCounter = 1;
let resultKey = 1;
const queryCounters: Record<string, number> = {};
/** The blank tab that connecting made by itself: a file opened right after takes its place. */
let autoTab: string | null = null;

export const infoOf = (connectionId: string): ConnectionInfo | undefined => app.connections.find((c) => c.id === connectionId);

export const isRedis = (connectionId: string | undefined): boolean => !!connectionId && infoOf(connectionId)?.type === 'Redis';

export function activeTab(): QueryTab | null {
  return app.tabs.find((t) => t.id === app.activeTab) ?? null;
}

/** The session of the connection the user is working with: the active tab's, else the selected one, else the first open. */
export function currentSession(): Session | null {
  const tab = activeTab();
  const id = tab?.connectionId ?? app.selected ?? Object.keys(app.sessions)[0];
  return id ? app.sessions[id] ?? null : null;
}

// ---- connections --------------------------------------------------------------------------------------------------

export async function loadConnections(): Promise<void> {
  try {
    const [types, connections, folders, recent] = await Promise.all([api.types(), api.connections(), api.folders(), api.recentFiles()]);
    app.types = types;
    app.connections = connections;
    app.folders = folders.folders;
    app.collapsedFolders = folders.collapsed;
    app.folderColors = folders.colors ?? {};
    app.order = folders.order ?? [];
    app.folderOrder = folders.folderOrder ?? [];
    app.recent = recent;
    for (const info of connections) {
      if (app.sessions[info.id]) app.sessions[info.id].info = { ...info, connected: true };
    }
  } catch (e) {
    fail('Could not load connections', e);
  }
}

export async function reloadConnections(): Promise<void> {
  try {
    app.connections = await api.connections();
    app.recent = await api.recentFiles();
    for (const info of app.connections) {
      if (app.sessions[info.id]) app.sessions[info.id].info = { ...info, connected: true };
    }
  } catch (e) {
    fail('Could not load connections', e);
  }
}

export async function connect(info: ConnectionInfo, password?: string, remember?: boolean): Promise<boolean> {
  if (app.connecting[info.id]) return false;
  app.connecting[info.id] = true;
  try {
    const result = await api.connect(info.id, password, remember);
    if (result.needsPassword) {
      dialogs.password = { info, error: '' };
      return false;
    }
    dialogs.password = null;
    if (result.warning) toast('error', 'Password not remembered', result.warning);
    await openSession(info); // in the one-connection mode this waits for the tree, so the row says "connecting…" meanwhile
    return true;
  } catch (e) {
    const message = e instanceof Error ? e.message : String(e);
    // a wrong password keeps the prompt open so it can be typed again; the reason comes as a toast
    if (password !== undefined) dialogs.password = { info, error: '' };
    toast('error', 'Connection failed', message);
    return false;
  } finally {
    delete app.connecting[info.id];
  }
}

function openSession(info: ConnectionInfo, showTab = true): Promise<void> | void {
  let session = app.sessions[info.id];
  if (!session) {
    session = { connectionId: info.id, info, tree: null, loadingTree: false, current: null };
    app.sessions[info.id] = session;
    session = app.sessions[info.id]; // the reactive proxy: changes to the raw object would not update the page
  }
  session.info = { ...info, connected: true };
  app.selected = info.id;
  const loading = loadTree(session);
  if (prefs.treeMode !== 'focus' || !showTab) {
    // all-connections mode, or a page that comes back to connections already open: the tree fills in place
    if (prefs.treeMode === 'focus') app.focused = info.id;
    if (showTab) showTabFor(info.id);
    return;
  }
  // one-connection mode, a fresh connect: the list stays (the row says "connecting…") until the structure is there, then the
  // view, the tab and the focus arrive together instead of a lone row and an empty editor first
  return loading.then(() => {
    if (app.sessions[info.id] !== session) return; // disconnected while it loaded
    app.focused = info.id;
    showTabFor(info.id);
  });
}

/**
 * The first open connection gets a tab in front to write in: the one in front already, else one it has from before, else a
 * new one. While another open connection has tabs, they stay as they are.
 */
function showTabFor(connectionId: string): void {
  if (activeTab()?.connectionId === connectionId) return;
  if (app.tabs.some((t) => t.connectionId !== connectionId && app.sessions[t.connectionId])) return;
  const own = app.tabs.find((t) => t.connectionId === connectionId);
  if (own) app.activeTab = own.id;
  else autoTab = newTab(connectionId).id;
}

/** The latest load started per connection: an older one that finishes late must not overwrite a newer result. */
const loadSeq: Record<string, number> = {};

export async function loadTree(session: Session): Promise<void> {
  if (session.info.type === 'Redis') return loadRedis(session);
  const seq = (loadSeq[session.connectionId] = (loadSeq[session.connectionId] ?? 0) + 1);
  session.loadingTree = true;
  try {
    const tree = await api.loadSchema(session.connectionId);
    if (seq !== loadSeq[session.connectionId] || app.sessions[session.connectionId] !== session) return;
    session.tree = tree;
    session.current = tree.current;
  } catch (e) {
    if (seq === loadSeq[session.connectionId]) fail('Could not read the database structure', e);
  } finally {
    if (seq === loadSeq[session.connectionId]) session.loadingTree = false;
  }
}

export async function refreshContainer(session: Session, name: string): Promise<void> {
  // a container inside a database (the server-wide tree) can't be reloaded on its own: the backend only reads
  // the database the connection is in, and schema names repeat from database to database
  if (session.tree?.containers.some((c) => c.name === name && c.parent)) return loadTree(session);
  try {
    const fresh = await api.reloadContainer(session.connectionId, name);
    replaceContainer(session, fresh);
  } catch (e) {
    fail('Could not refresh', e);
  }
}

function replaceContainer(session: Session, fresh: TreeContainer): void {
  if (!session.tree) return;
  const index = session.tree.containers.findIndex((c) => c.name === fresh.name && !c.parent);
  if (index >= 0) session.tree.containers[index] = fresh;
  else session.tree.containers.push(fresh);
}

/** After a crash or a reload Java still holds the open connections: shows them again. */
export function restoreSessions(): void {
  const open = app.connections.filter((c) => c.connected);
  open.forEach((info) => openSession(info, false));
  if (app.tabs.length === 0 && open.length > 0) newTab(open[0].id);
  app.selected = activeTab()?.connectionId ?? app.selected;
  toast('info', 'The window was reloaded',
    `${open.length > 0 ? 'Open connections were kept. ' : ''}Unapplied result changes are gone and open transactions were rolled back.`);
}

export async function disconnect(id: string): Promise<void> {
  const tabs = app.tabs.filter((t) => t.connectionId === id);
  if (!(await settleTransactions(tabs, 'Disconnect?', 'disconnect'))) return;
  try {
    await api.disconnect(id);
  } catch (e) {
    fail('Could not disconnect', e);
  }
  // the sessions are gone, and with them the open transactions and the commit mode of the tabs
  tabs.forEach((t) => (t.tx = { manual: false, pending: 0 }));
  delete app.sessions[id];
  if (app.selected === id) app.selected = Object.keys(app.sessions)[0] ?? null;
  if (app.focused === id) app.focused = null;
  void reloadConnections();
}

export async function selectContainer(session: Session, name: string): Promise<void> {
  try {
    await api.useContainer(session.connectionId, name);
    session.current = name;
  } catch (e) {
    fail('Could not switch to ' + name, e);
  }
}

// ---- tabs ---------------------------------------------------------------------------------------------------------

function blankTab(connectionId: string, title: string, text: string, savedText: string, path: string | null): QueryTab {
  return {
    id: `t${pageId}-${tabCounter++}`,
    connectionId,
    title,
    text,
    savedText,
    path,
    running: false,
    items: [],
    active: 0,
    errorRange: null,
    lastMillis: null,
    lastOk: null,
    ran: false,
    tx: { manual: false, pending: 0 },
    agent: false,
    agentEdit: null,
  };
}

export function newTab(connectionId: string, text = '', title?: string, path: string | null = null): QueryTab {
  queryCounters[connectionId] = (queryCounters[connectionId] ?? 0) + 1;
  const tab = blankTab(connectionId, title ?? `Query ${queryCounters[connectionId]}`, text, path ? text : '', path);
  app.tabs.push(tab);
  app.activeTab = tab.id;
  app.selected = connectionId;
  if (prefs.treeMode === 'focus' && app.focused && app.focused !== connectionId && app.sessions[connectionId]) app.focused = connectionId;
  return app.tabs[app.tabs.length - 1]; // the reactive proxy, so later changes (running, results) update the page
}

/** A new query tab on the connection the user is working with; says what to do when there is none. */
export function newQuery(): QueryTab | null {
  const session = currentSession();
  if (!session) {
    toast('info', 'No connection open', 'Double-click a connection on the left to connect to it first.');
    return null;
  }
  return newTab(session.connectionId);
}

export function isDirty(tab: QueryTab): boolean {
  return tab.text !== tab.savedText && (tab.path !== null || tab.text.trim() !== '');
}

export function closeTab(id: string): void {
  const index = app.tabs.findIndex((t) => t.id === id);
  if (index < 0) return;
  app.tabs.splice(index, 1);
  void api.closeTab(id).catch(() => undefined);
  if (app.activeTab === id) {
    app.activeTab = app.tabs[Math.min(index, app.tabs.length - 1)]?.id ?? null;
  }
}

function findTab(id: string): QueryTab | null {
  return app.tabs.find((t) => t.id === id) ?? null;
}

export interface RunRequest {
  mode: 'all' | 'selection' | 'statement';
  text: string;
  caret?: number;
  offset?: number;
}

export async function runTab(tab: QueryTab, request: RunRequest): Promise<void> {
  if (tab.running) return;
  // never run text that changed under the user's hands before they have looked at it
  if (tab.agentEdit) {
    toast('info', 'Keep or undo first', `${tab.agentEdit.client} changed this query. Look at it before you run it.`);
    return;
  }
  if (!app.sessions[tab.connectionId]) {
    toast('info', 'Not connected', `Connect to ${infoOf(tab.connectionId)?.name ?? 'this connection'} first (double-click it on the left).`);
    return;
  }
  if (request.text.trim() === '') {
    toast('info', 'Nothing to run', 'Write a statement first.');
    return;
  }
  tab.running = true;
  tab.items = [];
  tab.active = 0;
  tab.errorRange = null;
  tab.ran = false;
  tab.lastOk = null;
  try {
    await api.run({ tabId: tab.id, connectionId: tab.connectionId, ...request });
  } catch (e) {
    tab.running = false;
    fail('Could not run the query', e);
  }
}

export async function cancelTab(tab: QueryTab): Promise<void> {
  try {
    await api.cancel(tab.id);
  } catch (e) {
    fail('Could not cancel', e);
  }
}

function onResult(event: QueryResultEvent): void {
  const tab = findTab(event.tabId);
  if (!tab) return;
  if (event.kind === 'grid') {
    tab.items.push({ key: resultKey++, kind: 'grid', sql: event.sql, grid: event.grid });
  } else if (event.kind === 'count') {
    tab.items.push({ key: resultKey++, kind: 'count', sql: event.sql, count: event.count, millis: event.millis });
  } else if (event.kind === 'text') {
    tab.items.push({ key: resultKey++, kind: 'text', sql: event.sql, text: event.text, millis: event.millis });
  } else {
    tab.items.push({ key: resultKey++, kind: 'error', sql: event.sql, message: event.message, from: event.from, to: event.to });
    tab.errorRange = { from: event.from, to: event.to };
  }
  // show the most useful result: the last grid, or the error
  const lastGrid = tab.items.map((i) => i.kind).lastIndexOf('grid');
  tab.active = event.kind === 'error' ? tab.items.length - 1 : lastGrid >= 0 ? lastGrid : tab.items.length - 1;
}

function onFinished(event: QueryFinishedEvent): void {
  const tab = findTab(event.tabId);
  if (!tab) return;
  const session = app.sessions[tab.connectionId];
  tab.running = false;
  tab.ran = true;
  tab.lastOk = event.ok;
  tab.lastMillis = event.millis;
  tab.tx = { manual: event.manual, pending: event.pending };
  if (event.implicitCommit) toast('info', 'Committed by the database', 'CREATE, ALTER and DROP end the open transaction on this engine.');
  if (event.lostTransaction) toast('error', 'Connection was lost', 'The open transaction was rolled back by the database. Run the statements again.');
  if (!session) return;
  if (event.schema) session.current = event.schema;
  if (session.redis) {
    if (event.structureChanged) void loadRedis(session);
    return;
  }
  if (event.databasesChanged) {
    void loadTree(session);
  } else if (event.structureChanged) {
    const target = session.current;
    if (target) void refreshContainer(session, target);
    else void loadTree(session);
  }
}

// ---- remembered tabs ----------------------------------------------------------------------------------------------

function savedTabs(): SavedTabs {
  return {
    // a change of an agent that was not kept is not remembered
    tabs: app.tabs.map((t) => {
      const text = t.agentEdit?.before ?? t.text;
      return { connectionId: t.connectionId, title: t.title, text, savedText: t.savedText === text ? null : t.savedText, path: t.path };
    }),
    active: app.tabs.findIndex((t) => t.id === app.activeTab),
  };
}

/**
 * Brings back the tabs of last time (their connections stay closed until the user opens them) and starts autosaving. When
 * they cannot be read, nothing is saved either, so what is on disk is not overwritten. Call after loadConnections.
 */
export async function restoreTabs(): Promise<void> {
  let saved: SavedTabs;
  try {
    saved = await api.loadTabs();
  } catch (e) {
    fail('Could not restore the tabs', e);
    return;
  }
  saved.tabs.forEach((s, index) => {
    // an empty tab of a connection that was deleted since has nothing to keep
    if (!infoOf(s.connectionId) && s.text.trim() === '' && !s.path) return;
    const tab = blankTab(s.connectionId, s.title, s.text, s.savedText ?? s.text, s.path ?? null);
    app.tabs.push(tab);
    if (index === saved.active) app.activeTab = tab.id;
    const number = /^Query (\d+)$/.exec(s.title);
    if (number) queryCounters[s.connectionId] = Math.max(queryCounters[s.connectionId] ?? 0, Number(number[1]));
  });
  app.activeTab ??= app.tabs[0]?.id ?? null;
  app.selected = activeTab()?.connectionId ?? null;
  startAutosave(savedTabs);
}

// ---- transactions -------------------------------------------------------------------------------------------------

const plural = (n: number): string => `${n} statement${n === 1 ? '' : 's'}`;
const uncommitted = (n: number): string => `${plural(n)} that ${n === 1 ? 'is' : 'are'} not committed`;

function applyTx(tabId: string, state: { manual: boolean; pending: number }): void {
  const tab = findTab(tabId);
  if (tab) tab.tx = { manual: state.manual, pending: state.pending };
}

/** Switches a tab between auto-commit and manual commit; leaving manual mode asks what to do with what is waiting. */
export async function setTxMode(tab: QueryTab, manual: boolean): Promise<void> {
  if (tab.running || tab.tx.manual === manual) return;
  let pending: 'commit' | 'rollback' | undefined;
  if (!manual && tab.tx.pending > 0) {
    const answer = await askTransaction('Leave manual commit?', `"${tab.title}" has ${uncommitted(tab.tx.pending)}.`, 'switch');
    if (!answer) return;
    pending = answer;
  }
  try {
    applyTx(tab.id, await api.setTransactionMode({ tabId: tab.id, connectionId: tab.connectionId, manual, pending }));
  } catch (e) {
    fail('Could not change the commit mode', e);
  }
}

export async function finishTx(tab: QueryTab, commit: boolean): Promise<void> {
  if (tab.running) return;
  try {
    const call = commit ? api.commit : api.rollback;
    applyTx(tab.id, await call(tab.id, tab.connectionId));
    toast('ok', commit ? 'Committed' : 'Rolled back');
  } catch (e) {
    fail(commit ? 'Could not commit' : 'Could not roll back', e);
  }
}

/** Before tabs or their connection go away: asks what to do with the changes waiting in them. False = the user backed out. */
export async function settleTransactions(tabs: QueryTab[], title: string, verb: string): Promise<boolean> {
  const open = tabs.filter((t) => t.tx.manual && t.tx.pending > 0);
  if (open.length === 0) return true;
  const what = open.length === 1
    ? `"${open[0].title}" has ${uncommitted(open[0].tx.pending)}.`
    : `${open.length} tabs have changes that are not committed:\n${open.map((t) => `  ${t.title}: ${plural(t.tx.pending)}`).join('\n')}`;
  const answer = await askTransaction(title, what, verb);
  if (!answer) return false;
  for (const tab of open) {
    try {
      await (answer === 'commit' ? api.commit : api.rollback)(tab.id, tab.connectionId);
    } catch (e) {
      fail(answer === 'commit' ? 'Could not commit' : 'Could not roll back', e);
      return false;
    }
  }
  return true;
}

// ---- closing the window -------------------------------------------------------------------------------------------

const unapplied = (tab: QueryTab): number =>
  tab.items.reduce((n, i) => (i.kind === 'grid' ? n + i.grid.pending.updates + i.grid.pending.inserts + i.grid.pending.deletes : n), 0);

/** Asks about everything closing the window would lose; false = the user backed out. */
async function mayQuit(request: CloseRequest): Promise<boolean> {
  // a question that was already open gives way to this one
  if (confirmState.open) answerConfirm(false);
  if (txAsk.open) answerTransaction(null);
  // unsaved SQL comes back at the next start, so it is only at stake when the autosave did not work
  const kept = await flushDrafts();
  const lines: string[] = [];
  for (const tab of app.tabs) {
    const reasons: string[] = [];
    if (!kept && isDirty(tab)) reasons.push('not saved');
    if (unapplied(tab) > 0) reasons.push('result changes not applied');
    if (tab.running) reasons.push('still running, will be stopped');
    if (reasons.length > 0) lines.push(`  ${tab.title}: ${reasons.join(', ')}`);
  }
  if (dialogs.generate?.running) lines.push(`  Adding rows to ${dialogs.generate.table}: still running, will be stopped`);
  const terminals = await busyTerminals();
  if (terminals.length > 0) lines.push(`  Terminals still running, will be ended: ${terminals.join(', ')}`);
  const shown = 8;
  if (lines.length > shown) lines.splice(shown, lines.length - shown, `  and ${lines.length - shown} more`);
  // closing a minimized window from the taskbar must not leave the question where nobody sees it
  if (lines.length > 0 || app.tabs.some((t) => t.tx.manual && t.tx.pending > 0)) request.bringToFront();
  if (lines.length > 0 && !(await confirm('Quit QueryExe?', `Quitting loses this work:\n${lines.join('\n')}`, 'Quit', true))) return false;
  return settleTransactions(app.tabs, 'Quit QueryExe?', 'quit');
}

/** The questions the window asks before it closes, for a restart that closes it too (an update). True = go ahead. */
export function mayQuitNow(): Promise<boolean> {
  return mayQuit({ bringToFront() {} });
}

/** From here on Java asks the page before the window closes. Called once the tabs are on screen: before that nothing can be lost. */
export function askBeforeClosing(): void {
  onCloseRequest(mayQuit);
}

// ---- grids --------------------------------------------------------------------------------------------------------

export function applyPatch(grid: GridSnapshot, patch: GridPatch): void {
  for (const row of patch.rows) {
    const index = grid.rows.findIndex((r) => r.id === row.id);
    if (index >= 0) grid.rows[index] = row;
    else grid.rows.push(row);
  }
  if (patch.removed.length > 0) {
    const gone = new Set(patch.removed);
    grid.rows = grid.rows.filter((r) => !gone.has(r.id));
  }
  grid.pending = patch.pending;
  if (grid.agent) grid.agent.mixed = true;
}

export function replaceGrid(grid: GridSnapshot, fresh: GridSnapshot): void {
  grid.rows = fresh.rows;
  grid.pending = fresh.pending;
  grid.truncated = fresh.truncated;
  grid.redisKey = fresh.redisKey;
  delete grid.agent; // applied or reverted
}

/** The result of a tab an agent ran, in place of what the tab showed. */
export function setAgentResult(tab: QueryTab, sql: string, grid: GridSnapshot): void {
  tab.items = [{ key: resultKey++, kind: 'grid', sql, grid }];
  tab.active = 0;
  tab.ran = true;
  tab.lastOk = true;
  tab.lastMillis = grid.millis;
  tab.errorRange = null;
}

// ---- opening things -----------------------------------------------------------------------------------------------

/** Opens a table in a new tab as a SELECT and runs it. */
export async function openTable(session: Session, container: string, table: string, run = true): Promise<void> {
  try {
    const { sql } = await api.script(session.connectionId, container, table, 'select');
    if (container && container !== session.current) await selectContainer(session, container);
    const tab = newTab(session.connectionId, sql, table);
    tab.savedText = sql; // generated, not something the user wrote: closing it should not ask
    if (run) await runTab(tab, { mode: 'all', text: sql });
  } catch (e) {
    fail('Could not open the table', e);
  }
}

/** Opens an empty query tab for a database/schema, switching to it first. */
export async function openQuery(session: Session, container: string): Promise<void> {
  if (container && container !== session.current) await selectContainer(session, container);
  newTab(session.connectionId);
}

export async function openScript(session: Session, container: string, table: string, kind: 'select' | 'create' | 'insert'): Promise<void> {
  try {
    const { sql } = await api.script(session.connectionId, container, table, kind);
    newTab(session.connectionId, sql, `${table} (${kind})`).savedText = sql;
  } catch (e) {
    fail('Could not generate the script', e);
  }
}

export async function openRecent(file: RecentFile): Promise<void> {
  let connectionId = file.connectionId && infoOf(file.connectionId) ? file.connectionId : null;
  if (connectionId && !app.sessions[connectionId]) {
    const info = infoOf(connectionId)!;
    if (!(await connect(info))) return;
  }
  connectionId = connectionId ?? currentSession()?.connectionId ?? null;
  if (!connectionId) {
    toast('info', 'Pick a connection first', 'Connect to a database to open this file.');
    return;
  }
  try {
    const opened = await api.openPath(file.path, connectionId);
    if (opened.path) addFileTab(connectionId, opened.path, opened.name ?? file.name, opened.text ?? '');
  } catch (e) {
    fail('Could not open the file', e);
    void api.removeRecent(file.path).then(reloadConnections);
  }
}

/** Lets the user pick a .sql file and opens it in a new tab on this connection (connecting first when it is not open). */
export async function openFileOnConnection(connectionId: string): Promise<void> {
  if (!app.sessions[connectionId]) {
    const info = infoOf(connectionId);
    if (!info || !(await connect(info))) return;
  }
  try {
    const opened = await api.openFile(connectionId);
    if (!opened.cancelled && opened.path) addFileTab(connectionId, opened.path, opened.name ?? 'Script', opened.text ?? '');
  } catch (e) {
    fail('Could not open the file', e);
  }
}

export function addFileTab(connectionId: string, path: string, name: string, text: string, replaceBlank = true): void {
  // an untouched blank tab is replaced by the file rather than left next to it
  const untouched = app.tabs.find((t) => t.id === autoTab) ?? (app.tabs.length === 1 ? app.tabs[0] : null);
  const blank = replaceBlank && untouched && untouched.text.trim() === '' && !untouched.path ? untouched : null;
  newTab(connectionId, text, name, path);
  if (blank) closeTab(blank.id);
}

let started = false;

export function initStore(): void {
  if (started) return;
  started = true;
  events.onResult(onResult);
  events.onFinished(onFinished);
  events.onTransaction((state) => applyTx(state.tabId, state));
  events.onFilesDropped(onFilesDropped);
  events.onConnectionsChanged(() => void adoptConnections());
  // a moving bar on the taskbar icon while any query runs
  watch(() => app.tabs.some((t) => t.running) || !!dialogs.generate?.running,(busy) => void api.setBusy(busy).catch(() => {}));
}

// ---- AI agents ----------------------------------------------------------------------------------------------------

/** Shows the connections an agent's call opened, without moving the user away from what they are doing. */
export async function adoptConnections(): Promise<void> {
  if (!app.ready) return;
  await reloadConnections();
  const { selected, focused } = app;
  for (const info of app.connections) {
    if (info.connected && !app.sessions[info.id]) void openSession(info, false);
  }
  app.selected = selected;
  app.focused = focused;
}

/** How long the status bar still says what an agent did: most calls are over before they could be read. */
const AGENT_STEP_SHOWN_MS = 10_000;
let agentStepTimer: number | undefined;

export function showAgentProgress(now: { running?: AgentStep; finished?: AgentStep }): void {
  window.clearTimeout(agentStepTimer);
  if (now.running) {
    app.agentStep = { ...now.running, running: true };
  } else if (now.finished) {
    app.agentStep = { ...now.finished, running: false };
    agentStepTimer = window.setTimeout(() => (app.agentStep = null), AGENT_STEP_SHOWN_MS);
  }
}

let agentsAsked = 0;
let agentsShown = 0;

/** Keeps what Java says about agents for the sidebar, the settings page and the access dialog. */
export async function loadAgents(request: () => Promise<AgentStatus> = api.agentStatus): Promise<void> {
  const asked = ++agentsAsked;
  const status = await request();
  // an older answer that comes late must not undo a newer one
  if (asked < agentsShown) return;
  agentsShown = asked;
  app.agents = status;
  app.agentNames = status.clients.map((c) => c.name);
}

export const setAgentAccess = (connectionId: string, access: AgentAccess): Promise<void> =>
  loadAgents(() => api.agentSetAccess(connectionId, access)).catch((e) => fail('Could not change what agents can do', e));

export async function countAgents(): Promise<void> {
  try {
    await loadAgents();
  } catch {
    app.agentNames = [];
  }
}

/** Files dropped on the window: each .sql file opens as a tab on the current connection. */
async function onFilesDropped(event: { files: { path: string; name: string }[] }): Promise<void> {
  const scripts = event.files.filter((f) => /\.sql$/i.test(f.name));
  if (scripts.length === 0) {
    toast('info', 'Only .sql files can be opened', 'Drop a SQL script on the window.');
    return;
  }
  const connectionId = currentSession()?.connectionId ?? null;
  if (!connectionId) {
    // nothing selected: let the user choose which connection the scripts open on
    if (app.connections.length === 0) toast('info', 'No connections yet', 'Create a connection first, then drop the file again.');
    else dialogs.dropFiles = { files: scripts };
    return;
  }
  await openDroppedFiles(scripts, connectionId);
}

/** Opens each script as a tab on a connection (which must already be open). */
export async function openDroppedFiles(scripts: { path: string; name: string }[], connectionId: string): Promise<void> {
  for (const file of scripts) {
    try {
      const opened = await api.openPath(file.path, connectionId);
      if (opened.path) addFileTab(connectionId, opened.path, opened.name ?? file.name, opened.text ?? '', false);
    } catch (e) {
      fail('Could not open ' + file.name, e);
    }
  }
}
