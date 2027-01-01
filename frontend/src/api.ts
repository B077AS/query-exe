// One typed function per Java handler (see api/*.java). Keep both in sync by hand.
import { call, onEvent } from './jolt';

// ---- connections -------------------------------------------------------------------------------------------------

export interface DriverInfo {
  name: string;
  version: string;
  driverClass: string;
  downloadUrl: string;
  fileName: string;
  downloaded?: boolean;
}

export interface EngineType {
  key: string;
  defaultPort: string;
  fileBased: boolean;
  jdbcPrefix: string;
  /** Redis: keys and commands instead of tables and SQL. */
  keyValue: boolean;
  /** Absent for an engine that has no JDBC driver. */
  driver?: DriverInfo;
}

export interface RedisDatabase {
  index: number;
  keys: number;
}
export interface RedisKey {
  name: string;
  /** The key as an argument of a command (quoted where needed). */
  arg: string;
  type: string;
  /** Seconds left, -1 when the key does not expire. */
  ttl: number;
}

export interface ConnectionInfo {
  id: string;
  name: string;
  type: string;
  host: string | null;
  port: string | null;
  database: string | null;
  username: string | null;
  url: string | null;
  target: string;
  folder: string | null;
  pinned: boolean;
  hasPassword: boolean;
  ssh: (SshForm & { hasPassword: boolean }) | null;
  connected: boolean;
  driver: DriverInfo | null;
}

export interface SshForm {
  enabled?: boolean;
  host: string;
  port: string;
  user: string;
  auth: 'password' | 'key';
  keyPath: string;
  /** The SSH password, or the passphrase of the key. */
  password: string;
}

export interface ConnectionForm {
  id?: string;
  name: string;
  type: string;
  host: string;
  port: string;
  database: string;
  username: string;
  password: string;
  savePassword: boolean;
  url: string;
  driver: DriverInfo | null;
  ssh: SshForm | null;
}

// ---- schema ------------------------------------------------------------------------------------------------------

export interface TreeColumn {
  name: string;
  type: string;
  primaryKey: boolean;
  notNull: boolean;
  autoIncrement: boolean;
}
export interface TreePartition {
  name: string;
  /** The partition this is a sub-partition of; null for a partition of the table. */
  parent: string | null;
  method: string | null;
  bound: string | null;
  rows: number | null;
  /** A table of its own (PostgreSQL): can be opened like one. */
  table: boolean;
}
export interface TreeTable {
  name: string;
  columns: TreeColumn[];
  partitions: TreePartition[];
}
export interface TreeGroup {
  title: string;
  items: string[];
}
export interface TreeContainer {
  name: string;
  kind: 'database' | 'schema';
  parent: string | null;
  tables: TreeTable[];
  groups: TreeGroup[];
}
export interface SchemaTree {
  connectionId: string;
  name: string;
  type: string;
  containers: TreeContainer[];
  current: string | null;
}

export interface ColumnDef {
  columnName?: string;
  name: string;
  type: string;
  primaryKey: boolean;
  notNull: boolean;
  unique: boolean;
  autoIncrement: boolean;
  defaultValue: string;
  /** The name the column had when the editor opened (empty for a new one), to detect renames. */
  original: string;
}

export interface ForeignKeyDef {
  constraintName: string;
  localColumn: string;
  referenceTable: string;
  referenceColumn: string;
  onDelete: string;
  onUpdate: string;
  referenceSchema?: string;
}

export interface TableDescription {
  dataTypes: string[];
  tables: string[];
  columns: { columnName: string; dataType: string; primaryKey: boolean; notNull: boolean; unique: boolean; autoIncrement: boolean; defaultValue: string | null }[];
  foreignKeys: ForeignKeyDef[];
}

export interface TableInfo {
  columns: TableDescription['columns'];
  foreignKeys: ForeignKeyDef[];
  indexes: { name: string; unique: boolean; primary: boolean; type: string | null; columns: string[] }[];
  sizeMb: number | null;
}

export interface ColumnDetails {
  columnName: string;
  tableName: string;
  schemaName: string;
  ordinalPosition: number;
  dataType: string;
  columnType: string;
  characterMaximumLength: number | null;
  numericPrecision: number | null;
  numericScale: number | null;
  collationName: string | null;
  isPrimaryKey: boolean;
  isNullable: boolean;
  isUnique: boolean;
  isAutoIncrement: boolean;
  columnDefault: string | null;
  columnComment: string | null;
  indexes: Record<string, string>[] | null;
  foreignKeyReferences: Record<string, string>[] | null;
  referencedByForeignKeys: Record<string, string>[] | null;
}

// ---- queries and grids -------------------------------------------------------------------------------------------

export interface GridColumn {
  label: string;
  name: string;
  typeName: string;
  sqlType: number;
  primaryKey: boolean;
  editable: boolean;
  numeric: boolean;
}
export interface GridRow {
  id: number;
  /** Cell texts; null is SQL NULL. */
  c: (string | null)[];
  added: boolean;
  /** Edited column indexes. */
  m: number[];
}
export interface Pending {
  updates: number;
  inserts: number;
  deletes: number;
}
export interface GridSnapshot {
  id: string;
  columns: GridColumn[];
  rows: GridRow[];
  editable: boolean;
  truncated: boolean;
  table: string | null;
  millis: number;
  pending: Pending;
  /** Set by the page while an agent's changes wait in this grid; `mixed` once the user has added their own. */
  agent?: { client: string; mixed: boolean };
  /** "redis" for the reply of a Redis command. */
  source?: string;
  /** The key an editable Redis result shows. */
  redisKey?: { arg: string; database: number; ttl: number; oneValue: boolean };
}
/** A binary cell as the value viewer shows it; absent parts are null or left out. */
export interface BinaryValue {
  format: string;
  text?: string | null;
  /** A data URL. */
  image?: string | null;
  hex: string;
  size: number;
  note?: string | null;
}

export interface GridPatch {
  rows: GridRow[];
  removed: number[];
  pending: Pending;
  focusRow: number;
}

/** How a result printed as text is drawn. */
export type TextStyle = 'mysql' | 'psql' | 'box';

export type QueryResultEvent =
  | { tabId: string; runId: string; index: number; sql: string; kind: 'grid'; grid: GridSnapshot }
  | { tabId: string; runId: string; index: number; sql: string; kind: 'count'; count: number; millis: number }
  | { tabId: string; runId: string; index: number; sql: string; kind: 'text'; text: string; millis: number }
  | { tabId: string; runId: string; index: number; sql: string; kind: 'error'; message: string; from: number; to: number };

export interface QueryFinishedEvent {
  tabId: string;
  runId: string;
  ok: boolean;
  millis: number;
  connectionId: string;
  schema: string | null;
  databasesChanged: boolean;
  structureChanged: boolean;
  /** The tab's commit mode and how many statements wait for a commit, after the script. */
  manual: boolean;
  pending: number;
  /** The database committed by itself (a DDL statement on MySQL or MariaDB). */
  implicitCommit: boolean;
  /** The connection was lost and the open transaction was rolled back. */
  lostTransaction: boolean;
}

export interface TxState {
  tabId: string;
  manual: boolean;
  pending: number;
}

export interface OpenedFile {
  path?: string;
  name?: string;
  text?: string;
  cancelled?: boolean;
}

export interface RecentFile {
  path: string;
  name: string;
  connectionId: string | null;
  lastOpened: number;
}

export interface DiagramData {
  tables: { name: string; columns: { name: string; type: string; primaryKey: boolean; notNull: boolean }[] }[];
  relations: { name: string; from: string; fromColumns: string[]; to: string; toColumns: string[]; onDelete: string; onUpdate: string }[];
  /** Foreign keys that point at a table outside this database/schema (so there is no card to draw them to). */
  outside: { from: string; fromColumns: string[]; to: string }[];
}

export interface MonitorChartDef {
  id: string;
  title: string;
  /** "" (a count), "/s", "B/s" or "s". */
  unit: string;
  /** The section of the overview it is shown in. */
  group?: string | null;
}

export interface MonitorMetric {
  key: string;
  label: string;
  /** The chart it is drawn on; null when it is only a number. */
  chart: string | null;
  kind: 'GAUGE' | 'RATE';
  headline: boolean;
  unit: string;
  /** The section its number belongs to when it is not on a chart. */
  group?: string | null;
}

export interface MonitorOpen {
  supported: boolean;
  reason?: string;
  charts?: MonitorChartDef[];
  metrics?: MonitorMetric[];
}

export interface MonitorTable {
  columns: string[];
  rows: (string | null)[][];
  /** Why there is nothing to show (the server's own message, for example a missing privilege). */
  note: string | null;
}

export interface MonitorSample {
  values: Record<string, number>;
  sessions?: MonitorTable;
  locks?: MonitorTable;
}

export interface StatementRange {
  text: string;
  from: number;
  to: number;
}

export interface TableDraft {
  connectionId: string;
  container: string;
  table: string;
  originalTable?: string;
  columns: { name: string; type: string; primaryKey: boolean; notNull: boolean; unique: boolean; autoIncrement: boolean; defaultValue: string }[];
  foreignKeys: ForeignKeyDef[];
  renames: Record<string, string>;
}

// ---- remembered tabs ---------------------------------------------------------------------------------------------

export interface SavedTab {
  connectionId: string;
  title: string;
  text: string;
  /** What counts as saved; null or absent when it equals `text`. */
  savedText?: string | null;
  path?: string | null;
}

export interface SavedTabs {
  tabs: SavedTab[];
  /** The position of the tab in front, -1 when there is none. */
  active: number;
}

// ---- generating rows ------------------------------------------------------------------------------------------------

export interface GenRule {
  kind: string;
  /** The settings of that kind, all as text. */
  options: Record<string, string>;
  /** Share of rows left NULL, 0 to 100. */
  nullPercent: number;
}

export interface GenColumn {
  name: string;
  type: string;
  primaryKey: boolean;
  unique: boolean;
  notNull: boolean;
  /** "table.column" for a foreign key column. */
  references?: string;
  /** The generator kinds that make sense for this column. */
  kinds: string[];
  rule: GenRule;
}

export interface GenPreview {
  columns: string[];
  rows: (string | null)[][];
  bytesPerRow: number;
}

export interface GenRequest {
  connectionId: string;
  container: string;
  table: string;
  rows: number;
  batch: number;
  seed: number;
  rules: Record<string, GenRule>;
}

export interface GenFinished {
  jobId: string;
  status: 'done' | 'stopped' | 'failed';
  inserted: number;
  millis: number;
  error?: string;
  /** Rows in the table now (absent when the run failed before it could count them). */
  rowCount?: number;
  /** Whether the table's statistics were refreshed. */
  statistics?: boolean;
  sizeMb?: number;
  /** The added rows, when a growing key tells them apart. */
  range?: { column: string; from?: string; upTo: string };
}

// ---- execution plans ------------------------------------------------------------------------------------------------

export interface PlanNode {
  op: string;
  relation?: string;
  detail?: string;
  /** Cumulative: this step and everything below it. */
  cost?: number;
  rows?: number;
  actualRows?: number;
  /** Wall time including the children, in ms. */
  actualMs?: number;
  loops?: number;
  attrs: Record<string, string>;
  children: PlanNode[];
}

export interface Plan {
  engine: string;
  sql: string;
  analyzed: boolean;
  canAnalyze: boolean;
  roots: PlanNode[];
  raw?: string;
  planningMs?: number;
  executionMs?: number;
}

/** An agent program found on this computer that QueryExe can add itself to. */
export interface AgentTool {
  id: string; name: string; removable: boolean;
  /** `outdated`: it has a QueryExe entry that starts another copy. */
  state: 'added' | 'outdated' | 'missing';
}

/** One thing an agent is doing or has done. */
export interface AgentStep {
  client: string; tool: string; connection?: string; outcome?: string;
}

/** What the user allows AI agents, who is connected and what they did. */
export interface AgentStatus {
  enabled: boolean;
  running: boolean;
  /** Java leaves out what is null: these may be absent. */
  problem?: string;
  /** What an MCP client starts to reach this QueryExe. */
  command: string[];
  clients: { name: string; version: string; since: number }[];
  connections: { id: string; name: string; type: string; available: boolean; runsSql: boolean; access: AgentAccess }[];
  activity: AgentActivityEntry[];
}

/** `ask`: the agent may also propose changes, each of which the user allows or rejects. */
export type AgentAccess = 'off' | 'read' | 'ask';

export interface AgentActivityEntry {
  time: number; client: string; tool: string; connection?: string; sql?: string;
  /** Rows the agent was given; `changed`: rows a statement the user allowed touched. */
  rows?: number; changed?: number; millis: number; outcome: string; error?: string;
}

/** Something an agent's call needs from the window. */
export interface AgentRequest {
  id: number; action: string; args: Record<string, any>;
}

// ---- terminals ------------------------------------------------------------------------------------------------------

export interface TerminalProgram {
  name: string;
  /** Null when it was not found. */
  path: string | null;
  /** True when the user pointed at it by hand. */
  chosen: boolean;
}

export interface TerminalInfo {
  programs: TerminalProgram[];
  directory: string | null;
}

export const api = {
  terminalInfo: () => call<TerminalInfo>('terminal.info'),
  openClientTerminal: (connectionId: string) => call<{ missing?: string }>('terminal.openClient', { connectionId }),
  openSshTerminal: (connectionId: string) => call<{ missing?: string }>('terminal.openSsh', { connectionId }),
  openAgentTerminal: () => call<{ disabled: boolean }>('terminal.openAgent'),
  terminalCommandLine: (connectionId: string) => call<{ line: string }>('terminal.commandLine', { connectionId }),
  busyTerminals: () => call<{ names: string[] }>('terminal.busy'),
  terminalStatement: (connectionId: string, text: string, caret: number) => call<{ text: string }>('terminal.statement', { connectionId, text, caret }),
  chooseTerminalProgram: (name: string) => call<TerminalInfo>('terminal.chooseProgram', { name }),
  resetTerminalProgram: (name: string) => call<TerminalInfo>('terminal.resetProgram', { name }),
  chooseTerminalDirectory: () => call<TerminalInfo>('terminal.chooseDirectory'),
  resetTerminalDirectory: () => call<TerminalInfo>('terminal.resetDirectory'),

  agentStatus: () => call<AgentStatus>('agents.status'),
  agentSetEnabled: (enabled: boolean) => call<AgentStatus>('agents.setEnabled', { enabled }),
  agentSetAccess: (id: string, access: AgentAccess) => call<AgentStatus>('agents.setAccess', { id, access }),
  agentDisconnect: () => call<AgentStatus>('agents.disconnect'),
  agentTools: () => call<{ tools: AgentTool[] }>('agents.tools'),
  agentAddTool: (id: string) => call<{ tools: AgentTool[] }>('agents.addTool', { id }),
  agentRemoveTool: (id: string) => call<{ tools: AgentTool[] }>('agents.removeTool', { id }),
  agentTakeRequests: () => call<{ requests: AgentRequest[] }>('agents.takeRequests'),
  agentReply: (id: number, result: unknown, error?: string) => call<{ ok: boolean }>('agents.reply', { id, result, error }),
  agentClearActivity: () => call<AgentStatus>('agents.clearActivity'),
  gridPendingSql: (gridId: string) => call<{ sql: string }>('grid.pendingSql', { gridId }),
  setBusy: (busy: boolean) => call<{ ok: boolean }>('window.setBusy', { busy }),
  appInfo: () => call<{ version: string; os: string; java: string; jolt: string }>('app.info'),
  updateStatus: () => call<{ supported: boolean; reason?: string; version?: string; lastChecked?: number; downloaded?: string }>('update.status'),
  updateCheck: () => call<{ available?: boolean; version?: string; size?: number; downloaded?: boolean }>('update.check', {}, { timeout: 60_000 }),
  updateNotes: (refresh: boolean) => call<{ releases: { version: string; date: string; body: string; url: string }[] }>('update.notes', { refresh }),
  updateDownload: () => call<{ version: string }>('update.download', {}, { timeout: 3_600_000 }),
  updateRestart: () => call<{ ok: boolean }>('update.restart'),
  windowReady: () => call<{ ok: boolean }>('window.ready'),
  setTheme: (theme: Record<string, unknown>) => call<{ ok: boolean }>('window.setTheme', theme),
  setUi: (key: string, value: string | number | boolean) => call<{ ok: boolean }>('settings.setUi', { key, value }),
  readClipboardText: () => call<{ text: string }>('clipboard.readText').then((r) => r.text),
  openExternal: (url: string) => call<{ ok: boolean }>('app.openExternal', { url }),

  types: () => call<EngineType[]>('connections.types'),
  connections: () => call<ConnectionInfo[]>('connections.list'),
  connectionStatus: () => call<{ id: string; alive: boolean; sessions: number }[]>('connections.status'),
  connection: (id: string) => call<ConnectionInfo & { password: string }>('connections.get', { id }),
  exportConnections: (passwords: boolean, passphrase: string) =>
    call<{ path?: string; count?: number; cancelled?: boolean }>('connections.export', { passwords, passphrase }),
  importConnections: (passphrase: string) =>
    call<{ count?: number; skipped?: number; secretsNotStored?: number; cancelled?: boolean }>('connections.import', { passphrase }),
  saveConnection: (form: ConnectionForm) => call<{ id: string; warning?: string }>('connections.save', { ...form }),
  testConnection: (form: ConnectionForm) => call<{ ok: boolean }>('connections.test', { ...form }),
  deleteConnection: (id: string) => call<{ ok: boolean }>('connections.delete', { id }),
  cloneConnection: (id: string, name: string) => call<{ id: string }>('connections.clone', { id, name }),
  setConnectionFolder: (id: string, folder: string) => call<{ ok: boolean }>('connections.setFolder', { id, folder }),
  setConnectionPinned: (id: string, pinned: boolean) => call<{ ok: boolean }>('connections.setPinned', { id, pinned }),
  folders: () => call<{ folders: string[]; collapsed: string[]; colors: Record<string, string>; order: string[]; folderOrder: string[] }>('connections.folders'),
  setOrder: (order: string[], folderOrder: string[]) => call<{ ok: boolean }>('connections.setOrder', { order, folderOrder }),
  setFolders: (folders: string[], collapsed: string[], colors: Record<string, string>) => call<{ ok: boolean }>('connections.setFolders', { folders, collapsed, colors }),
  renameFolder: (from: string, to: string) => call<{ ok: boolean }>('connections.renameFolder', { from, to }),
  connect: (id: string, password?: string, remember?: boolean) =>
    call<{ needsPassword?: boolean; ok?: boolean; warning?: string }>('connections.connect', password === undefined ? { id } : { id, password, remember: !!remember }),
  disconnect: (id: string) => call<{ ok: boolean }>('connections.disconnect', { id }),
  reconnect: (id: string) => call<{ ok: boolean }>('connections.reconnect', { id }),
  drivers: (type: string) => call<DriverInfo[]>('drivers.list', { type }),
  downloadDriver: (driver: DriverInfo) => call<{ ok: boolean }>('drivers.download', { ...driver }),

  redisDatabases: (connectionId: string) => call<{ databases: RedisDatabase[]; current: number }>('redis.databases', { connectionId }),
  redisKeys: (connectionId: string, database: number, cursor: string, match = '') =>
    call<{ keys: RedisKey[]; cursor: string; total: number }>('redis.keys', { connectionId, database, cursor, match }),

  /** `seconds` -1 removes the expiry. */
  redisExpire: (connectionId: string, database: number, key: string, seconds: number) =>
    call<{ ok: boolean }>('redis.expire', { connectionId, database, key, seconds: String(seconds) }),
  redisRename: (connectionId: string, database: number, key: string, to: string) => call<{ arg: string }>('redis.rename', { connectionId, database, key, to }),
  redisDelete: (connectionId: string, database: number, key: string) => call<{ ok: boolean }>('redis.delete', { connectionId, database, key }),

  loadSchema: (connectionId: string) => call<SchemaTree>('schema.load', { connectionId }),
  reloadContainer: (connectionId: string, container: string) => call<TreeContainer>('schema.reload', { connectionId, container }),
  currentContainer: (connectionId: string) => call<{ container: string | null }>('schema.current', { connectionId }),
  useContainer: (connectionId: string, container: string) => call<{ ok: boolean }>('schema.use', { connectionId, container }),
  script: (connectionId: string, container: string, table: string, kind: 'select' | 'create' | 'insert') =>
    call<{ sql: string }>('schema.script', { connectionId, container, table, kind }),
  tableInfo: (connectionId: string, container: string, table: string) => call<TableInfo>('schema.tableInfo', { connectionId, container, table }),
  monitorOpen: (connectionId: string) => call<MonitorOpen>('monitor.open', { connectionId }),
  monitorSample: (connectionId: string, tables: boolean) => call<MonitorSample>('monitor.sample', { connectionId, tables }),
  monitorClose: (connectionId: string) => call<{ ok: boolean }>('monitor.close', { connectionId }),
  diagram: (connectionId: string, container: string) => call<DiagramData>('schema.diagram', { connectionId, container }),
  /** `content` is the SVG text, or the PNG as base64. */
  saveDiagram: (format: 'png' | 'svg', name: string, content: string) =>
    call<{ path?: string; cancelled?: boolean }>('diagram.save', { format, name, content }),
  columnInfo: (connectionId: string, container: string, table: string, column: string) =>
    call<ColumnDetails>('schema.columnInfo', { connectionId, container, table, column }),
  createContainer: (connectionId: string, name: string) => call<{ ok: boolean }>('schema.createContainer', { connectionId, name }),
  dropContainer: (connectionId: string, name: string) => call<{ ok: boolean }>('schema.dropContainer', { connectionId, name }),
  dropTable: (connectionId: string, container: string, table: string) => call<{ ok: boolean }>('schema.dropTable', { connectionId, container, table }),
  describeTable: (connectionId: string, container: string, table: string) =>
    call<TableDescription>('table.describe', { connectionId, container, table }),
  previewTable: (draft: TableDraft) => call<{ sql: string }>('table.preview', { ...draft }),
  executeScript: (connectionId: string, sql: string) => call<{ ok: boolean }>('table.execute', { connectionId, sql }),
  formatSql: (connectionId: string, sql: string) => call<{ sql: string }>('sql.format', { connectionId, sql }),
  splitSql: (connectionId: string, text: string) => call<StatementRange[]>('sql.split', { connectionId, text }),

  run: (p: { tabId: string; connectionId: string; text: string; mode: 'all' | 'selection' | 'statement'; caret?: number; offset?: number }) =>
    call<{ runId: string; count: number }>('query.run', p),
  explain: (p: { tabId: string; connectionId: string; text: string; mode: 'all' | 'selection' | 'statement'; caret?: number; offset?: number; analyze: boolean }) =>
    call<Plan>('query.explain', p),
  setTransactionMode: (p: { tabId: string; connectionId: string; manual: boolean; pending?: 'commit' | 'rollback' }) =>
    call<TxState>('query.setTransactionMode', { pending: '', ...p }),
  commit: (tabId: string, connectionId: string) => call<TxState>('query.commit', { tabId, connectionId }),
  rollback: (tabId: string, connectionId: string) => call<TxState>('query.rollback', { tabId, connectionId }),
  cancel: (tabId: string) => call<{ ok: boolean }>('query.cancel', { tabId }),
  closeTab: (tabId: string) => call<{ ok: boolean }>('query.closeTab', { tabId }),

  gridEdit: (gridId: string, row: number, column: number, value: string | null) => call<GridPatch>('grid.edit', { gridId, row, column, value }),
  gridCell: (gridId: string, row: number, column: number) => call<{ text: string | null; binary?: BinaryValue }>('grid.cell', { gridId, row, column }),
  gridAddRow: (gridId: string) => call<GridPatch>('grid.addRow', { gridId }),
  gridDuplicateRow: (gridId: string, row: number) => call<GridPatch>('grid.duplicateRow', { gridId, row }),
  gridDeleteRows: (gridId: string, rows: number[]) => call<GridPatch>('grid.deleteRows', { gridId, rows }),
  gridRevert: (gridId: string) => call<GridSnapshot>('grid.revert', { gridId }),
  gridApply: (gridId: string) => call<GridSnapshot>('grid.apply', { gridId }),
  gridRowScript: (gridId: string, row: number) => call<{ sql: string }>('grid.rowScript', { gridId, row }),
  gridTextTable: (gridId: string, style: TextStyle, rows: number[]) => call<{ text: string }>('grid.textTable', { gridId, style, rows }),
  gridExport: (gridId: string, format: 'csv' | 'json' | 'xml', rows?: number[]) =>
    call<{ path?: string; cancelled?: boolean }>('grid.export', rows ? { gridId, format, rows } : { gridId, format }),
  gridCopy: (gridId: string, rows?: number[]) => call<{ text: string }>('grid.copy', rows ? { gridId, rows } : { gridId }),

  generateDescribe: (connectionId: string, container: string, table: string) =>
    call<{ rowCount: number; columns: GenColumn[] }>('generate.describe', { connectionId, container, table }),
  generatePreview: (request: GenRequest) => call<GenPreview>('generate.preview', { ...request }),
  generateTest: (request: GenRequest) => call<{ rows: number }>('generate.test', { ...request }),
  generateRun: (jobId: string, request: GenRequest) => call<{ ok: boolean }>('generate.run', { jobId, ...request }),
  generateCancel: (jobId: string) => call<{ ok: boolean }>('generate.cancel', { jobId }),
  generateRemoveRows: (jobId: string) => call<{ deleted: number }>('generate.removeRows', { jobId }),
  generateForget: (jobId: string) => call<{ ok: boolean }>('generate.forget', { jobId }),

  loadTabs: () => call<SavedTabs>('tabs.load'),
  saveTabs: (tabs: SavedTabs) => call<{ ok: boolean }>('tabs.save', { ...tabs }),

  openFile: (connectionId?: string) => call<OpenedFile>('file.open', { connectionId: connectionId ?? '' }),
  openPath: (path: string, connectionId?: string) => call<OpenedFile>('file.openPath', { path, connectionId: connectionId ?? '' }),
  saveFile: (p: { path?: string; text: string; name?: string; saveAs?: boolean; connectionId?: string }) =>
    call<{ path?: string; name?: string; cancelled?: boolean }>('file.save', p),
  pickKey: () => call<{ path?: string; cancelled?: boolean }>('file.pickKey'),
  pickDatabase: (type: string) => call<{ path?: string; cancelled?: boolean }>('file.pickDatabase', { type }),
  recentFiles: () => call<RecentFile[]>('file.recent'),
  removeRecent: (path: string) => call<{ ok: boolean }>('file.recentRemove', { path }),
  clearRecent: () => call<{ ok: boolean }>('file.recentClear'),
};

export const events = {
  onAgentsChanged: (cb: () => void) => onEvent('agents.changed', cb),
  onAgentProgress: (cb: (now: { running?: AgentStep; finished?: AgentStep }) => void) => onEvent('agents.progress', cb),
  onConnectionsChanged: (cb: () => void) => onEvent('connections.changed', cb),
  onAgentRequest: (cb: () => void) => onEvent('agents.request', cb),
  onAgentCancel: (cb: (e: { id: number }) => void) => onEvent('agents.cancel', cb),
  onResult: (cb: (e: QueryResultEvent) => void) => onEvent<QueryResultEvent>('query.result', cb),
  onFinished: (cb: (e: QueryFinishedEvent) => void) => onEvent<QueryFinishedEvent>('query.finished', cb),
  onTransaction: (cb: (e: TxState) => void) => onEvent<TxState>('query.transaction', cb),
  onGenerateProgress: (cb: (e: { jobId: string; inserted: number; millis: number }) => void) => onEvent('generate.progress', cb),
  onGenerateFinished: (cb: (e: GenFinished) => void) => onEvent<GenFinished>('generate.finished', cb),
  onFilesDropped: (cb: (e: { files: { path: string; name: string }[] }) => void) => onEvent('files.dropped', cb),
  onStarted: (cb: (e: { tabId: string; runId: string; count: number }) => void) => onEvent('query.started', cb),
};
