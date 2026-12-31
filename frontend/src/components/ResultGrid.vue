<script setup lang="ts">
import {
  mdiCheck, mdiCircleOffOutline, mdiContentCopy, mdiContentDuplicate, mdiDeleteOutline, mdiExport, mdiEyeOutline, mdiKeyVariant, mdiPencilOutline, mdiTimerOutline, mdiDeleteForeverOutline, mdiPlus, mdiUndo, mdiScriptTextOutline,
  mdiChevronRight, mdiLock, mdiSortAscending, mdiSortDescending, mdiArrowCollapseHorizontal, mdiCloseCircleOutline, mdiViewColumnOutline,
  mdiClose, mdiFilter, mdiFilterCheckOutline, mdiFilterMinusOutline, mdiFilterOutline, mdiFilterRemoveOutline, mdiMagnify, mdiSelectMultiple, mdiRobotOutline,
} from '@mdi/js';
import {
  ContextMenuContent, ContextMenuItem, ContextMenuPortal, ContextMenuRoot, ContextMenuSeparator, ContextMenuSub, ContextMenuSubContent, ContextMenuSubTrigger,
  ContextMenuTrigger, DropdownMenuContent, DropdownMenuItem, DropdownMenuPortal, DropdownMenuRoot, DropdownMenuTrigger, PopoverAnchor, PopoverContent,
  PopoverPortal, PopoverRoot,
} from 'reka-ui';
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue';
import { api, type GridRow, type GridSnapshot } from '../api';
import { compareDec, parseDec } from '../grid/decimal';
import { describe, DISPLAY_LIMIT, distinctValues, filterRows, kindOf, shownValue, textOrder, withValue, type ColumnFilter as Filter } from '../grid/filter';
import { viewOf } from '../grid/view';
import { app, applyPatch, dialogs, replaceGrid, type Session } from '../store';
import { deleteKey, expireKey, loadRedis, renameKey, ttlText } from '../redis/keys';
import { errorText, fail, toast } from '../ui';
import ColumnFilter from './ColumnFilter.vue';
import GridStatus from './GridStatus.vue';
import Icon from './Icon.vue';
import TextResult from './TextResult.vue';

const props = defineProps<{ grid: GridSnapshot }>();

const ROW_HEIGHT = 26;
const HEADER_HEIGHT = 30;
const GUTTER = 48;
const OVERSCAN = 8;
const FORMATS = ['csv', 'json', 'xml'] as const;

const scroller = ref<HTMLDivElement>();
const scrollTop = ref(0);
const viewHeight = ref(400);
const widths = ref<number[]>([]);
const selected = reactive(new Set<number>()); // row ids
const anchor = ref<number | null>(null); // row index
const selCols = reactive(new Set<number>()); // the columns picked by clicking their headers (every row's cell in them)
let colAnchor = -1;
const active = reactive({ row: -1, col: -1 });
const editing = ref<{ rowId: number; col: number; value: string; original: string | null } | null>(null);
const editInput = ref<HTMLInputElement[] | HTMLInputElement>();
const ctx = reactive({ row: -1, col: -1 });
const busy = ref(false);
const textResult = ref<InstanceType<typeof TextResult>>();

/** The other end of a block of cells (the active cell is the end that moves); null when no block is selected. */
const corner = ref<{ row: number; col: number } | null>(null);
const menuKind = ref<'cell' | 'header'>('cell');
const headerCol = ref(-1);

// Filtering and ordering are done here on the rows already loaded (at most the row limit), so they never re-run the query.
const view = viewOf(props.grid);
const filtered = computed(() => filterRows(props.grid.rows, props.grid.columns, view.filters, view.search));
const isFiltered = computed(() => view.search !== '' || Object.keys(view.filters).length > 0);

const rows = computed(() => {
  const source = filtered.value;
  const s = view.sort;
  if (!s) return source;
  const numeric = props.grid.columns[s.col]?.numeric;
  const sign = s.dir === 'asc' ? 1 : -1;
  // numbers are compared exactly: as doubles, neighbouring BIGINT keys would tie
  const keyed = source.map((row) => {
    const v = row.c[s.col];
    return { row, v, n: numeric && v !== null ? parseDec(v) : null };
  });
  keyed.sort((x, y) => {
    if (x.v === y.v) return 0;
    if (x.v === null) return 1; // NULLs always last
    if (y.v === null) return -1;
    const r = x.n && y.n ? compareDec(x.n, y.n) : textOrder.compare(x.v, y.v);
    return r * sign;
  });
  return keyed.map((k) => k.row);
});
const columns = computed(() => props.grid.columns);
const totalWidth = computed(() => GUTTER + widths.value.reduce((a, b) => a + b, 0));
const start = computed(() => Math.max(0, Math.floor(scrollTop.value / ROW_HEIGHT) - OVERSCAN));
const end = computed(() => Math.min(rows.value.length, Math.ceil((scrollTop.value + viewHeight.value) / ROW_HEIGHT) + OVERSCAN));
const visible = computed(() => rows.value.slice(start.value, end.value));
const pending = computed(() => props.grid.pending);
const hasPending = computed(() => pending.value.updates + pending.value.inserts + pending.value.deletes > 0);

function initialWidths(): number[] {
  return props.grid.columns.map((column, i) => {
    let longest = Math.max(column.label.length + column.typeName.length * 0.8 + (column.primaryKey ? 3 : 1), 6);
    for (const row of props.grid.rows.slice(0, 60)) {
      const value = row.c[i];
      longest = Math.max(longest, value === null ? 4 : Math.min(value.length, 60));
    }
    return Math.round(Math.min(Math.max(longest * 7.6 + 48, 90), 380));
  });
}

watch(() => props.grid.id, () => {
  widths.value = initialWidths();
  selected.clear();
  selCols.clear();
  corner.value = null;
  Object.assign(active, { row: -1, col: -1 });
  editing.value = null;
  if (scroller.value) scroller.value.scrollTop = 0;
}, { immediate: true });

let observer: ResizeObserver | null = null;
onMounted(() => {
  if (!scroller.value) return;
  viewHeight.value = scroller.value.clientHeight;
  observer = new ResizeObserver(() => (viewHeight.value = scroller.value?.clientHeight ?? 400));
  observer.observe(scroller.value);
});
onBeforeUnmount(() => {
  observer?.disconnect();
  stopDrag();
});

function onScroll(): void {
  scrollTop.value = scroller.value?.scrollTop ?? 0;
}

// ---- column resizing ----------------------------------------------------------------------------------------------

function startResize(event: MouseEvent, index: number): void {
  event.preventDefault();
  event.stopPropagation();
  const startX = event.clientX;
  const startWidth = widths.value[index];
  const move = (e: MouseEvent): void => {
    widths.value[index] = Math.max(48, startWidth + e.clientX - startX);
  };
  const up = (): void => {
    window.removeEventListener('mousemove', move);
    window.removeEventListener('mouseup', up);
  };
  window.addEventListener('mousemove', move);
  window.addEventListener('mouseup', up);
}

function autoSize(index: number): void {
  let longest = columns.value[index].label.length + 5;
  for (const row of rows.value.slice(0, 500)) {
    const value = row.c[index];
    longest = Math.max(longest, value === null ? 4 : Math.min(value.length, 80));
  }
  widths.value[index] = Math.round(Math.min(Math.max(longest * 7.6 + 28, 60), 600));
}

// ---- selection ----------------------------------------------------------------------------------------------------

function selectRow(index: number, event: MouseEvent | KeyboardEvent): void {
  const row = rows.value[index];
  if (!row) return;
  if (event.shiftKey && anchor.value !== null) {
    selected.clear();
    const [a, b] = [Math.min(anchor.value, index), Math.max(anchor.value, index)];
    for (let i = a; i <= b; i++) selected.add(rows.value[i].id);
  } else if (event.ctrlKey || event.metaKey) {
    if (selected.has(row.id)) selected.delete(row.id);
    else selected.add(row.id);
    anchor.value = index;
  } else {
    selected.clear();
    selected.add(row.id);
    anchor.value = index;
  }
}

/** A click on a column header selects the whole column (the rows' own selection is dropped). */
function clickHeader(col: number, event?: MouseEvent): void {
  if (editing.value) void commitEdit();
  corner.value = null;
  selected.clear();
  anchor.value = null;
  if (event?.shiftKey && colAnchor >= 0) {
    selCols.clear();
    for (let i = Math.min(colAnchor, col); i <= Math.max(colAnchor, col); i++) selCols.add(i);
  } else if (event && (event.ctrlKey || event.metaKey)) {
    if (selCols.has(col)) selCols.delete(col);
    else selCols.add(col);
    colAnchor = col;
  } else {
    selCols.clear();
    selCols.add(col);
    colAnchor = col;
  }
  active.col = col;
  if (active.row < 0 && rows.value.length > 0) active.row = 0;
  scroller.value?.focus();
}

/** A field is focused (a row is selected through its number); dragging or Shift+click selects a block of cells. */
function clickCell(index: number, col: number, event: MouseEvent): void {
  if (editing.value) return;
  if (!event.shiftKey || active.row < 0 || active.col < 0) corner.value = null;
  else corner.value ??= { row: active.row, col: active.col };
  selCols.clear();
  active.row = index;
  active.col = col;
  selected.clear();
  anchor.value = index;
  scroller.value?.focus();
  startDrag(event);
}

let stopDrag = (): void => {};

/** Follows the mouse while its button is down, scrolling when it goes past an edge of the grid. */
function startDrag(down: MouseEvent): void {
  stopDrag();
  const origin = { row: active.row, col: active.col };
  let pointer = down;
  let moved = false;
  let frame = 0;
  const extend = (): void => {
    const el = scroller.value;
    if (!el || !moved) return;
    const box = el.getBoundingClientRect();
    const past = (low: number, high: number, at: number): number => (at < low ? -Math.min(40, (low - at) / 2 + 4) : at > high ? Math.min(40, (at - high) / 2 + 4) : 0);
    el.scrollTop += past(box.top + HEADER_HEIGHT, box.top + el.clientHeight - 6, pointer.clientY);
    el.scrollLeft += past(box.left + GUTTER, box.left + el.clientWidth - 6, pointer.clientX);
    const hit = cellAt(el, box, pointer);
    if (hit && (hit.row !== active.row || hit.col !== active.col)) {
      corner.value ??= origin;
      Object.assign(active, hit);
    }
  };
  // every frame, not only when the mouse moves: holding it still past an edge keeps scrolling
  const tick = (): void => {
    extend();
    frame = requestAnimationFrame(tick);
  };
  const follow = (e: MouseEvent): void => {
    if ((e.buttons & 1) === 0) return stopDrag(); // released outside the window
    pointer = e;
    moved ||= Math.abs(e.clientX - down.clientX) + Math.abs(e.clientY - down.clientY) > 3;
  };
  // the button may come up before the next frame: the last position still counts
  const release = (): void => {
    extend();
    stopDrag();
  };
  stopDrag = () => {
    cancelAnimationFrame(frame);
    window.removeEventListener('mousemove', follow);
    window.removeEventListener('mouseup', release);
    stopDrag = () => {};
  };
  window.addEventListener('mousemove', follow);
  window.addEventListener('mouseup', release);
  frame = requestAnimationFrame(tick);
}

/** The cell under the pointer, or the nearest one inside the visible area. */
function cellAt(el: HTMLElement, box: DOMRect, pointer: MouseEvent): { row: number; col: number } | null {
  if (rows.value.length === 0) return null;
  const x = Math.min(Math.max(pointer.clientX - box.left, GUTTER + 1), el.clientWidth - 1) + el.scrollLeft - GUTTER;
  const y = Math.min(Math.max(pointer.clientY - box.top, HEADER_HEIGHT + 1), el.clientHeight - 1) + el.scrollTop - HEADER_HEIGHT;
  let col = 0;
  for (let right = widths.value[0]; right < x && col < widths.value.length - 1; right += widths.value[++col]);
  return { row: Math.min(Math.max(Math.floor(y / ROW_HEIGHT), 0), rows.value.length - 1), col };
}

function clickGutter(index: number, event: MouseEvent): void {
  if (editing.value) void commitEdit();
  corner.value = null;
  selCols.clear();
  active.row = index;
  if (active.col < 0) active.col = 0;
  selectRow(index, event);
  scroller.value?.focus();
}

const selectedRows = computed(() => (selected.size === 0 ? [] : rows.value.filter((r) => selected.has(r.id))));
const selectedIds = (): number[] => selectedRows.value.map((r) => r.id);

const range = computed(() => {
  const from = corner.value;
  const last = rows.value.length - 1;
  if (!from || active.row < 0 || active.col < 0 || last < 0) return null;
  return {
    top: Math.min(from.row, active.row, last), bottom: Math.min(Math.max(from.row, active.row), last),
    left: Math.min(from.col, active.col), right: Math.max(from.col, active.col),
  };
});
const inRange = (row: number, col: number): boolean => {
  const g = range.value;
  return !!g && row >= g.top && row <= g.bottom && col >= g.left && col <= g.right;
};

/** The selected whole columns or block of cells: what the aggregates are about. */
const cells = computed<{ rows: GridRow[]; cols: number[] } | null>(() => {
  if (selCols.size > 0) return { rows: rows.value, cols: [...selCols].sort((a, b) => a - b) };
  const g = range.value;
  if (!g) return null;
  return { rows: rows.value.slice(g.top, g.bottom + 1), cols: Array.from({ length: g.right - g.left + 1 }, (_, i) => g.left + i) };
});

function clearSelection(): void {
  selected.clear();
  selCols.clear();
  corner.value = null;
}

/** Every row in view: with a filter on, the hidden ones stay out. */
function selectAll(): void {
  clearSelection();
  rows.value.forEach((r) => selected.add(r.id));
}

const allSelected = computed(() => rows.value.length > 0 && selectedRows.value.length === rows.value.length);

/** The corner cell (#) selects everything, and clears the selection when everything already is. */
function clickCorner(): void {
  if (editing.value) void commitEdit();
  if (allSelected.value) {
    clearSelection();
    Object.assign(active, { row: -1, col: -1 });
  } else {
    selectAll();
  }
  anchor.value = null;
  scroller.value?.focus();
}

function ensureVisible(index: number, col: number): void {
  const el = scroller.value;
  if (!el) return;
  const top = index * ROW_HEIGHT;
  if (top < el.scrollTop) el.scrollTop = top;
  else if (top + ROW_HEIGHT > el.scrollTop + el.clientHeight - HEADER_HEIGHT) el.scrollTop = top + ROW_HEIGHT - el.clientHeight + HEADER_HEIGHT;
  ensureColumnVisible(col);
}

function ensureColumnVisible(col: number): void {
  const el = scroller.value;
  if (!el) return;
  const left = GUTTER + widths.value.slice(0, col).reduce((a, b) => a + b, 0);
  const right = left + (widths.value[col] ?? 0);
  if (left - GUTTER < el.scrollLeft) el.scrollLeft = Math.max(0, left - GUTTER);
  else if (right > el.scrollLeft + el.clientWidth) el.scrollLeft = right - el.clientWidth;
}

function move(dRow: number, dCol: number, event: KeyboardEvent): void {
  if (rows.value.length === 0) return;
  const row = Math.min(Math.max((active.row < 0 ? 0 : active.row) + dRow, 0), rows.value.length - 1);
  const col = Math.min(Math.max((active.col < 0 ? 0 : active.col) + dCol, 0), columns.value.length - 1);
  // with Shift the block grows from where it started
  if (!event.shiftKey || active.row < 0 || active.col < 0) corner.value = null;
  else corner.value ??= { row: active.row, col: active.col };
  active.row = row;
  active.col = col;
  selCols.clear();
  if (dRow !== 0 || corner.value) {
    selected.clear();
    anchor.value = row;
  }
  ensureVisible(row, col);
}

// ---- editing ------------------------------------------------------------------------------------------------------

const canEdit = (col: number): boolean => props.grid.editable && !!columns.value[col]?.editable;

async function startEdit(index: number, col: number): Promise<void> {
  const row = rows.value[index];
  if (!row) return;
  if (!canEdit(col)) {
    if (!props.grid.editable) toast('info', 'Read-only result', props.grid.source === 'redis' ? 'Open the key itself (HGETALL, LRANGE, GET…) to edit it.' : props.grid.table ? 'This table has no primary key to identify rows by.' : 'Only a result from a single table with a primary key can be edited.');
    return;
  }
  const value = row.c[col];
  // a one-line input would drop line breaks and cannot hold a long value: those are edited in the value viewer
  if (value !== null && (value.length >= 2000 || /[\r\n]/.test(value))) {
    await openValue(index, col);
    return;
  }
  active.row = index;
  active.col = col;
  corner.value = null;
  editing.value = { rowId: row.id, col, value: value ?? '', original: value };
  await nextTick();
  const input = Array.isArray(editInput.value) ? editInput.value[0] : editInput.value;
  input?.focus();
  input?.select();
}

async function commitEdit(next?: 'down' | 'right'): Promise<void> {
  const e = editing.value;
  if (!e) return;
  editing.value = null;
  const changed = e.value !== (e.original ?? '') || (e.original === null && e.value !== '');
  scroller.value?.focus();
  if (changed) await sendEdit(e.rowId, e.col, e.value);
  if (next === 'down') move(1, 0, new KeyboardEvent('keydown'));
  if (next === 'right') move(0, 1, new KeyboardEvent('keydown'));
}

function cancelEdit(): void {
  editing.value = null;
  scroller.value?.focus();
}

async function sendEdit(rowId: number, col: number, value: string | null): Promise<void> {
  try {
    applyPatch(props.grid, await api.gridEdit(props.grid.id, rowId, col, value));
  } catch (e) {
    fail('Could not change the value', e);
  }
}

async function setNull(): Promise<void> {
  const row = rows.value[ctx.row];
  if (row && canEdit(ctx.col)) await sendEdit(row.id, ctx.col, null);
}

async function addRow(): Promise<void> {
  try {
    const patch = await api.gridAddRow(props.grid.id);
    applyPatch(props.grid, patch);
    const index = rows.value.findIndex((r) => r.id === patch.focusRow);
    clearSelection();
    selected.add(patch.focusRow);
    active.row = index;
    active.col = Math.max(0, columns.value.findIndex((c) => c.editable));
    await nextTick();
    ensureVisible(index, active.col);
  } catch (e) {
    fail('Could not add a row', e);
  }
}

async function duplicateRow(): Promise<void> {
  const row = rows.value[ctx.row >= 0 ? ctx.row : active.row];
  if (!row) return;
  try {
    const patch = await api.gridDuplicateRow(props.grid.id, row.id);
    applyPatch(props.grid, patch);
    clearSelection();
    selected.add(patch.focusRow);
  } catch (e) {
    fail('Could not duplicate the row', e);
  }
}

async function deleteRows(ids: number[]): Promise<void> {
  if (ids.length === 0 || !props.grid.editable || props.grid.redisKey?.oneValue) return;
  try {
    applyPatch(props.grid, await api.gridDeleteRows(props.grid.id, ids));
    clearSelection();
    active.row = Math.min(active.row, rows.value.length - 1);
  } catch (e) {
    fail('Could not delete', e);
  }
}

/** What Apply would run, for a user who wants to read it before pressing it. */
async function showPendingSql(): Promise<void> {
  try {
    const { sql } = await api.gridPendingSql(props.grid.id);
    dialogs.script = { title: 'What Apply changes would run', sql };
  } catch (e) {
    fail('Could not show the SQL', e);
  }
}

async function revert(): Promise<void> {
  try {
    replaceGrid(props.grid, await api.gridRevert(props.grid.id));
    clearSelection();
  } catch (e) {
    fail('Could not revert', e);
  }
}

async function apply(): Promise<void> {
  busy.value = true;
  const wasEmpty = props.grid.rows.every((r) => r.added);
  try {
    replaceGrid(props.grid, await api.gridApply(props.grid.id));
    clearSelection();
    toast('ok', 'Changes applied');
    // a key was created or emptied (which removes it): the tree has to read the keys again
    const session = ownerSession();
    if (session?.redis && (wasEmpty || props.grid.rows.length === 0)) void loadRedis(session);
  } catch (e) {
    toast('error', 'Could not apply the changes — nothing was changed', errorText(e));
  } finally {
    busy.value = false;
  }
}

// ---- the key of a Redis result ------------------------------------------------------------------------------------

/** The connection of the tab showing this result, while it is open. */
function ownerSession(): Session | undefined {
  const tab = app.tabs.find((t) => t.items.some((i) => i.kind === 'grid' && i.grid.id === props.grid.id));
  return tab ? app.sessions[tab.connectionId] : undefined;
}

type KeyAction = (session: Session, database: number, arg: string, ttl: number) => unknown;

function onKeyOfResult(action: KeyAction): void {
  const session = ownerSession();
  const key = props.grid.redisKey;
  if (session && key) void action(session, key.database, key.arg, key.ttl);
}

// ---- copy / export ------------------------------------------------------------------------------------------------

async function writeClipboard(text: string, what: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text);
    toast('info', `${what} copied`);
  } catch (e) {
    fail('Could not copy', e);
  }
}

async function copyCell(): Promise<void> {
  const row = rows.value[ctx.row >= 0 ? ctx.row : active.row];
  const col = ctx.col >= 0 ? ctx.col : active.col;
  if (!row || col < 0) return;
  let value = row.c[col];
  if (value !== null && value.length >= DISPLAY_LIMIT) value = (await api.gridCell(props.grid.id, row.id, col)).text;
  await writeClipboard(value ?? '', 'Value');
}

/** The rows a row action of the cell menu works on: the selected ones, those of the block, or the one clicked. */
const menuRows = computed<number[]>(() => {
  if (selected.size > 0) return selectedIds();
  const g = range.value;
  if (g && inRange(ctx.row, ctx.col)) return rows.value.slice(g.top, g.bottom + 1).map((r) => r.id);
  const row = rows.value[ctx.row];
  return row ? [row.id] : [];
});

async function copyRows(ids: number[]): Promise<void> {
  if (ids.length === 0) return;
  try {
    await writeClipboard((await api.gridCopy(props.grid.id, ids)).text, ids.length === 1 ? 'Row' : `${ids.length} rows`);
  } catch (e) {
    fail('Could not copy', e);
  }
}

async function copyInsert(): Promise<void> {
  const row = rows.value[ctx.row >= 0 ? ctx.row : active.row];
  if (!row) return;
  try {
    await writeClipboard((await api.gridRowScript(props.grid.id, row.id)).sql, 'INSERT statement');
  } catch (e) {
    fail('Could not script the row', e);
  }
}

async function openValue(index: number, col: number): Promise<void> {
  const row = rows.value[index];
  const column = columns.value[col];
  if (!row || !column) return;
  try {
    const { text, binary } = await api.gridCell(props.grid.id, row.id, col);
    // binary content is shown decoded (the cell's own text only says how many bytes there are) and cannot be edited
    dialogs.value = {
      grid: props.grid, rowId: row.id, column: col, title: column.label, typeName: column.typeName,
      text: binary ? binary.text ?? null : text, editable: !binary && canEdit(col), binary,
    };
  } catch (e) {
    fail('Could not read the value', e);
  }
}

function doubleClickCell(index: number, col: number): void {
  if (canEdit(col)) void startEdit(index, col);
  else void openValue(index, col);
}

type Scope = 'all' | 'shown' | 'selected';
/** What "Export" in the cell menu means: the selected rows, else the filtered ones, else everything. */
const menuScope = computed<Scope>(() => (selected.size > 0 ? 'selected' : isFiltered.value ? 'shown' : 'all'));

async function exportGrid(format: (typeof FORMATS)[number], scope: Scope): Promise<void> {
  const ids = scope === 'all' ? undefined : scope === 'shown' ? rows.value.map((r) => r.id) : selectedIds();
  try {
    const result = await api.gridExport(props.grid.id, format, ids);
    if (result.path) toast('ok', 'Export complete', result.path);
  } catch (e) {
    fail('Export failed', e);
  }
}

// ---- filtering ----------------------------------------------------------------------------------------------------

const searchInput = ref<HTMLInputElement>();
const searchText = ref(view.search);
let searchTimer: ReturnType<typeof setTimeout> | undefined;
// applied a moment after the typing stops, so a large result is not filtered on every key
watch(searchText, (text) => {
  clearTimeout(searchTimer);
  if (text === '') view.search = '';
  else searchTimer = setTimeout(() => (view.search = text), 120);
});
onBeforeUnmount(() => {
  clearTimeout(searchTimer);
  view.search = searchText.value;
});

// other rows are in view now: positions no longer mean what they did, and a hidden row must not stay selected
watch(() => JSON.stringify([view.search, view.filters]), () => {
  const shown = new Set(rows.value.map((r) => r.id));
  for (const id of selected) if (!shown.has(id)) selected.delete(id);
  corner.value = null;
  anchor.value = null;
  active.row = -1;
  if (scroller.value) scroller.value.scrollTop = 0;
});

function setFilter(col: number, filter: Filter | null): void {
  // a list that hides no value is no filter
  if (filter && !(filter.type === 'values' && filter.mode === 'notIn' && filter.values.length === 0)) view.filters[col] = filter;
  else delete view.filters[col];
}

function clearFilters(): void {
  view.filters = {};
  searchText.value = '';
  view.search = '';
}

function filterByCell(show: boolean): void {
  const row = rows.value[ctx.row];
  if (row) setFilter(ctx.col, withValue(view.filters[ctx.col], row.c[ctx.col], show));
}

/** The clicked value, as the menu names it. */
const menuValue = computed(() => {
  const value = rows.value[ctx.row]?.c[ctx.col];
  return value === undefined ? '' : shownValue(value);
});

const chips = computed(() => Object.entries(view.filters).map(([key, filter]) => {
  const col = Number(key);
  return { col, label: columns.value[col].label, text: describe(filter, kindOf(columns.value[col])) };
}));
const hasLongValues = computed(() => isFiltered.value && props.grid.rows.some((r) => r.c.some((v) => v !== null && v.length >= DISPLAY_LIMIT)));
const keptRows = computed(() => (isFiltered.value ? rows.value.filter((r) => r.added || r.m.length > 0).length : 0));
const showFilterBar = computed(() => chips.value.length > 0 || (isFiltered.value && (props.grid.truncated || hasLongValues.value || keptRows.value > 0)));

/** The cell text around the searched part: [text], or [before, match, after]. */
function parts(value: string): string[] {
  const at = value.toLowerCase().indexOf(view.search.toLowerCase());
  return at < 0 ? [value] : [value.slice(0, at), value.slice(at, at + view.search.length), value.slice(at + view.search.length)];
}

function focusSearch(): void {
  searchInput.value?.focus();
  searchInput.value?.select();
}

/** From the search box into the rows it found. */
function leaveSearch(): void {
  view.search = searchText.value;
  if (rows.value.length > 0 && active.row < 0) Object.assign(active, { row: 0, col: Math.max(active.col, 0) });
  scroller.value?.focus();
}

function onSearchEscape(): void {
  if (searchText.value) searchText.value = '';
  else leaveSearch();
}

// ---- the filter popover of a column -------------------------------------------------------------------------------

const filterCol = ref<number | null>(null);
const filterAnchor = shallowRef<HTMLElement>();
const filterPanel = ref<InstanceType<typeof ColumnFilter>>();
const filterValues = computed(() => {
  const col = filterCol.value;
  return col === null ? [] : distinctValues(filterRows(props.grid.rows, columns.value, view.filters, view.search, col), col);
});

async function openFilter(col: number): Promise<void> {
  if (editing.value) void commitEdit();
  ensureColumnVisible(col);
  await nextTick();
  filterAnchor.value = scroller.value?.querySelector<HTMLElement>(`.hc[data-col="${col}"]`) ?? undefined;
  filterCol.value = filterAnchor.value ? col : null;
}

function closeFilter(): void {
  filterCol.value = null;
}

function toggleFilter(col: number): void {
  if (filterCol.value === col) closeFilter();
  else void openFilter(col);
}

/** A click on the funnel of the open column closes it through the button itself, not as a click outside. */
function onOutside(event: Event): void {
  const target = (event as CustomEvent<{ originalEvent: Event }>).detail.originalEvent.target as Node | null;
  if (target && filterAnchor.value?.querySelector('.funnel')?.contains(target)) event.preventDefault();
}

// closing leaves the focus where the user put it; when it was inside the popover (and went with it), the grid gets it back
watch(filterCol, async (col) => {
  if (col !== null) return;
  await nextTick();
  if (document.activeElement === document.body) scroller.value?.focus();
});

// a menu hands the focus back as it closes, which would take it from a popover opened any earlier
let filterAfterMenu: number | null = null;
function onMenuClosed(event: Event): void {
  if (filterAfterMenu === null) return;
  event.preventDefault();
  void openFilter(filterAfterMenu);
  filterAfterMenu = null;
}

// a hidden query tab must not leave its popover floating over another one
watch(() => app.activeTab, closeFilter);

// ---- keyboard -----------------------------------------------------------------------------------------------------

function onKey(event: KeyboardEvent): void {
  if (editing.value) return;
  const page = Math.max(1, Math.floor((viewHeight.value - HEADER_HEIGHT) / ROW_HEIGHT) - 1);
  if (event.altKey && event.key === 'ArrowDown') {
    event.preventDefault();
    void openFilter(Math.max(active.col, 0));
    return;
  }
  switch (event.key) {
    case 'ArrowDown': move(1, 0, event); break;
    case 'ArrowUp': move(-1, 0, event); break;
    case 'ArrowLeft': move(0, -1, event); break;
    case 'ArrowRight': move(0, 1, event); break;
    case 'PageDown': move(page, 0, event); break;
    case 'PageUp': move(-page, 0, event); break;
    case 'Home': move(0, -active.col, event); break;
    case 'End': move(0, columns.value.length, event); break;
    case 'Enter':
    case 'F2':
      if (active.row >= 0) void startEdit(active.row, Math.max(active.col, 0));
      break;
    case 'Delete':
      if (props.grid.editable) void deleteRows(selectedIds());
      break;
    case 'Escape':
      if (selected.size === 0 && selCols.size === 0 && !corner.value) return;
      clearSelection();
      break;
    case 'a':
      if (event.ctrlKey || event.metaKey) {
        selectAll();
        break;
      }
      return;
    case 'c':
      if (event.ctrlKey || event.metaKey) {
        if (selCols.size > 0) void copyColumnValues(true);
        else if (range.value) void copyCells();
        else if (selected.size > 0) void copyRows(selectedIds());
        else void copyCell();
        break;
      }
      return;
    default:
      return;
  }
  event.preventDefault();
}

function onEditKey(event: KeyboardEvent): void {
  if (event.key === 'Enter') {
    event.preventDefault();
    void commitEdit('down');
  } else if (event.key === 'Tab') {
    event.preventDefault();
    void commitEdit('right');
  } else if (event.key === 'Escape') {
    event.preventDefault();
    cancelEdit();
  }
}

/** Ctrl+F anywhere in the result searches its rows. */
function onWrapKey(event: KeyboardEvent): void {
  if ((event.ctrlKey || event.metaKey) && !event.shiftKey && !event.altKey && event.key.toLowerCase() === 'f') {
    event.preventDefault();
    focusSearch();
  }
}

/** Decides, before the menu opens, what it is for: a cell, a column header, or nothing (empty space gets no menu). */
function onContextIntent(event: MouseEvent): void {
  const target = event.target as HTMLElement;
  const head = target.closest<HTMLElement>('.hc[data-col]');
  if (head) {
    menuKind.value = 'header';
    headerCol.value = Number(head.dataset.col);
    if (!selCols.has(headerCol.value)) clickHeader(headerCol.value);
    return;
  }
  if (target.closest('.c')) {
    menuKind.value = 'cell';
    return;
  }
  event.preventDefault();
  event.stopImmediatePropagation();
}

function setSort(col: number, dir: 'asc' | 'desc' | null): void {
  view.sort = dir ? { col, dir } : null;
  // row positions changed: the old active cell would point at another row
  Object.assign(active, { row: -1, col: -1 });
  anchor.value = null;
  corner.value = null;
  if (scroller.value) scroller.value.scrollTop = 0;
}

const sortOf = (col: number): 'asc' | 'desc' | null => (view.sort?.col === col ? view.sort.dir : null);

async function copyColumnName(): Promise<void> {
  const column = columns.value[headerCol.value];
  if (column) await writeClipboard(column.label, 'Column name');
}

/** Cells as tab-separated lines, with the values the page only holds the start of read in full. */
async function copyBlock(list: GridRow[], cols: number[], nullText: string): Promise<void> {
  try {
    const lines: string[] = [];
    for (const row of list) {
      const texts = await Promise.all(cols.map(async (col) => {
        let value = row.c[col];
        if (value !== null && value.length >= DISPLAY_LIMIT) value = (await api.gridCell(props.grid.id, row.id, col)).text;
        return value === null ? nullText : value.replace(/\r\n|[\t\r\n]/g, ' ');
      }));
      lines.push(texts.join('\t'));
    }
    const what = `${list.length.toLocaleString()} row${list.length === 1 ? '' : 's'} × ${cols.length} column${cols.length === 1 ? '' : 's'}`;
    await writeClipboard(lines.join('\n'), what);
  } catch (e) {
    fail('Could not copy', e);
  }
}

/** The values of the selected columns (or of the header that was clicked): a line per row, tab between columns. */
async function copyColumnValues(selection = false): Promise<void> {
  const cols = selection && selCols.size > 0 ? [...selCols].sort((a, b) => a - b) : headerCol.value >= 0 ? [headerCol.value] : [];
  if (cols.length > 0 && rows.value.length > 0) await copyBlock(rows.value, cols, 'NULL');
}

async function copyCells(): Promise<void> {
  if (cells.value) await copyBlock(cells.value.rows, cells.value.cols, '');
}

/** A right click inside a selected block or column keeps it; anywhere else it picks that row. */
function onContext(index: number, col: number, gutter = false): void {
  ctx.row = index;
  ctx.col = col;
  if (!gutter && (inRange(index, col) || selCols.has(col))) return;
  selCols.clear();
  corner.value = null;
  const row = rows.value[index];
  if (row && !selected.has(row.id)) {
    selected.clear();
    selected.add(row.id);
    anchor.value = index;
  }
  active.row = index;
  active.col = col;
}

const isChanged = (row: { m: number[] }, col: number): boolean => row.m.includes(col);

// ---- grid or text ------------------------------------------------------------------------------------------------

// switched from the result tabs row (ViewSwitch.vue)
watch(() => view.asText, async (asText) => {
  if (asText) {
    if (editing.value) await commitEdit();
    closeFilter();
    return;
  }
  // the hidden grid forgot where it was scrolled to
  await nextTick();
  if (scroller.value) scroller.value.scrollTop = scrollTop.value;
});
</script>

<template>
  <div class="grid-wrap" @keydown="onWrapKey">
    <div class="gtools">
      <template v-if="grid.editable && !view.asText && !grid.redisKey?.oneValue">
        <button class="btn sm" @click="addRow"><Icon :path="mdiPlus" /> Add row</button>
        <button class="btn sm" :disabled="selected.size === 0" @click="deleteRows(selectedIds())"><Icon :path="mdiDeleteOutline" /> Delete{{ selected.size > 1 ? ` ${selected.size}` : '' }}</button>
      </template>
      <span v-else-if="!grid.editable" class="pill" :title="grid.source === 'redis' ? 'Only the reply of a command that reads one key, such as HGETALL or LRANGE, can be edited.' : grid.table ? 'This table has no primary key.' : 'Not a single table: results can be read but not edited.'"><Icon :path="mdiLock" :size="12" /> Read-only</span>
      <template v-if="grid.redisKey">
        <i v-if="!grid.redisKey.oneValue && !view.asText" class="vsep" />
        <button class="btn sm" title="Set when the key expires" @click="onKeyOfResult(expireKey)"><Icon :path="mdiTimerOutline" /> {{ grid.redisKey.ttl < 0 ? 'No expiry' : 'TTL ' + ttlText(grid.redisKey.ttl) }}</button>
        <button class="ib sm" title="Rename key" aria-label="Rename key" @click="onKeyOfResult(renameKey)"><Icon :path="mdiPencilOutline" /></button>
        <button class="ib sm" title="Delete key" aria-label="Delete key" @click="onKeyOfResult(deleteKey)"><Icon :path="mdiDeleteForeverOutline" /></button>
      </template>
      <span class="sp" />
      <label class="search" :class="{ on: searchText }" title="Show only the rows that contain this text (Ctrl+F)">
        <Icon :path="mdiMagnify" :size="14" />
        <input ref="searchInput" v-model="searchText" placeholder="Search rows" spellcheck="false" @keydown.esc.prevent="onSearchEscape" @keydown.enter.prevent="leaveSearch" @keydown.down.prevent="leaveSearch" />
        <button v-if="searchText" class="ib sm" title="Clear the search" @click.prevent="searchText = ''; focusSearch()"><Icon :path="mdiClose" :size="13" /></button>
      </label>
      <button v-if="view.asText" class="btn sm" title="Copy the whole table" @click="textResult?.copy()"><Icon :path="mdiContentCopy" /> Copy</button>
      <DropdownMenuRoot>
        <DropdownMenuTrigger class="btn sm"><Icon :path="mdiExport" /> Export</DropdownMenuTrigger>
        <DropdownMenuPortal>
          <DropdownMenuContent class="menu" align="end" :side-offset="4">
            <div class="menu-label">All rows</div>
            <DropdownMenuItem v-for="f in FORMATS" :key="f" class="menu-item" @select="exportGrid(f, 'all')">{{ f.toUpperCase() }}</DropdownMenuItem>
            <template v-if="isFiltered && rows.length > 0">
              <div class="menu-label">{{ rows.length.toLocaleString() }} filtered</div>
              <DropdownMenuItem v-for="f in FORMATS" :key="f" class="menu-item" @select="exportGrid(f, 'shown')">{{ f.toUpperCase() }}</DropdownMenuItem>
            </template>
            <template v-if="selected.size > 0">
              <div class="menu-label">{{ selected.size }} selected</div>
              <DropdownMenuItem v-for="f in FORMATS" :key="f" class="menu-item" @select="exportGrid(f, 'selected')">{{ f.toUpperCase() }}</DropdownMenuItem>
            </template>
          </DropdownMenuContent>
        </DropdownMenuPortal>
      </DropdownMenuRoot>
    </div>

    <div v-if="showFilterBar" class="filters">
      <span v-for="chip in chips" :key="chip.col" class="chip">
        <button class="what" title="Change this filter" @click="openFilter(chip.col)"><Icon :path="mdiFilter" :size="12" /><b>{{ chip.label }}</b><span>{{ chip.text }}</span></button>
        <button class="drop" :title="`Remove the filter on ${chip.label}`" @click="setFilter(chip.col, null)"><Icon :path="mdiClose" :size="12" /></button>
      </span>
      <button class="btn sm ghost" @click="clearFilters"><Icon :path="mdiFilterRemoveOutline" :size="14" /> Clear all</button>
      <span class="sp" />
      <span v-if="keptRows > 0" class="hint">Rows with unsaved changes stay visible</span>
      <span v-if="hasLongValues" class="hint">Long values are matched on their first {{ DISPLAY_LIMIT.toLocaleString() }} characters</span>
      <span v-if="grid.truncated" class="warn" title="The query returned more rows than are loaded. Filter in the query (WHERE) to search all of them.">Only the {{ grid.rows.length.toLocaleString() }} loaded rows are filtered</span>
    </div>

    <TextResult v-if="view.asText" ref="textResult" :grid="grid" :rows="rows" />

    <div v-show="!view.asText" class="area">
    <ContextMenuRoot>
      <ContextMenuTrigger as-child>
        <div ref="scroller" class="scroller" tabindex="0" @scroll="onScroll" @keydown="onKey" @contextmenu.capture="onContextIntent">
          <div class="canvas" :style="{ width: totalWidth + 'px', height: HEADER_HEIGHT + rows.length * ROW_HEIGHT + 'px' }">
            <div class="head" :style="{ height: HEADER_HEIGHT + 'px' }">
              <div class="hc gutter corner" :class="{ on: allSelected }" :style="{ width: GUTTER + 'px' }" :title="allSelected ? 'Deselect all' : 'Select all (Ctrl+A)'" @mousedown.left.prevent="clickCorner">#</div>
              <div v-for="(column, i) in columns" :key="i" class="hc" :class="{ colsel: selCols.has(i), filtering: view.filters[i] }" :data-col="i" @mousedown.left="clickHeader(i, $event)" :style="{ width: widths[i] + 'px' }" :title="`${column.label} | ${column.typeName}`">
                <Icon v-if="column.primaryKey" :path="mdiKeyVariant" :size="13" class="key" />
                <span class="lbl">{{ column.label }}</span>
                <small>{{ column.typeName.toLowerCase() }}</small>
                <Icon v-if="sortOf(i)" :path="sortOf(i) === 'asc' ? mdiSortAscending : mdiSortDescending" :size="14" class="sortmark" />
                <button class="funnel" :class="{ on: view.filters[i], open: filterCol === i }" tabindex="-1" title="Filter this column (Alt+↓)" @mousedown.stop @click.stop="toggleFilter(i)" @dblclick.stop>
                  <Icon :path="view.filters[i] ? mdiFilter : mdiFilterOutline" :size="13" />
                </button>
                <span class="resizer" @mousedown="startResize($event, i)" @dblclick.stop="autoSize(i)" />
              </div>
            </div>
            <div class="body" :style="{ top: HEADER_HEIGHT + start * ROW_HEIGHT + 'px' }">
              <div v-for="(row, k) in visible" :key="row.id" class="r" :class="{ sel: selected.has(row.id), added: row.added, odd: (start + k) % 2 === 1 }" :style="{ height: ROW_HEIGHT + 'px' }">
                <div class="c gutter" :style="{ width: GUTTER + 'px' }" @mousedown="clickGutter(start + k, $event)" @contextmenu="onContext(start + k, Math.max(active.col, 0), true)">{{ start + k + 1 }}</div>
                <div v-for="(column, i) in columns" :key="i" class="c"
                  :class="{ num: column.numeric, nul: row.c[i] === null, chg: isChanged(row, i), act: active.row === start + k && active.col === i, colsel: selCols.has(i), rng: inRange(start + k, i), ro: !canEdit(i) }"
                  :style="{ width: widths[i] + 'px' }"
                  @mousedown.left="clickCell(start + k, i, $event)" @dblclick="doubleClickCell(start + k, i)" @contextmenu="onContext(start + k, i)">
                  <input v-if="editing && editing.rowId === row.id && editing.col === i" ref="editInput" v-model="editing.value" class="cell-input mono"
                    @keydown="onEditKey" @blur="commitEdit()" @mousedown.stop @dblclick.stop />
                  <template v-else-if="view.search && row.c[i] !== null"><template v-for="(part, j) in parts(row.c[i]!)" :key="j"><mark v-if="j === 1">{{ part }}</mark><template v-else>{{ part }}</template></template></template>
                  <template v-else>{{ row.c[i] === null ? 'NULL' : row.c[i] }}</template>
                </div>
              </div>
            </div>
          </div>
        </div>
      </ContextMenuTrigger>
      <ContextMenuPortal>
        <ContextMenuContent v-if="menuKind === 'header'" class="menu" @close-auto-focus="onMenuClosed">
          <ContextMenuItem class="menu-item" :disabled="sortOf(headerCol) === 'asc'" @select="setSort(headerCol, 'asc')"><Icon :path="mdiSortAscending" /> Sort ascending</ContextMenuItem>
          <ContextMenuItem class="menu-item" :disabled="sortOf(headerCol) === 'desc'" @select="setSort(headerCol, 'desc')"><Icon :path="mdiSortDescending" /> Sort descending</ContextMenuItem>
          <ContextMenuItem class="menu-item" :disabled="!sortOf(headerCol)" @select="setSort(headerCol, null)"><Icon :path="mdiCloseCircleOutline" /> Clear sort</ContextMenuItem>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem class="menu-item" @select="filterAfterMenu = headerCol"><Icon :path="mdiFilterOutline" /> Filter… <span class="shortcut">Alt ↓</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" :disabled="!view.filters[headerCol]" @select="setFilter(headerCol, null)"><Icon :path="mdiFilterRemoveOutline" /> Clear filter</ContextMenuItem>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem class="menu-item" @select="copyColumnName"><Icon :path="mdiContentCopy" /> Copy column name</ContextMenuItem>
          <ContextMenuItem class="menu-item" :disabled="rows.length === 0" @select="copyColumnValues(selCols.has(headerCol))"><Icon :path="mdiViewColumnOutline" /> Copy {{ selCols.size > 1 && selCols.has(headerCol) ? selCols.size + ' columns' : 'column values' }}</ContextMenuItem>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem class="menu-item" @select="autoSize(headerCol)"><Icon :path="mdiArrowCollapseHorizontal" /> Fit column width</ContextMenuItem>
        </ContextMenuContent>
        <ContextMenuContent v-else class="menu" @close-auto-focus="onMenuClosed">
          <ContextMenuItem v-if="cells" class="menu-item" @select="copyCells"><Icon :path="mdiSelectMultiple" /> Copy selected cells <span class="shortcut">Ctrl C</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="copyCell"><Icon :path="mdiContentCopy" /> Copy value <span v-if="!cells" class="shortcut">Ctrl C</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="copyRows(menuRows)"><Icon :path="mdiContentCopy" /> Copy {{ menuRows.length > 1 ? menuRows.length + ' rows' : 'row' }}</ContextMenuItem>
          <ContextMenuItem v-if="grid.source !== 'redis'" class="menu-item" @select="copyInsert"><Icon :path="mdiScriptTextOutline" /> Copy as INSERT</ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="openValue(ctx.row, ctx.col)"><Icon :path="mdiEyeOutline" /> View value</ContextMenuItem>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuItem class="menu-item" @select="filterByCell(true)"><Icon :path="mdiFilterCheckOutline" /> Show only <span class="val mono">{{ menuValue }}</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="filterByCell(false)"><Icon :path="mdiFilterMinusOutline" /> Hide <span class="val mono">{{ menuValue }}</span></ContextMenuItem>
          <ContextMenuItem class="menu-item" @select="filterAfterMenu = ctx.col"><Icon :path="mdiFilterOutline" /> Filter column… <span class="shortcut">Alt ↓</span></ContextMenuItem>
          <ContextMenuItem v-if="isFiltered" class="menu-item" @select="clearFilters"><Icon :path="mdiFilterRemoveOutline" /> Clear all filters</ContextMenuItem>
          <template v-if="grid.editable">
            <ContextMenuSeparator class="menu-sep" />
            <ContextMenuItem class="menu-item" :disabled="!canEdit(ctx.col)" @select="startEdit(ctx.row, ctx.col)"><Icon :path="mdiPencilOutline" /> Edit <span class="shortcut">Enter</span></ContextMenuItem>
            <ContextMenuItem v-if="grid.source !== 'redis'" class="menu-item" :disabled="!canEdit(ctx.col)" @select="setNull"><Icon :path="mdiCircleOffOutline" /> Set NULL</ContextMenuItem>
            <ContextMenuItem v-if="!grid.redisKey?.oneValue" class="menu-item" @select="duplicateRow"><Icon :path="mdiContentDuplicate" /> Duplicate row</ContextMenuItem>
            <ContextMenuItem v-if="!grid.redisKey?.oneValue" class="menu-item danger" @select="deleteRows(menuRows)"><Icon :path="mdiDeleteOutline" /> Delete {{ menuRows.length > 1 ? menuRows.length + ' rows' : 'row' }} <span class="shortcut">Del</span></ContextMenuItem>
          </template>
          <ContextMenuSeparator class="menu-sep" />
          <ContextMenuSub>
            <ContextMenuSubTrigger class="menu-item"><Icon :path="mdiExport" /> Export {{ menuScope === 'selected' ? 'selected' : menuScope === 'shown' ? 'filtered' : '' }} <Icon :path="mdiChevronRight" style="margin-left: auto" /></ContextMenuSubTrigger>
            <ContextMenuPortal>
              <ContextMenuSubContent class="menu">
                <ContextMenuItem v-for="f in FORMATS" :key="f" class="menu-item" @select="exportGrid(f, menuScope)">{{ f.toUpperCase() }}</ContextMenuItem>
              </ContextMenuSubContent>
            </ContextMenuPortal>
          </ContextMenuSub>
        </ContextMenuContent>
      </ContextMenuPortal>
    </ContextMenuRoot>
      <div v-if="rows.length === 0 && grid.rows.length > 0" class="nomatch" :style="{ top: HEADER_HEIGHT + 'px' }">
        <span>No rows match.</span>
        <button class="btn sm" @click="clearFilters"><Icon :path="mdiFilterRemoveOutline" :size="14" /> Clear filters</button>
      </div>
    </div>

    <PopoverRoot :open="filterCol !== null" @update:open="(open: boolean) => open || closeFilter()">
      <PopoverAnchor :reference="filterAnchor" />
      <PopoverPortal>
        <PopoverContent v-if="filterCol !== null" :key="filterCol" class="popover" side="bottom" align="start" :side-offset="2" :collision-padding="8"
          @open-auto-focus.prevent="filterPanel?.focus()" @close-auto-focus.prevent @focus-outside.prevent @interact-outside="onOutside">
          <ColumnFilter ref="filterPanel" :column="columns[filterCol]" :filter="view.filters[filterCol]" :values="filterValues" :sort="sortOf(filterCol)"
            @change="setFilter(filterCol!, $event)" @sort="setSort(filterCol!, $event)" @close="closeFilter" />
        </PopoverContent>
      </PopoverPortal>
    </PopoverRoot>

    <div v-if="hasPending" class="pending" :class="{ agent: !!grid.agent }">
      <Icon v-if="grid.agent" :path="mdiRobotOutline" class="robot" />
      <span v-if="pending.updates" class="badge">{{ pending.updates }} update{{ pending.updates === 1 ? '' : 's' }}</span>
      <span v-if="pending.inserts" class="badge">{{ pending.inserts }} insert{{ pending.inserts === 1 ? '' : 's' }}</span>
      <span v-if="pending.deletes" class="badge">{{ pending.deletes }} delete{{ pending.deletes === 1 ? '' : 's' }}</span>
      <span v-if="grid.agent"><b>{{ grid.agent.client }} changed {{ grid.agent.mixed ? 'some of these values' : 'these values' }}.</b> <span class="hint">Nothing is saved until you press Apply changes.</span></span>
      <span v-else class="hint">Applied together in one transaction.</span>
      <span class="sp" />
      <button v-if="grid.agent" class="btn sm ghost" :disabled="busy" @click="showPendingSql">See the SQL</button>
      <button class="btn sm" :disabled="busy" @click="revert"><Icon :path="mdiUndo" /> Revert</button>
      <button class="btn sm primary" :disabled="busy" @click="apply"><Icon :path="mdiCheck" /> {{ busy ? 'Applying…' : 'Apply changes' }}</button>
    </div>

    <GridStatus :grid="grid" :rows="rows" :filtered="isFiltered" :cells="cells" :selected-rows="selectedRows" />
  </div>
</template>

<style scoped>
.grid-wrap { display: flex; flex-direction: column; height: 100%; min-height: 0; }
.gtools { display: flex; align-items: center; gap: 6px; padding: 4px 10px; border-bottom: 1px solid var(--border); min-height: 34px; }
.search { display: flex; align-items: center; gap: 6px; width: 220px; height: 24px; padding: 0 2px 0 8px; border: 1px solid var(--border-strong); border-radius: var(--radius); background: var(--bg-raised); color: var(--text-3); }
.search:focus-within, .search.on { border-color: var(--accent); }
.search input { flex: 1; min-width: 0; border: 0; outline: none; background: none; color: var(--text); font-size: 12px; }
.search .ib { width: 18px; height: 18px; }
.filters { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding: 4px 10px; border-bottom: 1px solid var(--border); background: var(--bg-side); }
.chip { display: inline-flex; align-items: stretch; height: 22px; border: 1px solid color-mix(in srgb, var(--accent) 45%, var(--border)); border-radius: var(--radius); background: var(--accent-tint); font-size: 11.5px; max-width: 360px; min-width: 0; overflow: hidden; }
.chip .what { display: flex; align-items: center; gap: 5px; padding: 0 4px 0 7px; min-width: 0; white-space: nowrap; }
.chip .what .icon { color: var(--accent); }
.chip .what span { overflow: hidden; text-overflow: ellipsis; color: var(--text-2); }
.chip b { font-weight: 600; }
.chip .drop { display: grid; place-items: center; width: 20px; flex: none; color: var(--text-3); }
.chip .drop:hover, .chip .what:hover { background: var(--accent-tint-strong); }
.chip .drop:hover { color: var(--text); }
.warn { color: var(--warn); font-size: 11.5px; }
.area { flex: 1; min-height: 0; display: flex; flex-direction: column; position: relative; }
.nomatch { position: absolute; left: 0; right: 0; bottom: 0; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px; color: var(--text-3); pointer-events: none; }
.nomatch .btn { pointer-events: auto; }
.scroller { flex: 1; min-height: 0; overflow: auto; position: relative; outline: none; font-size: 12.5px; }
.canvas { position: relative; }
.head { position: sticky; top: 0; z-index: 2; display: flex; background: var(--bg-side); border-bottom: 1px solid var(--border-strong); }
.hc { position: relative; flex: none; display: flex; align-items: center; gap: 6px; padding: 0 12px; height: 100%; border-right: 1px solid var(--border); color: var(--text-2); font-weight: 600; overflow: hidden; white-space: nowrap; }
.hc .lbl { overflow: hidden; text-overflow: ellipsis; min-width: 0; flex: 0 1 auto; }
.hc small { color: var(--text-3); font: 400 10.5px var(--mono); flex: 0 100 auto; min-width: 0; overflow: hidden; text-overflow: ellipsis; } /* in a narrow column the type gives way before the name */
.hc .key { color: var(--text-3); }
.hc.gutter, .c.gutter { position: sticky; left: 0; z-index: 1; justify-content: center; padding: 0; background: var(--bg-side); color: var(--text-3); font-weight: 400; font-size: 11px; }
.hc.gutter { z-index: 3; }
.hc.corner { cursor: pointer; }
.hc.corner:hover { color: var(--text); background: var(--bg-hover); }
.hc.corner.on { color: var(--accent); background: var(--accent-tint-strong); }
.resizer { position: absolute; right: 0; top: 0; bottom: 0; width: 6px; cursor: col-resize; }
.resizer:hover { background: var(--accent); opacity: 0.5; }
.body { position: absolute; left: 0; }
.r { display: flex; }
.r:hover .c:not(.gutter) { background: var(--bg-hover); }
.c { flex: none; display: flex; align-items: center; padding: 0 12px; border-bottom: 1px solid var(--border); border-right: 1px solid var(--border); overflow: hidden; white-space: nowrap; text-overflow: ellipsis; display: block; line-height: 25px; font-family: var(--mono); font-size: 12px; position: relative; }
.c.gutter { display: block; text-align: center; line-height: 25px; border-right: 1px solid var(--border-strong); cursor: pointer; }
.c.num { text-align: right; }
.c.nul { color: var(--text-3); font-style: italic; }
.r.sel .c:not(.gutter) { background: var(--accent-tint); }
.r.sel .c.gutter { color: var(--accent); background: var(--accent-tint-strong); }
.r.added .c:not(.gutter) { background: color-mix(in srgb, var(--ok) 13%, var(--bg)); }
.r .c.colsel:not(.gutter), .r .c.rng:not(.gutter) { background: var(--accent-tint); }
.hc.colsel { color: var(--accent); background: var(--accent-tint-strong); }
.c.chg { background: var(--accent-tint-strong) !important; box-shadow: inset 3px 0 0 var(--accent); }
.c.act { outline: 2px solid var(--accent); outline-offset: -2px; z-index: 1; }
.cell-input { position: absolute; inset: 0; width: 100%; height: 100%; border: 0; outline: 2px solid var(--accent); outline-offset: -2px; background: var(--bg-raised); color: var(--text); padding: 0 12px; font-size: 12px; user-select: text; }
.hc .sortmark { color: var(--accent); flex: none; margin-left: auto; }
.hc.filtering { box-shadow: inset 0 -2px 0 var(--accent); }
.hc .funnel { display: grid; place-items: center; flex: none; width: 20px; height: 20px; margin: 0 -7px 0 auto; border-radius: var(--radius); color: var(--text-3); visibility: hidden; }
.hc .sortmark + .funnel { margin-left: 0; }
.hc:hover .funnel, .hc .funnel.on, .hc .funnel.open { visibility: visible; }
.hc .funnel:hover, .hc .funnel.open { background: var(--bg-hover); color: var(--text); }
.hc .funnel.on { color: var(--accent); }
.c mark { background: color-mix(in srgb, var(--warn) 38%, transparent); color: inherit; border-radius: 2px; }
.val { margin-left: -3px; color: var(--text-2); font-size: 11.5px; }
.pending { display: flex; align-items: center; gap: 8px; padding: 6px 10px; background: var(--accent-tint); border-top: 1px solid var(--border); }
.pending.agent { background: color-mix(in srgb, var(--warn) 16%, var(--bg-raised)); border-top: 2px solid var(--warn); }
.pending .robot { color: var(--warn); flex: none; }
</style>
