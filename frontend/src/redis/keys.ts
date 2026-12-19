// What the tree holds of a Redis connection: its databases and the keys loaded so far, in batches.
import { api, type RedisDatabase, type RedisKey } from '../api';
import { app, newTab, runTab, selectContainer, type Session } from '../store';
import { confirm, fail, prompt, toast } from '../ui';

export interface RedisKeys {
  keys: RedisKey[];
  /** Where the next batch starts; "0" once the database has been read to the end. */
  cursor: string;
  /** Keys in the database. */
  total: number;
  loading: boolean;
  /** The last server-side search found more than it brought. */
  partialSearch: boolean;
}

export interface RedisTree {
  databases: RedisDatabase[];
  /** By database index; a database is read when it is first opened. */
  loaded: Record<number, RedisKeys>;
}

export const dbName = (index: number): string => `db${index}`;

/** Reads the databases of a connection, and again the keys of those that were open (a refresh). */
export async function loadRedis(session: Session): Promise<void> {
  session.loadingTree = true;
  try {
    const result = await api.redisDatabases(session.connectionId);
    if (app.sessions[session.connectionId] !== session) return;
    const before = session.redis;
    session.redis = { databases: result.databases, loaded: before?.loaded ?? {} };
    session.current = dbName(result.current);
    for (const index of Object.keys(before?.loaded ?? {})) void loadKeys(session, Number(index), true);
  } catch (e) {
    fail('Could not read the Redis databases', e);
  } finally {
    session.loadingTree = false;
  }
}

function merge(into: RedisKey[], found: RedisKey[]): RedisKey[] {
  const all = new Map(into.map((k) => [k.arg, k]));
  found.forEach((k) => all.set(k.arg, k));
  return [...all.values()];
}

/** The latest request per database: an older one that finishes late must not overwrite a newer result. */
const sequence: Record<string, number> = {};

/** Loads the first batch of a database (`restart`) or the next one. */
export async function loadKeys(session: Session, database: number, restart = false): Promise<void> {
  const tree = session.redis;
  if (!tree) return;
  tree.loaded[database] ??= { keys: [], cursor: '0', total: 0, loading: false, partialSearch: false };
  const state = tree.loaded[database];
  if (state.loading && !restart) return;
  const id = `${session.connectionId}:${database}`;
  const seq = (sequence[id] = (sequence[id] ?? 0) + 1);
  state.loading = true;
  try {
    const batch = await api.redisKeys(session.connectionId, database, restart ? '0' : state.cursor);
    if (sequence[id] !== seq) return;
    state.keys = restart ? batch.keys : merge(state.keys, batch.keys);
    state.cursor = batch.cursor;
    state.total = batch.total;
    const summary = session.redis?.databases.find((d) => d.index === database);
    if (summary) summary.keys = batch.total;
  } catch (e) {
    if (sequence[id] === seq) fail('Could not read the keys', e);
  } finally {
    if (sequence[id] === seq) state.loading = false;
  }
}

/** Asks the server for keys matching any of the filter's terms, so that keys not loaded yet are found too. */
export async function searchKeys(session: Session, database: number, terms: string[]): Promise<void> {
  const state = session.redis?.loaded[database];
  if (!state || terms.length === 0) return;
  // plain text means "contains"; a pattern is passed on as it is
  const matches = terms.map((text) => (/[*?[]/.test(text) ? text : `*${text.replace(/\\/g, '\\\\')}*`));
  state.loading = true;
  try {
    const batches = await Promise.all(matches.map((match) => api.redisKeys(session.connectionId, database, '0', match)));
    for (const batch of batches) state.keys = merge(state.keys, batch.keys);
    state.partialSearch = batches.some((batch) => batch.cursor !== '0');
  } catch (e) {
    fail('Could not search the keys', e);
  } finally {
    state.loading = false;
  }
}

/** Whether a key passes the filter box: a glob pattern when it has wildcards, else a part of the name. */
export function keyFilter(text: string): (name: string) => boolean {
  const q = text.toLowerCase();
  if (!/[*?]/.test(q)) return (name) => name.toLowerCase().includes(q);
  const source = q.replace(/[.+^${}()|\\]/g, '\\$&').replace(/\*/g, '.*').replace(/\?/g, '.');
  try {
    const pattern = new RegExp(`^${source}$`, 'i');
    return (name) => pattern.test(name);
  } catch {
    return (name) => name.toLowerCase().includes(q);
  }
}

/** Whether a key passes any of several filter terms. */
export function keyFilters(terms: string[]): (name: string) => boolean {
  const fs = terms.map(keyFilter);
  return (name) => fs.some((f) => f(name));
}

/** The command that shows the value of a key. Long lists, sorted sets and streams show their first thousand entries. */
export function readCommand(key: RedisKey): string {
  switch (key.type) {
    case 'string': return `GET ${key.arg}`;
    case 'hash': return `HGETALL ${key.arg}`;
    case 'list': return `LRANGE ${key.arg} 0 999`;
    case 'set': return `SMEMBERS ${key.arg}`;
    case 'zset': return `ZREVRANGE ${key.arg} 0 999 WITHSCORES`;
    case 'stream': return `XREVRANGE ${key.arg} + - COUNT 1000`;
    case 'ReJSON-RL': return `JSON.GET ${key.arg}`;
    default: return `TYPE ${key.arg}`;
  }
}

/** Opens a key in a new tab with its read command, already run. */
export async function openKey(session: Session, database: number, key: RedisKey): Promise<void> {
  if (session.current !== dbName(database)) {
    await selectContainer(session, dbName(database));
    if (session.current !== dbName(database)) return;
  }
  const text = readCommand(key);
  const tab = newTab(session.connectionId, text, key.name);
  tab.savedText = text; // generated, not something the user wrote: closing it should not ask
  await runTab(tab, { mode: 'all', text });
}

// ---- changing a key itself ------------------------------------------------------------------------------------------

/** Shows a change to a key in the loaded list at once: `replacement` null removes it. */
function patchLoaded(session: Session, database: number, arg: string, replacement: Partial<RedisKey> | null): void {
  const state = session.redis?.loaded[database];
  if (!state) return;
  state.keys = replacement ? state.keys.map((k) => (k.arg === arg ? { ...k, ...replacement } : k)) : state.keys.filter((k) => k.arg !== arg);
}

/** The name of a key as shown, from the way it is written in a command. */
const shownName = (arg: string): string => (arg.startsWith('"') ? arg.slice(1, -1).replace(/\\(["\\])/g, '$1') : arg);

/** The open results that show this key, with their tabs. */
function showing(session: Session, database: number, arg: string) {
  return app.tabs
    .filter((tab) => tab.connectionId === session.connectionId)
    .flatMap((tab) => tab.items.flatMap((item) =>
      item.kind === 'grid' && item.grid.redisKey?.database === database && item.grid.redisKey.arg === arg ? [{ tab, item, grid: item.grid }] : []));
}

/** Changing the key itself would leave unapplied edits pointing at something else. */
function hasEdits(session: Session, database: number, arg: string): boolean {
  const edited = showing(session, database, arg).some(({ grid }) => grid.pending.updates + grid.pending.inserts + grid.pending.deletes > 0);
  if (edited) toast('info', 'Unapplied changes', 'Apply or revert the changes to this key first.');
  return edited;
}

/** After a rename: the tabs that show the key now say its new name, and read it again. */
async function follow(session: Session, database: number, old: string, arg: string): Promise<void> {
  for (const { tab, item } of showing(session, database, old)) {
    // only a whole argument is replaced: "cart:1" must leave "cart:10" alone
    const renameIn = (line: string): string => ` ${line} `.split(` ${old} `).join(` ${arg} `).slice(1, -1);
    const command = renameIn(item.sql);
    if (tab.title === shownName(old)) tab.title = shownName(arg);
    tab.text = tab.text.split('\n').map(renameIn).join('\n');
    await runTab(tab, { mode: 'all', text: command });
  }
}

/** Asks for a new expiry; returns the seconds the key now has (-1 for none), or null when nothing changed. */
export async function expireKey(session: Session, database: number, arg: string, ttl: number): Promise<number | null> {
  const answer = await prompt('Set expiry', `Seconds until "${shownName(arg)}" expires (-1 to keep it for good)`, String(ttl), 'Set');
  if (answer === null || answer.trim() === '') return null;
  const seconds = Number(answer.trim());
  if (!Number.isInteger(seconds) || seconds < -1) {
    toast('error', 'Not a number of seconds', 'Enter a whole number, or -1 to remove the expiry.');
    return null;
  }
  try {
    await api.redisExpire(session.connectionId, database, arg, seconds);
    patchLoaded(session, database, arg, { ttl: seconds });
    showing(session, database, arg).forEach(({ grid }) => (grid.redisKey!.ttl = seconds));
    toast('ok', seconds < 0 ? 'Expiry removed' : 'Expiry set');
    return seconds;
  } catch (e) {
    fail('Could not set the expiry', e);
    return null;
  }
}

export async function renameKey(session: Session, database: number, arg: string): Promise<void> {
  if (hasEdits(session, database, arg)) return;
  const name = shownName(arg);
  const to = await prompt('Rename key', 'Key name', name, 'Rename');
  if (!to || to === name) return;
  try {
    const renamed = await api.redisRename(session.connectionId, database, arg, to);
    patchLoaded(session, database, arg, { name: to, arg: renamed.arg });
    toast('ok', 'Key renamed', to);
    await follow(session, database, arg, renamed.arg);
  } catch (e) {
    fail('Could not rename the key', e);
  }
}

export async function deleteKey(session: Session, database: number, arg: string): Promise<void> {
  if (!(await confirm('Delete key', `Delete "${shownName(arg)}" from ${dbName(database)}? This cannot be undone.`, 'Delete key', true))) return;
  try {
    await api.redisDelete(session.connectionId, database, arg);
    patchLoaded(session, database, arg, null);
    const summary = session.redis?.databases.find((d) => d.index === database);
    if (summary) summary.keys = Math.max(0, summary.keys - 1);
    const state = session.redis?.loaded[database];
    if (state) state.total = Math.max(0, state.total - 1);
    // a result of a key that is gone has nothing left to show
    for (const { tab, item } of showing(session, database, arg)) {
      tab.items.splice(tab.items.indexOf(item), 1);
      tab.active = Math.max(0, Math.min(tab.active, tab.items.length - 1));
    }
    toast('ok', 'Key deleted', shownName(arg));
  } catch (e) {
    fail('Could not delete the key', e);
  }
}

export function ttlText(seconds: number): string {
  if (seconds < 0) return '';
  if (seconds < 60) return `${seconds}s`;
  if (seconds < 3600) return `${Math.floor(seconds / 60)}m`;
  if (seconds < 86400) return `${Math.floor(seconds / 3600)}h`;
  return `${Math.floor(seconds / 86400)}d`;
}
