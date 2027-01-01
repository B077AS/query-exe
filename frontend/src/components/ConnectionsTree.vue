<script setup lang="ts">
import {
  mdiChevronDown, mdiChevronRight, mdiScriptTextOutline, mdiCollapseAllOutline, mdiContentCopy, mdiDatabase, mdiDatabaseOutline, mdiDatabasePlusOutline,
  mdiDeleteOutline, mdiFlashOutline, mdiFolderOutline, mdiFolderPlusOutline, mdiFormatListNumbered, mdiInformationOutline, mdiKeyVariant, mdiLanConnect,
  mdiLanDisconnect, mdiLinkVariant, mdiMagnify, mdiPencilOutline, mdiPin, mdiPinOutline, mdiPlay, mdiPlus, mdiRefresh, mdiSortAscending, mdiTable, mdiTableSearch, mdiFilePlusOutline,
  mdiTableColumn, mdiSortAlphabeticalAscending, mdiPound, mdiFormatText, mdiCircleMultipleOutline, mdiSortNumericDescending, mdiTimelineClockOutline, mdiCodeBraces, mdiTimerOutline, mdiViewAgendaOutline, mdiPaletteOutline, mdiTableMultiple, mdiTablePlus, mdiEyeOutline, mdiClose, mdiArrowLeft, mdiServerNetwork, mdiFolderOpenOutline, mdiGraphOutline, mdiMonitorDashboard, mdiDiceMultipleOutline, mdiFilterVariant, mdiConsole, mdiSsh,
} from '@mdi/js';
import {
  ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuSeparator, ContextMenuSub, ContextMenuSubContent, ContextMenuSubTrigger,
  ContextMenuTrigger, DropdownMenuContent, DropdownMenuItem, DropdownMenuPortal, DropdownMenuRoot, DropdownMenuSeparator, DropdownMenuTrigger,
} from 'reka-ui';
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch, watchEffect } from 'vue';
import { api, type ConnectionInfo, type RedisKey } from '../api';
import { dbName, deleteKey, expireKey, keyFilters, loadKeys, openKey, renameKey, searchKeys, ttlText } from '../redis/keys';
import {
  compareConnections, dropConnection, dropFolder, duplicateConnection, folderNames, hasCustomOrder, moveConnection, moveToNewFolder, newFolder, removeConnection,
  removeFolder, renameFolder, resetOrder, setFolderColor, toggleFolder, togglePin, type DropPos,
} from '../actions';
import { ACCENTS } from '../accents';
import { scheme } from '../theme';
import {
  app, connect, currentSession, dialogs, disconnect, loadTree, newTab, openFileOnConnection, openQuery, openScript, openTable, refreshContainer, selectContainer, type Session,
} from '../store';
import { confirm, engineBadge, fail, prefs, toast } from '../ui';
import { clientOf, copyCommandLine, openClient, openSsh, panel } from '../terminal';
import Icon from './Icon.vue';
import TreeFilterDialog from './TreeFilterDialog.vue';
import AgentAccessMenu from './AgentAccessMenu.vue';

type Kind = 'rdb' | 'rfolder' | 'rkey' | 'rmore' | 'rnote' | 'folder' | 'connection' | 'database' | 'container' | 'tables' | 'table' | 'view' | 'column' | 'group' | 'object' | 'partition';
interface Node {
  id: string;
  kind: Kind;
  label: string;
  depth: number;
  connectionId?: string;
  container?: string;
  table?: string;
  meta?: string;
  badge?: string;
  icon: string;
  pk?: boolean;
  hasChildren: boolean;
  bold?: boolean;
  dim?: boolean;
  open?: boolean;
  color?: string;
  /** Redis rows: the database they belong to, and the key itself. */
  database?: number;
  key?: RedisKey;
}

/** The colour a folder was given, in the shade that suits the current theme (undefined = the default grey). */
const tint = (key: string | undefined): string | undefined => {
  const accent = ACCENTS.find((a) => a.key === key);
  return accent ? (scheme.value === 'dark' ? accent.dark : accent.light) : undefined;
};

/** What the box holds, and the terms of the dialog beside it: the tree shows what matches any of them. */
const filter = ref('');
const terms = ref<string[]>([]);
const termsOpen = ref(false);
/** The terms in use. They follow the typing a moment after it stops, so a long list is not rebuilt on every key. */
const applied = ref<string[]>([]);
let filterTimer: ReturnType<typeof setTimeout> | undefined;
function applyFilter(): void {
  clearTimeout(filterTimer);
  applied.value = [filter.value, ...terms.value].map((s) => s.trim()).filter((s) => s !== '');
}
watch([filter, terms], () => {
  clearTimeout(filterTimer);
  if ([filter.value, ...terms.value].every((s) => s.trim() === '')) applyFilter();
  else filterTimer = setTimeout(applyFilter, 150);
});
onBeforeUnmount(() => clearTimeout(filterTimer));
/** Whether a lower-cased text contains any of the terms. */
const hit = (s: string, q: string[]): boolean => q.some((t) => s.includes(t));

/** Lower-cased names, worked out once per table instead of once per keystroke (a refresh brings new objects, so nothing goes stale). */
const lowerName = new WeakMap<object, string>();
const lowerColumns = new WeakMap<object, string>();
const nameOf = (t: { name: string }): string => {
  let s = lowerName.get(t);
  if (s === undefined) lowerName.set(t, (s = t.name.toLowerCase()));
  return s;
};
/** All of a table's column names in one string (the filter is trimmed, so it can't match across the line breaks). */
const columnsOf = (t: { columns: { name: string }[] }): string => {
  let s = lowerColumns.get(t);
  if (s === undefined) lowerColumns.set(t, (s = t.columns.map((c) => c.name.toLowerCase()).join('\n')));
  return s;
};

const expanded = reactive(new Set<string>());
const selected = ref<string | null>(null);
const seeded = new Set<string>();
/** What makes a container's row ids unique: schema names repeat from one database to the next ("public" in each). */
const scope = (c: { name: string; parent?: string | null }): string => (c.parent ? `${c.parent}/${c.name}` : c.name);

// the first time a connection's structure arrives, its few top level containers are opened
watchEffect(() => {
  for (const session of Object.values(app.sessions)) {
    const tree = session.tree;
    if (!tree || seeded.has(session.connectionId)) continue;
    seeded.add(session.connectionId);
    const id = session.connectionId;
    expanded.add('cn:' + id);
    tree.containers.forEach((c) => c.parent && expanded.add(`d:${id}:${c.parent}`));
    for (const c of tree.containers) {
      if (tree.containers.length <= 3 || c.name === tree.current) {
        expanded.add(`c:${id}:${scope(c)}`);
        expanded.add(`t:${id}:${scope(c)}`);
      }
    }
  }
  for (const id of [...seeded]) if (!app.sessions[id]) seeded.delete(id);
});

// a Redis connection opens on its current database, and an open database whose keys were never read reads them
const seededRedis = new Set<string>();
watchEffect(() => {
  for (const session of Object.values(app.sessions)) {
    if (!session.redis) continue;
    const id = session.connectionId;
    if (!seededRedis.has(id)) {
      seededRedis.add(id);
      expanded.add('cn:' + id);
      if (session.current) expanded.add(`r:${id}:${session.current.slice(2)}`);
    }
    for (const db of session.redis.databases) {
      if (expanded.has(`r:${id}:${db.index}`) && !session.redis.loaded[db.index]) void loadKeys(session, db.index);
    }
  }
  for (const id of [...seededRedis]) if (!app.sessions[id]) seededRedis.delete(id);
});

const redisIcon: Record<string, string> = {
  string: mdiFormatText, hash: mdiPound, list: mdiFormatListNumbered, set: mdiCircleMultipleOutline, zset: mdiSortNumericDescending, stream: mdiTimelineClockOutline, 'ReJSON-RL': mdiCodeBraces,
};
/** Databases without keys are left out of the tree until asked for. */
const showEmpty = reactive(new Set<string>());

/** Keys grouped by the parts of their names: "cart:1042" is the key 1042 in the folder cart. */
interface Branch {
  folders: Map<string, Branch>;
  keys: { label: string; key: RedisKey }[];
  count: number;
}
function branches(keys: RedisKey[]): Branch {
  const make = (): Branch => ({ folders: new Map(), keys: [], count: 0 });
  const root = make();
  for (const key of keys) {
    const parts = key.name.split(':');
    let at = root;
    for (const part of parts.slice(0, -1)) {
      let next = at.folders.get(part);
      if (!next) at.folders.set(part, (next = make()));
      next.count++;
      at = next;
    }
    at.keys.push({ label: parts[parts.length - 1], key });
  }
  return root;
}

const byText = new Intl.Collator(undefined, { numeric: true }).compare;

function redisNodes(session: Session, depth: number, q: string[], out: Node[]): void {
  const tree = session.redis;
  if (!tree) return;
  const cid = session.connectionId;
  const matches = keyFilters(q);
  for (const db of tree.databases) {
    const id = `r:${cid}:${db.index}`;
    const current = session.current === dbName(db.index);
    const state = tree.loaded[db.index];
    if (db.keys === 0 && !current && !showEmpty.has(cid)) continue;
    const found = q.length === 0 ? state?.keys ?? [] : (state?.keys ?? []).filter((k) => matches(k.name));
    if (q.length > 0 && found.length === 0) continue;
    out.push({ id, kind: 'rdb', label: dbName(db.index), depth, connectionId: cid, container: dbName(db.index), database: db.index, icon: mdiDatabaseOutline,
      hasChildren: db.keys > 0, bold: current, meta: db.keys.toLocaleString() });
    if (q.length === 0 && !expanded.has(id)) continue;
    const more = !!state && state.cursor !== '0';
    const add = (branch: Branch, path: string, d: number): void => {
      for (const [name, child] of [...branch.folders].sort((a, b) => byText(a[0], b[0]))) {
        const folder = `${id}:${path}${name}:`;
        // a count is only exact once the whole database has been read
        out.push({ id: folder, kind: 'rfolder', label: name, depth: d, connectionId: cid, database: db.index, icon: mdiFolderOutline, hasChildren: true,
          meta: child.count.toLocaleString() + (more ? '+' : '') });
        if (q.length > 0 || expanded.has(folder)) add(child, `${path}${name}:`, d + 1);
      }
      for (const { label, key } of branch.keys.sort((a, b) => byText(a.label, b.label))) {
        out.push({ id: `${id}=${key.arg}`, kind: 'rkey', label, depth: d, connectionId: cid, database: db.index, key,
          icon: redisIcon[key.type] ?? mdiKeyVariant, hasChildren: false, meta: ttlText(key.ttl) || undefined });
      }
    };
    add(branches(found), '', depth + 1);
    const note = (kind: 'rmore' | 'rnote', label: string): void => {
      out.push({ id: `${id}:#${kind}`, kind, label, depth: depth + 1, connectionId: cid, database: db.index, icon: kind === 'rmore' ? mdiPlus : mdiMagnify, hasChildren: false, dim: true });
    };
    if (state?.loading) note('rnote', 'Reading keys…');
    else if (q.length === 0 && more) note('rmore', `Load more (${state.keys.length.toLocaleString()} of ${state.total.toLocaleString()})`);
    else if (q.length > 0 && state?.partialSearch) note('rnote', 'More matches exist: narrow the search');
  }
  const empty = tree.databases.filter((d) => d.keys === 0 && session.current !== dbName(d.index)).length;
  if (q.length === 0 && empty > 0 && !showEmpty.has(cid)) {
    out.push({ id: `r:${cid}:#empty`, kind: 'rnote', label: `${empty} empty database${empty === 1 ? '' : 's'}`, depth, connectionId: cid, icon: mdiDatabaseOutline, hasChildren: false, dim: true });
  }
}

/** Enter in the filter box, or applying the dialog's terms, also asks the servers, in the Redis databases that are open in the tree. */
function searchServers(): void {
  applyFilter();
  for (const session of Object.values(app.sessions)) {
    for (const db of session.redis?.databases ?? []) {
      if (expanded.has(`r:${session.connectionId}:${db.index}`)) void searchKeys(session, db.index, applied.value);
    }
  }
}

function applyTerms(next: string[]): void {
  terms.value = next;
  termsOpen.value = false;
  searchServers();
}

/** How many connections, schemas, tables, views and Redis keys the filter would find with one term (a table counts once, by name or by column). */
function countMatches(term: string): number {
  const q = [term.toLowerCase()];
  const keyMatches = keyFilters(q);
  let n = app.connections.filter((c) => [c.name, c.type, c.target].some((v) => hit((v ?? '').toLowerCase(), q))).length;
  for (const session of Object.values(app.sessions)) {
    for (const c of session.tree?.containers ?? []) {
      if (hit(c.name.toLowerCase(), q)) n++;
      n += c.tables.filter((t) => hit(nameOf(t), q) || hit(columnsOf(t), q)).length;
      for (const g of c.groups) if (VIEW_GROUPS.has(g.title)) n += g.items.filter((item) => hit(item.toLowerCase(), q)).length;
    }
    for (const db of Object.values(session.redis?.loaded ?? {})) n += db.keys.filter((k) => keyMatches(k.name)).length;
  }
  return n;
}

const groupIcon: Record<string, string> = { Views: mdiEyeOutline, 'Materialized views': mdiEyeOutline, Sequences: mdiFormatListNumbered, Synonyms: mdiLinkVariant, Triggers: mdiFlashOutline, Indexes: mdiSortAscending };
/** The object groups whose items can be queried like a table. */
const VIEW_GROUPS = new Set(['Views', 'Materialized views']);
const label = (type: string): string => (type === 'SQLServer' ? 'SQL Server' : type);

function sessionNodes(session: Session, depth: number, q: string[], out: Node[]): void {
  const tree = session.tree;
  const cid = session.connectionId;
  if (session.redis) return redisNodes(session, depth, q, out);
  if (!tree) return;
  const open = (id: string): boolean => q.length > 0 || expanded.has(id);
  const parents = [...new Set(tree.containers.map((c) => c.parent).filter((p): p is string => !!p))];

  const addContainer = (c: (typeof tree.containers)[number], d: number): void => {
    const tables = q.length === 0 ? c.tables : c.tables.filter((t) => hit(nameOf(t), q) || hit(columnsOf(t), q));
    if (q.length > 0 && tables.length === 0 && !hit(c.name.toLowerCase(), q)) return;
    const sc = scope(c);
    const cid2 = `c:${cid}:${sc}`;
    out.push({ id: cid2, kind: 'container', label: c.name, depth: d, connectionId: cid, container: c.name, icon: c.kind === 'schema' ? mdiFolderOutline : mdiDatabaseOutline,
      hasChildren: true, bold: session.current === c.name, meta: String(c.tables.length) });
    if (!open(cid2)) return;
    const tid = `t:${cid}:${sc}`;
    out.push({ id: tid, kind: 'tables', label: 'Tables', depth: d + 1, connectionId: cid, container: c.name, icon: mdiTableMultiple, hasChildren: tables.length > 0, meta: String(tables.length) });
    if (open(tid)) {
      for (const t of tables) {
        const id = `tb:${cid}:${sc}:${t.name}`;
        out.push({ id, kind: 'table', label: t.name, depth: d + 2, connectionId: cid, container: c.name, table: t.name, icon: mdiTable,
          hasChildren: t.columns.length > 0 || t.partitions.length > 0 });
        const columnMatch = q.length > 0 && hit(columnsOf(t), q) && !hit(nameOf(t), q);
        if (!(expanded.has(id) || columnMatch)) continue;
        const columnNodes = (depth: number): void => {
          for (const col of t.columns) {
            out.push({ id: `${id}:${col.name}`, kind: 'column', label: col.name, depth, connectionId: cid, container: c.name, table: t.name,
              icon: col.primaryKey ? mdiKeyVariant : mdiTableColumn, meta: col.type, pk: col.primaryKey, hasChildren: false });
          }
        };
        if (t.partitions.length === 0) {
          columnNodes(d + 3);
          continue;
        }
        // a partitioned table keeps its columns and its partitions in two subtrees
        const colsId = `${id}:#columns`;
        out.push({ id: colsId, kind: 'group', label: 'Columns', depth: d + 3, connectionId: cid, container: c.name, table: t.name, icon: mdiTableColumn,
          hasChildren: t.columns.length > 0, meta: String(t.columns.length) });
        if (expanded.has(colsId) || columnMatch) columnNodes(d + 4);
        const pid = `${id}:#partitions`;
        const method = t.partitions.find((p) => p.method)?.method;
        out.push({ id: pid, kind: 'group', label: 'Partitions', depth: d + 3, connectionId: cid, container: c.name, table: t.name, icon: mdiViewAgendaOutline,
          hasChildren: true, meta: (method ? method + ' | ' : '') + t.partitions.filter((p) => !p.parent).length });
        if (expanded.has(pid)) {
          // Java leaves a missing parent out of the JSON, so "no parent" is undefined here, not null
          const add = (parent: string | null, depth: number): void => {
            for (const p of t.partitions.filter((x) => (x.parent ?? null) === parent)) {
              const subs = t.partitions.some((x) => x.parent === p.name);
              const partId = `${pid}:${p.name}`;
              out.push({ id: partId, kind: 'partition', label: p.name, depth, connectionId: cid, container: c.name, table: p.table ? p.name : t.name, icon: mdiViewAgendaOutline,
                hasChildren: subs, meta: p.rows != null ? p.rows.toLocaleString() + ' rows' : undefined });
              if (subs && expanded.has(partId)) add(p.name, depth + 1);
            }
          };
          add(null, d + 4);
        }
      }
    }
    for (const g of c.groups) {
      // a view is found by name while filtering; the other object groups (indexes, triggers...) are not searched
      const isView = VIEW_GROUPS.has(g.title);
      if (q.length > 0 && !isView) continue;
      const items = q.length === 0 ? g.items : g.items.filter((item) => hit(item.toLowerCase(), q));
      if (q.length > 0 && items.length === 0) continue;
      const gid = `g:${cid}:${sc}:${g.title}`;
      // like the Tables folder, but it starts closed: views are rarely what one is looking for
      out.push({ id: gid, kind: 'group', label: g.title, depth: d + 1, connectionId: cid, container: c.name, icon: groupIcon[g.title] ?? mdiFolderOutline, hasChildren: items.length > 0, meta: String(items.length) });
      if (open(gid)) {
        for (const item of items) {
          out.push({ id: `${gid}:${item}`, kind: isView ? 'view' : 'object', label: item, depth: d + 2, connectionId: cid, container: c.name, table: isView ? item : undefined,
            icon: groupIcon[g.title] ?? mdiFolderOutline, hasChildren: false });
        }
      }
    }
  };

  if (parents.length > 0) {
    for (const p of parents) {
      const id = `d:${cid}:${p}`;
      out.push({ id, kind: 'database', label: p, depth, connectionId: cid, container: p, icon: mdiDatabaseOutline, hasChildren: true });
      if (open(id)) tree.containers.filter((c) => c.parent === p).forEach((c) => addContainer(c, depth + 1));
    }
  } else {
    tree.containers.forEach((c) => addContainer(c, depth));
  }
}

/** In the one-connection-at-a-time mode: the connection that fills the tree right now. */
const focusSession = computed(() => (prefs.treeMode === 'focus' && app.focused ? app.sessions[app.focused] ?? null : null));

const nodes = computed<Node[]>(() => {
  const q = applied.value.map((s) => s.toLowerCase());
  const out: Node[] = [];
  if (focusSession.value) {
    // the connection itself stays the top row, so its menu (edit, disconnect, monitor...) is at hand without going back
    const s = focusSession.value;
    out.push({ id: 'cn:' + s.connectionId, kind: 'connection', label: s.info.name, depth: 0, connectionId: s.connectionId, icon: mdiDatabase,
      badge: engineBadge(s.info.type), hasChildren: false, bold: true });
    sessionNodes(s, 1, q, out);
    return out;
  }
  const matches = (c: ConnectionInfo): boolean => {
    if (q.length === 0) return true;
    if ([c.name, c.type, c.target].some((v) => hit((v ?? '').toLowerCase(), q))) return true;
    const loaded = app.sessions[c.id]?.redis?.loaded;
    const keyMatches = keyFilters(q);
    if (loaded && Object.values(loaded).some((s) => s.keys.some((k) => keyMatches(k.name)))) return true;
    const tree = app.sessions[c.id]?.tree;
    return !!tree?.containers.some((k) => hit(k.name.toLowerCase(), q) || k.tables.some((t) => hit(nameOf(t), q) || hit(columnsOf(t), q)));
  };

  const addConnection = (c: ConnectionInfo, depth: number): void => {
    // in the one-connection mode a connection counts as open only once its structure is read (the list stays as it was until then)
    const session = prefs.treeMode === 'focus' && app.connecting[c.id] ? undefined : app.sessions[c.id];
    const id = 'cn:' + c.id;
    out.push({ id, kind: 'connection', label: c.name, depth, connectionId: c.id, icon: mdiDatabase, badge: engineBadge(c.type),
      hasChildren: !!session && prefs.treeMode === 'all', bold: !!session, dim: !session, open: expanded.has(id) });
    if (session && prefs.treeMode === 'all' && (q.length > 0 || expanded.has(id))) sessionNodes(session, depth + 1, q, out);
  };

  const visible = app.connections.filter(matches);
  [...visible].filter((c) => !c.folder).sort(compareConnections).forEach((c) => addConnection(c, 0));
  for (const name of folderNames()) {
    const items = visible.filter((c) => c.folder === name).sort(compareConnections);
    if (items.length === 0 && q.length > 0) continue;
    const open = q.length > 0 || !app.collapsedFolders.includes(name);
    out.push({ id: 'f:' + name, kind: 'folder', label: name, depth: 0, icon: mdiFolderOutline, hasChildren: items.length > 0, meta: String(items.length), open, color: tint(app.folderColors[name]) });
    if (open) items.forEach((c) => addConnection(c, 1));
  }
  return out;
});

// ---- only the rows in view are drawn: every row is 26px, so the window is plain arithmetic -------------------------
const ROW = 26;
const OVERSCAN = 12;
const treeEl = ref<HTMLElement | null>(null);
const scrollTop = ref(0);
const viewHeight = ref(600);
let resizeObserver: ResizeObserver | undefined;
onMounted(() => {
  if (!treeEl.value) return;
  viewHeight.value = treeEl.value.clientHeight;
  resizeObserver = new ResizeObserver(() => (viewHeight.value = treeEl.value?.clientHeight ?? viewHeight.value));
  resizeObserver.observe(treeEl.value);
});
onBeforeUnmount(() => resizeObserver?.disconnect());

const range = computed(() => {
  const start = Math.max(0, Math.floor(scrollTop.value / ROW) - OVERSCAN);
  const end = Math.min(nodes.value.length, Math.ceil((scrollTop.value + viewHeight.value) / ROW) + OVERSCAN);
  return { start, end };
});
const shown = computed(() => nodes.value.slice(range.value.start, range.value.end));
const padTop = computed(() => range.value.start * ROW);
const padBottom = computed(() => (nodes.value.length - range.value.end) * ROW);

/** The row the context menu was opened on: one menu serves the whole tree. */
const ctx = ref<Node | null>(null);

const isOpen = (n: Node): boolean => (n.kind === 'folder' || n.kind === 'connection' ? !!n.open || applied.value.length > 0 : expanded.has(n.id) || applied.value.length > 0);

function toggle(n: Node): void {
  if (!n.hasChildren) return;
  if (n.kind === 'folder') {
    toggleFolder(n.label);
    return;
  }
  if (expanded.has(n.id)) expanded.delete(n.id);
  else expanded.add(n.id);
}

const sessionOf = (n: Node): Session | undefined => (n.connectionId ? app.sessions[n.connectionId] : undefined);
const infoOf = (n: Node): ConnectionInfo | undefined => app.connections.find((c) => c.id === n.connectionId);

/** One click only selects; nothing expands. A database or schema becomes the one queries run in through "Use".
 *  `toggle`: a plain click on the connection that is already selected unselects it (a right click or double click never does). */
function click(n: Node, toggle = false): void {
  if (toggle && n.kind === 'connection' && selected.value === n.id) {
    selected.value = null;
    app.selected = null;
    return;
  }
  selected.value = n.id;
  if (n.connectionId) app.selected = n.connectionId;
  // these two rows are buttons: one click is enough
  if (n.kind === 'rmore') void loadKeys(sessionOf(n)!, n.database!);
  else if (n.id.endsWith(':#empty')) showEmpty.add(n.connectionId!);
}

async function openConnection(c: ConnectionInfo): Promise<void> {
  if (app.sessions[c.id]) {
    if (prefs.treeMode === 'focus') app.focused = c.id;
    return;
  }
  if (await connect(c)) expanded.add('cn:' + c.id); // (in the one-connection mode connect() also focuses it)
}

/** Double click expands or collapses; on a connection that is not open yet it connects first. */
async function dbl(n: Node): Promise<void> {
  click(n); // the two clicks of a double click may have toggled the selection off
  if (n.kind === 'rkey') {
    await openKey(sessionOf(n)!, n.database!, n.key!);
    return;
  }
  if (n.kind === 'view') {
    await openTable(sessionOf(n)!, n.container!, n.table!);
    return;
  }
  if (n.kind === 'connection') {
    const info = infoOf(n);
    if (info && (!app.sessions[info.id] || prefs.treeMode === 'focus')) await openConnection(info);
    else toggle(n);
    return;
  }
  toggle(n);
}

async function copyText(text: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text);
    toast('info', 'Copied', text.length > 80 ? text.slice(0, 80) + '…' : text);
  } catch (e) {
    fail('Could not copy', e);
  }
}

async function dropTable(n: Node): Promise<void> {
  const session = sessionOf(n);
  if (!session || !n.table) return;
  if (!(await confirm('Drop table', `Delete table "${n.table}"? This cannot be undone.`, 'Drop table', true))) return;
  try {
    await api.dropTable(session.connectionId, n.container!, n.table);
    await refreshContainer(session, n.container!);
    toast('ok', 'Table dropped', n.table);
  } catch (e) {
    fail('Could not drop the table', e);
  }
}

const isSchema = (session: Session | undefined): boolean => session?.info.type === 'PostgreSQL';

async function dropContainer(n: Node): Promise<void> {
  const session = sessionOf(n);
  if (!session) return;
  const what = isSchema(session) ? 'schema' : 'database';
  if (!(await confirm(`Drop ${what}`, `Delete ${what} "${n.container}" and everything in it? This cannot be undone.`, `Drop ${what}`, true))) return;
  try {
    await api.dropContainer(session.connectionId, n.container!);
    await loadTree(session);
    toast('ok', `${what[0].toUpperCase()}${what.slice(1)} dropped`, n.container);
  } catch (e) {
    fail(`Could not drop the ${what}`, e);
  }
}

async function disconnectNode(n: Node): Promise<void> {
  if (!n.connectionId) return;
  await disconnect(n.connectionId);
  expanded.delete('cn:' + n.connectionId);
}

function refreshAll(): void {
  for (const session of Object.values(app.sessions)) void loadTree(session);
  void api.connections().then((c) => (app.connections = c));
}

function collapseAll(): void {
  expanded.clear();
  for (const f of new Set([...app.folders, ...app.connections.map((c) => c.folder).filter((x): x is string => !!x)])) {
    if (!app.collapsedFolders.includes(f)) toggleFolder(f);
  }
  filter.value = '';
  terms.value = [];
}

const working = computed(() => currentSession());

// ---- drag and drop: arrange connections and folders ---------------------------------------------------------------
const drag = ref<{ kind: 'connection' | 'folder'; key: string } | null>(null);
const hint = ref<{ id: string; pos: DropPos } | null>(null);

const canDrag = (n: Node): boolean => (n.kind === 'connection' || n.kind === 'folder') && applied.value.length === 0 && !focusSession.value;
const dragKey = (n: Node): string => (n.kind === 'folder' ? n.label : n.connectionId!);

function dragStart(n: Node, e: DragEvent): void {
  if (!canDrag(n)) return e.preventDefault();
  drag.value = { kind: n.kind as 'connection' | 'folder', key: dragKey(n) };
  e.dataTransfer?.setData('text/plain', n.id);
  if (e.dataTransfer) e.dataTransfer.effectAllowed = 'move';
}

/** Where a drop on this row would land, or null when it can't. */
function dropPos(n: Node, e: DragEvent): DropPos | null {
  const d = drag.value;
  if (!d || !canDrag(n)) return null;
  const rect = (e.currentTarget as HTMLElement).getBoundingClientRect();
  const half: DropPos = e.clientY < rect.top + rect.height / 2 ? 'before' : 'after';
  if (d.kind === 'connection') {
    if (n.kind === 'folder') return 'into';
    return n.connectionId === d.key ? null : half;
  }
  return n.kind === 'folder' && n.label !== d.key ? half : null;
}

function dragOver(n: Node, e: DragEvent): void {
  const pos = dropPos(n, e);
  if (!pos) return;
  e.preventDefault();
  e.stopPropagation();
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move';
  if (hint.value?.id !== n.id || hint.value.pos !== pos) hint.value = { id: n.id, pos };
}

function drop(n: Node, e: DragEvent): void {
  const d = drag.value;
  const pos = dropPos(n, e);
  dragEnd();
  if (!d || !pos) return;
  e.preventDefault();
  e.stopPropagation();
  if (d.kind === 'folder') void dropFolder(d.key, n.label, pos);
  else void dropConnection(d.key, n.kind === 'folder' ? { folder: n.label } : { connection: n.connectionId }, pos);
}

/** Dropping a connection on empty space takes it out of its folder. */
function overRoot(e: DragEvent): void {
  if (drag.value?.kind !== 'connection' || (e.target as HTMLElement).closest('.node')) return;
  e.preventDefault();
  hint.value = { id: 'root', pos: 'into' };
}

function dropRoot(e: DragEvent): void {
  const d = drag.value;
  const onNode = (e.target as HTMLElement).closest('.node');
  dragEnd();
  if (d?.kind !== 'connection' || onNode) return;
  e.preventDefault();
  void dropConnection(d.key, {}, 'into');
}

function dragEnd(): void {
  drag.value = null;
  hint.value = null;
}
</script>

<template>
  <div class="tree-wrap">
    <div class="sh">
      <template v-if="focusSession">
        <button class="ib" title="Back to all connections" @click="app.focused = null"><Icon :path="mdiArrowLeft" /></button>
        <span class="t">Connections</span>
      </template>
      <span v-else class="t">Connections</span>
      <DropdownMenuRoot>
        <DropdownMenuTrigger class="ib" title="Create"><Icon :path="mdiPlus" /></DropdownMenuTrigger>
        <DropdownMenuPortal>
          <DropdownMenuContent class="menu" align="end" :side-offset="4">
            <DropdownMenuItem class="menu-item" @select="dialogs.connection = {}"><Icon :path="mdiLanConnect" /> New connection</DropdownMenuItem>
            <DropdownMenuItem class="menu-item" @select="newFolder()"><Icon :path="mdiFolderPlusOutline" /> New folder</DropdownMenuItem>
            <DropdownMenuItem v-if="hasCustomOrder()" class="menu-item" @select="resetOrder()"><Icon :path="mdiSortAlphabeticalAscending" /> Sort A–Z again</DropdownMenuItem>
            <template v-if="working && !working.redis">
              <DropdownMenuSeparator class="menu-sep" />
              <div class="menu-label">{{ working.info.name }}</div>
              <DropdownMenuItem class="menu-item" :disabled="!working.current" @select="working.current && (dialogs.tableEditor = { connectionId: working.connectionId, container: working.current })"><Icon :path="mdiTablePlus" /> New table</DropdownMenuItem>
              <DropdownMenuItem v-if="working.info.type !== 'SQLite'" class="menu-item" @select="dialogs.newContainer = { connectionId: working.connectionId, kind: isSchema(working) ? 'schema' : 'database' }"><Icon :path="mdiDatabasePlusOutline" /> New {{ isSchema(working) ? 'schema' : 'database' }}</DropdownMenuItem>
            </template>
          </DropdownMenuContent>
        </DropdownMenuPortal>
      </DropdownMenuRoot>
      <button class="ib" title="Refresh" @click="refreshAll"><Icon :path="mdiRefresh" /></button>
      <button class="ib" title="Collapse all" @click="collapseAll"><Icon :path="mdiCollapseAllOutline" /></button>
      <button class="ib" :title="'Active connections (' + Object.keys(app.sessions).length + ')'" @click="dialogs.activeConnections = true"><Icon :path="mdiServerNetwork" /></button>
    </div>
    <div class="filter-bar">
      <label class="search"><Icon :path="mdiMagnify" /><input v-model="filter" placeholder="Filter connections and objects" :title="Object.values(app.sessions).some((s) => s.redis) ? 'Press Enter to search Redis keys on the server too' : undefined" @keydown.enter="searchServers" /><button v-if="filter" class="ib sm" @click="filter = ''"><Icon :path="mdiClose" /></button></label>
      <button class="ib" :class="{ active: terms.length > 0 }" title="Filter by several terms" @click="termsOpen = true"><Icon :path="mdiFilterVariant" /></button>
    </div>
    <TreeFilterDialog v-if="termsOpen" :terms="terms" :count="countMatches" @apply="applyTerms" @close="termsOpen = false" />

    <ContextMenuRoot>
      <ContextMenuTrigger as-child>
    <div ref="treeEl" class="tree" @contextmenu.capture="ctx = null" :class="{ 'drop-root': hint?.id === 'root' }" role="tree" @scroll.passive="scrollTop = ($event.currentTarget as HTMLElement).scrollTop" @dragover="overRoot" @drop="dropRoot" @dragleave.self="hint = null">
      <div v-if="focusSession && focusSession.loadingTree && !focusSession.tree" class="empty">Reading structure…</div>
      <div v-if="app.ready && app.connections.length === 0" class="empty">No connections yet.</div>
      <div :style="{ paddingTop: padTop + 'px', paddingBottom: padBottom + 'px' }">
          <div v-for="n in shown" :key="n.id" class="node" :draggable="canDrag(n)" :class="[hint?.id === n.id ? 'drop-' + hint.pos : '', { dragging: !!drag && (n.kind === 'connection' || n.kind === 'folder') && n.kind === drag.kind && dragKey(n) === drag.key, sel: selected === n.id, dim: n.dim, bold: n.bold, live: n.kind === 'connection' && !n.dim, closed: n.kind === 'connection' && !!n.dim, current: (n.kind === 'container' || n.kind === 'rdb') && n.bold }]" :style="{ paddingLeft: n.depth * 14 + 6 + 'px' }" role="treeitem"
            :data-connection="n.kind === 'connection' ? n.connectionId : undefined" :title="n.kind === 'rkey' ? `${n.key!.name} (${n.key!.type})` : undefined" @click="click(n, true)" @dblclick="dbl(n)" @contextmenu="click(n); ctx = n"
            @dragstart="dragStart(n, $event)" @dragover="dragOver(n, $event)" @drop="drop(n, $event)" @dragend="dragEnd">
            <button class="chev" tabindex="-1" @click.stop="toggle(n)">
              <Icon v-if="n.hasChildren" :path="isOpen(n) ? mdiChevronDown : mdiChevronRight" :size="16" />
            </button>
            <Icon :path="n.icon" class="ic" :class="{ key: n.pk }" :style="n.color ? { color: n.color } : undefined" />
            <span class="label">{{ n.label }}</span>
            <span v-if="n.badge" class="badge">{{ n.badge }}</span>
            <span v-if="n.kind === 'connection' && app.connecting[n.connectionId!]" class="meta">connecting…</span>
            <span v-else-if="n.meta" class="meta mono"><template v-for="(m, i) in n.meta.split(' | ')" :key="i"><i v-if="i" class="vsep" />{{ m }}</template></span>
          </div>
      </div>
    </div>
      </ContextMenuTrigger>
      <template v-if="ctx">
        <ContextMenuPortal>
          <ContextMenuContent v-if="ctx.kind === 'connection'" class="menu">
            <ContextMenuItem v-if="!sessionOf(ctx)" class="menu-item" @select="openConnection(infoOf(ctx)!)"><Icon :path="mdiLanConnect" /> Connect</ContextMenuItem>
            <template v-else>
              <ContextMenuItem class="menu-item" @select="newTab(ctx.connectionId!)"><Icon :path="mdiPlay" /> New query</ContextMenuItem>
              <ContextMenuItem v-if="infoOf(ctx)?.type !== 'SQLite' && infoOf(ctx)?.type !== 'Redis'" class="menu-item" @select="dialogs.monitor = { connectionId: ctx.connectionId! }"><Icon :path="mdiMonitorDashboard" /> Server monitor</ContextMenuItem>
              <ContextMenuItem class="menu-item" @select="loadTree(sessionOf(ctx)!)"><Icon :path="mdiRefresh" /> Refresh</ContextMenuItem>
              <template v-if="panel.supported">
                <ContextMenuSeparator class="menu-sep" />
                <ContextMenuItem v-if="clientOf(infoOf(ctx)!.type)" class="menu-item" @select="openClient(ctx.connectionId!)"><Icon :path="mdiConsole" /> Open in terminal <span class="shortcut">{{ clientOf(infoOf(ctx)!.type) }}</span></ContextMenuItem>
                <ContextMenuItem v-if="infoOf(ctx)?.ssh" class="menu-item" @select="openSsh(ctx.connectionId!)"><Icon :path="mdiSsh" /> Open SSH shell</ContextMenuItem>
                <ContextMenuItem v-if="clientOf(infoOf(ctx)!.type)" class="menu-item" @select="copyCommandLine(ctx.connectionId!)"><Icon :path="mdiContentCopy" /> Copy command line</ContextMenuItem>
                <ContextMenuSeparator class="menu-sep" />
              </template>
              <ContextMenuItem class="menu-item" @select="disconnectNode(ctx)"><Icon :path="mdiLanDisconnect" /> Disconnect</ContextMenuItem>
            </template>
            <ContextMenuItem class="menu-item" @select="openFileOnConnection(ctx.connectionId!)"><Icon :path="mdiFolderOpenOutline" /> {{ infoOf(ctx)?.type === 'Redis' ? 'Open command file…' : 'Open SQL file…' }}</ContextMenuItem>
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item" @select="dialogs.connection = { id: ctx.connectionId }"><Icon :path="mdiPencilOutline" /> Edit connection</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="duplicateConnection(infoOf(ctx)!)"><Icon :path="mdiContentCopy" /> Duplicate</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="togglePin(infoOf(ctx)!)"><Icon :path="infoOf(ctx)?.pinned ? mdiPinOutline : mdiPin" /> {{ infoOf(ctx)?.pinned ? 'Unpin' : 'Pin to top' }}</ContextMenuItem>
            <ContextMenuSub>
              <ContextMenuSubTrigger class="menu-item"><Icon :path="mdiFolderOutline" /> Move to folder <Icon :path="mdiChevronRight" style="margin-left: auto" /></ContextMenuSubTrigger>
              <ContextMenuPortal>
                <ContextMenuSubContent class="menu">
                  <ContextMenuItem v-if="infoOf(ctx)?.folder" class="menu-item" @select="moveConnection(infoOf(ctx)!, '')">No folder</ContextMenuItem>
                  <ContextMenuItem v-for="f in [...new Set([...app.folders, ...app.connections.map((c) => c.folder).filter((x) => !!x)])]" :key="f as string" class="menu-item" :disabled="f === infoOf(ctx)?.folder" @select="moveConnection(infoOf(ctx)!, f as string)">{{ f }}</ContextMenuItem>
                  <ContextMenuSeparator class="menu-sep" />
                  <ContextMenuItem class="menu-item" @select="moveToNewFolder(infoOf(ctx)!)"><Icon :path="mdiPlus" /> New folder…</ContextMenuItem>
                </ContextMenuSubContent>
              </ContextMenuPortal>
            </ContextMenuSub>
            <AgentAccessMenu :connection-id="ctx.connectionId!" />
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item danger" @select="removeConnection(infoOf(ctx)!)"><Icon :path="mdiDeleteOutline" /> Delete</ContextMenuItem>
          </ContextMenuContent>
          <ContextMenuContent v-else-if="ctx.kind === 'folder'" class="menu">
            <ContextMenuItem class="menu-item" @select="dialogs.connection = { folder: ctx.label }"><Icon :path="mdiLanConnect" /> New connection here</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="renameFolder(ctx.label)"><Icon :path="mdiPencilOutline" /> Rename</ContextMenuItem>
            <ContextMenuSub>
              <ContextMenuSubTrigger class="menu-item"><Icon :path="mdiPaletteOutline" /> Color <Icon :path="mdiChevronRight" style="margin-left: auto" /></ContextMenuSubTrigger>
              <ContextMenuPortal>
                <ContextMenuSubContent class="menu">
                  <ContextMenuItem class="menu-item" :class="{ on: !app.folderColors[ctx.label] }" @select="setFolderColor(ctx.label, null)"><span class="swatch none" />Default</ContextMenuItem>
                  <ContextMenuItem v-for="a in ACCENTS" :key="a.key" class="menu-item" :class="{ on: app.folderColors[ctx.label] === a.key }" @select="setFolderColor(ctx.label, a.key)"><span class="swatch" :style="{ background: tint(a.key) }" />{{ a.name }}</ContextMenuItem>
                </ContextMenuSubContent>
              </ContextMenuPortal>
            </ContextMenuSub>
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item danger" @select="removeFolder(ctx.label)"><Icon :path="mdiDeleteOutline" /> Delete folder</ContextMenuItem>
          </ContextMenuContent>
          <ContextMenuContent v-else-if="ctx.kind === 'rkey'" class="menu">
            <ContextMenuItem class="menu-item" @select="openKey(sessionOf(ctx)!, ctx.database!, ctx.key!)"><Icon :path="mdiTableSearch" /> Open</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="copyText(ctx.key!.name)"><Icon :path="mdiContentCopy" /> Copy name</ContextMenuItem>
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item" @select="expireKey(sessionOf(ctx)!, ctx.database!, ctx.key!.arg, ctx.key!.ttl)"><Icon :path="mdiTimerOutline" /> Set expiry…</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="renameKey(sessionOf(ctx)!, ctx.database!, ctx.key!.arg)"><Icon :path="mdiPencilOutline" /> Rename…</ContextMenuItem>
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item danger" @select="deleteKey(sessionOf(ctx)!, ctx.database!, ctx.key!.arg)"><Icon :path="mdiDeleteOutline" /> Delete key</ContextMenuItem>
          </ContextMenuContent>
          <ContextMenuContent v-else-if="ctx.kind === 'rdb'" class="menu">
            <ContextMenuItem class="menu-item" @select="openQuery(sessionOf(ctx)!, ctx.container!)"><Icon :path="mdiFilePlusOutline" /> New query</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="selectContainer(sessionOf(ctx)!, ctx.container!)"><Icon :path="mdiPlay" /> Use</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="loadKeys(sessionOf(ctx)!, ctx.database!, true)"><Icon :path="mdiRefresh" /> Refresh</ContextMenuItem>
          </ContextMenuContent>
          <ContextMenuContent v-else-if="ctx.kind === 'table'" class="menu">
            <ContextMenuItem class="menu-item" @select="openTable(sessionOf(ctx)!, ctx.container!, ctx.table!)"><Icon :path="mdiTableSearch" /> Quick Select (100 rows)</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="openScript(sessionOf(ctx)!, ctx.container!, ctx.table!, 'select')"><Icon :path="mdiScriptTextOutline" /> Script: SELECT</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="openScript(sessionOf(ctx)!, ctx.container!, ctx.table!, 'insert')"><Icon :path="mdiScriptTextOutline" /> Script: INSERT</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="openScript(sessionOf(ctx)!, ctx.container!, ctx.table!, 'create')"><Icon :path="mdiScriptTextOutline" /> Script: CREATE</ContextMenuItem>
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item" @select="dialogs.tableInfo = { connectionId: ctx.connectionId!, container: ctx.container!, table: ctx.table! }"><Icon :path="mdiInformationOutline" /> Properties</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="dialogs.tableEditor = { connectionId: ctx.connectionId!, container: ctx.container!, table: ctx.table }"><Icon :path="mdiPencilOutline" /> Edit table</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="dialogs.generate = { connectionId: ctx.connectionId!, container: ctx.container!, table: ctx.table! }"><Icon :path="mdiDiceMultipleOutline" /> Generate data…</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="copyText(ctx.table!)"><Icon :path="mdiContentCopy" /> Copy name</ContextMenuItem>
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item danger" @select="dropTable(ctx)"><Icon :path="mdiDeleteOutline" /> Drop table</ContextMenuItem>
          </ContextMenuContent>
          <ContextMenuContent v-else-if="ctx.kind === 'view'" class="menu">
            <ContextMenuItem class="menu-item" @select="openTable(sessionOf(ctx)!, ctx.container!, ctx.table!)"><Icon :path="mdiTableSearch" /> Quick Select (100 rows)</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="openScript(sessionOf(ctx)!, ctx.container!, ctx.table!, 'select')"><Icon :path="mdiScriptTextOutline" /> Script: SELECT</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="copyText(ctx.table!)"><Icon :path="mdiContentCopy" /> Copy name</ContextMenuItem>
          </ContextMenuContent>
          <ContextMenuContent v-else-if="ctx.kind === 'column'" class="menu">
            <ContextMenuItem class="menu-item" @select="dialogs.columnInfo = { connectionId: ctx.connectionId!, container: ctx.container!, table: ctx.table!, column: ctx.label }"><Icon :path="mdiInformationOutline" /> Properties</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="copyText(ctx.label)"><Icon :path="mdiContentCopy" /> Copy name</ContextMenuItem>
          </ContextMenuContent>
          <ContextMenuContent v-else-if="ctx.kind === 'container' || ctx.kind === 'tables'" class="menu">
            <ContextMenuItem class="menu-item" @select="openQuery(sessionOf(ctx)!, ctx.container!)"><Icon :path="mdiFilePlusOutline" /> New query</ContextMenuItem>
            <ContextMenuItem v-if="ctx.kind === 'container'" class="menu-item" @select="selectContainer(sessionOf(ctx)!, ctx.container!)"><Icon :path="mdiPlay" /> Use</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="dialogs.tableEditor = { connectionId: ctx.connectionId!, container: ctx.container! }"><Icon :path="mdiTablePlus" /> New table</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="refreshContainer(sessionOf(ctx)!, ctx.container!)"><Icon :path="mdiRefresh" /> Refresh</ContextMenuItem>
            <ContextMenuItem class="menu-item" @select="dialogs.diagram = { connectionId: ctx.connectionId!, container: ctx.container! }"><Icon :path="mdiGraphOutline" /> ER diagram</ContextMenuItem>
            <template v-if="ctx.kind === 'container'">
              <ContextMenuItem class="menu-item" @select="copyText(ctx.container!)"><Icon :path="mdiContentCopy" /> Copy name</ContextMenuItem>
              <template v-if="sessionOf(ctx)?.info.type !== 'SQLite'">
                <ContextMenuSeparator class="menu-sep" />
                <ContextMenuItem class="menu-item danger" @select="dropContainer(ctx)"><Icon :path="mdiDeleteOutline" /> Drop {{ isSchema(sessionOf(ctx)) ? 'schema' : 'database' }}</ContextMenuItem>
              </template>
            </template>
          </ContextMenuContent>
          <!-- a partition is only worth a menu where it is a table of its own; the label nodes (groups, objects) have none -->
          <ContextMenuContent v-else-if="ctx.kind === 'partition' && sessionOf(ctx)?.info.type === 'PostgreSQL'" class="menu">
            <ContextMenuItem class="menu-item" @select="openTable(sessionOf(ctx)!, ctx.container!, ctx.table!)"><Icon :path="mdiTableSearch" /> Quick Select (100 rows)</ContextMenuItem>
          </ContextMenuContent>
        </ContextMenuPortal>
        </template>
    </ContextMenuRoot>
  </div>
</template>

<style scoped>
.tree-wrap { flex: 1; min-height: 0; display: flex; flex-direction: column; }
.sh { display: flex; align-items: center; gap: 2px; padding: 8px 6px 6px 12px; }
.sh .t { font-weight: 600; flex: 1; }
.filter-bar { display: flex; gap: 4px; margin: 0 8px 8px; }
/* stays lit under the mouse */
.filter-bar .ib.active:hover { background: var(--accent-tint-strong); color: var(--accent); }
.search { flex: 1; min-width: 0; display: flex; align-items: center; gap: 8px; height: 28px; padding: 0 4px 0 8px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-raised); color: var(--text-3); }
.search:focus-within { border-color: var(--accent); }
.search input { flex: 1; min-width: 0; border: 0; outline: 0; background: none; font-size: 12.5px; }
.tree { flex: 1; overflow: auto; padding: 0 6px 8px; }
.node { display: flex; align-items: center; gap: 4px; height: 26px; padding-right: 6px; border-radius: 0; white-space: nowrap; }
.node:hover { background: var(--bg-hover); }
.node { position: relative; }
.node.sel { background: var(--accent-tint-strong); }
.node.dragging { opacity: 0.45; }
.node.drop-before::after, .node.drop-after::after { content: ''; position: absolute; left: 0; right: 0; height: 2px; background: var(--accent); pointer-events: none; }
.node.drop-before::after { top: 0; }
.node.drop-after::after { bottom: 0; }
.node.drop-into { background: var(--accent-tint-strong); outline: 1px solid var(--accent); outline-offset: -1px; }
.tree.drop-root { box-shadow: inset 0 -2px 0 var(--accent); }
.node.dim .label { color: var(--text-2); }
/* what is active is told by type, never by a fill (a fill is for the row you clicked): an open connection is bold with a full-strength icon,
   a closed one is faded */
.node.live .ic { color: var(--text); }
.node.dim .ic { opacity: 0.55; }
.node.closed .ic { color: var(--text-3); opacity: 1; }
.node.dim .badge { background: var(--bg-hover); color: var(--text-3); }
.focus-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.node.bold .label { font-weight: 600; }
/* the database/schema queries run in: bold accent label and icon, no fill */
.node.current .ic, .node.current .label { color: var(--accent); }
.chev { width: 16px; height: 16px; display: grid; place-items: center; color: var(--text-3); flex: none; }
.ic { color: var(--text-2); }
.swatch { width: 12px; height: 12px; border-radius: 2px; flex: none; }
.swatch.none { border: 1px solid var(--text-3); }
.node.sel:not(.closed) .ic { color: var(--accent); }
.ic.key { color: var(--text); }
/* the right padding keeps overflow:hidden from shaving the last glyph (sub-pixel text width, bold overhang) */
.label { overflow: hidden; text-overflow: ellipsis; min-width: 0; padding-right: 2px; }
.badge { font: 700 9.5px var(--mono); padding: 1px 4px; margin-left: 2px; border-radius: 3px; background: var(--accent-tint-strong); color: var(--accent); flex: none; }
.meta { margin-left: auto; padding-left: 8px; color: var(--text-3); font-size: 11px; }
</style>
