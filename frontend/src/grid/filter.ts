// Filtering the loaded rows of a result. Pure logic: nothing here knows about the page or runs a query.
import type { GridColumn, GridRow } from '../api';
import { compareDec, parseDec } from './decimal';

/** Java cuts cell texts at this length (GridModel.DISPLAY_LIMIT): filters only see that much of a longer value. */
export const DISPLAY_LIMIT = 2000;

export type ColumnKind = 'number' | 'temporal' | 'text';

export type Op =
  | 'contains' | 'notContains' | 'equals' | 'notEquals' | 'startsWith' | 'endsWith' | 'regex'
  | 'gt' | 'ge' | 'lt' | 'le' | 'between' | 'isNull' | 'notNull' | 'isEmpty' | 'notEmpty';

/** One column's filter: a list of values to keep or hide, or a condition. A null in `values` stands for SQL NULL. */
export type ColumnFilter =
  | { type: 'values'; mode: 'in' | 'notIn'; values: (string | null)[] }
  | { type: 'condition'; op: Op; a: string; b: string; matchCase: boolean };

export type Filters = Record<number, ColumnFilter>;

// java.sql.Types: DATE, TIME, TIMESTAMP, TIME_WITH_TIMEZONE, TIMESTAMP_WITH_TIMEZONE
const TEMPORAL_TYPES = new Set([91, 92, 93, 2013, 2014]);

export function kindOf(column: GridColumn): ColumnKind {
  if (column.numeric) return 'number';
  // SQL Server's datetimeoffset and SQLite's declared types report other type codes: their names still tell
  return TEMPORAL_TYPES.has(column.sqlType) || /^(date|time|smalldatetime)/i.test(column.typeName) ? 'temporal' : 'text';
}

type OpLabel = { op: Op; label: string };
const NULLS: OpLabel[] = [{ op: 'isNull', label: 'is NULL' }, { op: 'notNull', label: 'is not NULL' }];

export function operatorsFor(kind: ColumnKind): OpLabel[] {
  if (kind === 'number') {
    return [
      { op: 'equals', label: '=' }, { op: 'notEquals', label: '≠' }, { op: 'gt', label: '>' }, { op: 'ge', label: '≥' }, { op: 'lt', label: '<' }, { op: 'le', label: '≤' },
      { op: 'between', label: 'between' }, { op: 'contains', label: 'contains' }, ...NULLS,
    ];
  }
  if (kind === 'temporal') {
    return [
      { op: 'equals', label: 'is on' }, { op: 'notEquals', label: 'is not on' }, { op: 'gt', label: 'is after' }, { op: 'ge', label: 'is on or after' },
      { op: 'lt', label: 'is before' }, { op: 'le', label: 'is on or before' }, { op: 'between', label: 'between' }, { op: 'contains', label: 'contains' }, ...NULLS,
    ];
  }
  return [
    { op: 'contains', label: 'contains' }, { op: 'notContains', label: 'does not contain' }, { op: 'equals', label: 'equals' }, { op: 'notEquals', label: 'does not equal' },
    { op: 'startsWith', label: 'starts with' }, { op: 'endsWith', label: 'ends with' }, { op: 'regex', label: 'matches regex' },
    { op: 'isEmpty', label: 'is empty' }, { op: 'notEmpty', label: 'is not empty' }, ...NULLS,
  ];
}

/** How many values an operator takes. */
export const operands = (op: Op): 0 | 1 | 2 => (op === 'isNull' || op === 'notNull' || op === 'isEmpty' || op === 'notEmpty' ? 0 : op === 'between' ? 2 : 1);

/** A date, a time or a leading part of either, written the way the grid shows them. */
const TEMPORAL = /^(\d{4}(-\d{2}(-\d{2}([ T][\d:.]*( ?(Z|[+-][\d:]*))?)?)?)?|\d{2}(:\d{2}(:\d{2}(\.\d*)?)?)?)$/;
const normalTime = (text: string): string => text.replace('T', ' ');

type Test = (value: string | null) => boolean;

/**
 * The test of one filter, or why there is none yet: an empty string while the value is still to be typed, otherwise what
 * is wrong with it. A filter without a test hides nothing.
 */
export function compile(filter: ColumnFilter, kind: ColumnKind): Test | { problem: string } {
  if (filter.type === 'values') {
    const set = new Set(filter.values);
    const keep = filter.mode === 'in';
    return (v) => set.has(v) === keep;
  }
  const { op, matchCase } = filter;
  if (op === 'isNull') return (v) => v === null;
  if (op === 'notNull') return (v) => v !== null;
  // as in SQL, NULL matches none of the comparisons below, not even the negated ones
  if (op === 'isEmpty') return (v) => v === '';
  if (op === 'notEmpty') return (v) => v !== null && v !== '';
  if (filter.a === '' || (op === 'between' && filter.b === '')) return { problem: '' };

  if (op === 'regex') {
    try {
      const re = new RegExp(filter.a, matchCase ? '' : 'i');
      return (v) => v !== null && re.test(v);
    } catch {
      return { problem: 'Not a valid regular expression.' };
    }
  }

  const textual = op === 'contains' || op === 'notContains' || op === 'startsWith' || op === 'endsWith';
  if (textual || kind === 'text') {
    const fold = (s: string): string => (matchCase ? s : s.toLowerCase());
    const needle = fold(filter.a);
    const text = (test: (hay: string) => boolean): Test => (v) => v !== null && test(fold(v));
    switch (op) {
      case 'contains': return text((h) => h.includes(needle));
      case 'notContains': return text((h) => !h.includes(needle));
      case 'equals': return text((h) => h === needle);
      case 'notEquals': return text((h) => h !== needle);
      case 'startsWith': return text((h) => h.startsWith(needle));
      case 'endsWith': return text((h) => h.endsWith(needle));
      default: return { problem: 'This comparison needs a number or a date column.' };
    }
  }

  // an ordering: `cmp(value, bound)` is negative, zero or positive, or null for a value that cannot be compared
  let cmp: (value: string, bound: number) => number | null;
  if (kind === 'number') {
    const bounds = [parseDec(filter.a), op === 'between' ? parseDec(filter.b) : null];
    if (!bounds[0] || (op === 'between' && !bounds[1])) return { problem: 'Enter a number, with a dot for decimals.' };
    cmp = (value, i) => {
      const n = parseDec(value);
      return n && compareDec(n, bounds[i]!);
    };
  } else {
    const bounds = [filter.a, filter.b].map((b) => normalTime(b.trim()));
    if (!TEMPORAL.test(bounds[0]) || (op === 'between' && !TEMPORAL.test(bounds[1]))) return { problem: 'Write dates as 2024-03-31 and times as 14:30.' };
    // a value is compared down to the precision that was typed: "on 2024-03-31" is the whole day, "after" starts the next
    cmp = (value, i) => {
      const head = normalTime(value).slice(0, bounds[i].length);
      return head < bounds[i] ? -1 : head > bounds[i] ? 1 : 0;
    };
  }
  const order = (test: (c: number) => boolean, i = 0): Test => (v) => {
    if (v === null) return false;
    const c = cmp(v, i);
    return c !== null && test(c);
  };
  switch (op) {
    case 'equals': return order((c) => c === 0);
    case 'notEquals': return order((c) => c !== 0);
    case 'gt': return order((c) => c > 0);
    case 'ge': return order((c) => c >= 0);
    case 'lt': return order((c) => c < 0);
    case 'le': return order((c) => c <= 0);
    case 'between': {
      // either way round: "between 10 and 1" means the same as "between 1 and 10"
      const [low, high] = [order((c) => c >= 0, 0), order((c) => c <= 0, 1)];
      const [low2, high2] = [order((c) => c >= 0, 1), order((c) => c <= 0, 0)];
      return (v) => (low(v) && high(v)) || (low2(v) && high2(v));
    }
    default: return { problem: 'This operator does not apply to the column.' };
  }
}

/** Whether a filter currently hides anything: complete, valid, and not an "everything" value list. */
export function isActive(filter: ColumnFilter, kind: ColumnKind): boolean {
  if (filter.type === 'values') return filter.mode === 'in' || filter.values.length > 0;
  return typeof compile(filter, kind) === 'function';
}

/** The tests of the filters in effect, by column. */
function tests(columns: GridColumn[], filters: Filters, skip = -1): [number, Test][] {
  const out: [number, Test][] = [];
  for (const [key, filter] of Object.entries(filters)) {
    const col = Number(key);
    if (col === skip || !columns[col]) continue;
    const test = compile(filter, kindOf(columns[col]));
    if (typeof test === 'function') out.push([col, test]);
  }
  return out;
}

/**
 * The rows that pass every column filter and, in any column, contain the searched text (ignoring case). Rows with unsaved
 * changes always pass: what Apply is about to write must stay in view. `skip` leaves one column's own filter out, to list
 * the values it can choose from. Returns `rows` itself when nothing filters.
 */
export function filterRows(rows: GridRow[], columns: GridColumn[], filters: Filters, search: string, skip = -1): GridRow[] {
  const active = tests(columns, filters, skip);
  const needle = search.toLowerCase();
  if (active.length === 0 && needle === '') return rows;
  return rows.filter((row) => row.added || row.m.length > 0
    || (active.every(([col, test]) => test(row.c[col]))
      && (needle === '' || row.c.some((v) => v !== null && v.toLowerCase().includes(needle)))));
}

export interface ValueCount {
  value: string | null;
  count: number;
}

/** One collator for every comparison: `localeCompare` with options builds a new one each time, far too slow for a full result. */
export const textOrder = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });

/** The distinct values of a column with how often each occurs, the most frequent first. */
export function distinctValues(rows: GridRow[], col: number): ValueCount[] {
  const counts = new Map<string | null, number>();
  for (const row of rows) counts.set(row.c[col], (counts.get(row.c[col]) ?? 0) + 1);
  return [...counts].map(([value, count]) => ({ value, count }))
    .sort((a, b) => b.count - a.count || textOrder.compare(a.value ?? '', b.value ?? ''));
}

/** The filter after "show only this value" or "hide this value" was chosen on a cell. */
export function withValue(current: ColumnFilter | undefined, value: string | null, show: boolean): ColumnFilter {
  if (show) return { type: 'values', mode: 'in', values: [value] };
  if (current?.type !== 'values') return { type: 'values', mode: 'notIn', values: [value] };
  const rest = current.values.filter((v) => v !== value);
  return { type: 'values', mode: current.mode, values: current.mode === 'in' ? rest : [...rest, value] };
}

export const shownValue = (value: string | null, max = 24): string =>
  value === null ? 'NULL' : value === '' ? '(empty)' : value.length > max ? value.slice(0, max - 1) + '…' : value;

/** What a filter does, in the few words of its chip (the column's name goes in front). */
export function describe(filter: ColumnFilter, kind: ColumnKind): string {
  if (filter.type === 'values') {
    const n = filter.values.length;
    if (n === 0) return filter.mode === 'in' ? 'no values' : 'all values';
    const list = n <= 2 ? filter.values.map((v) => shownValue(v, 18)).join(', ') : `${n} values`;
    return (filter.mode === 'in' ? (n === 1 ? 'is ' : 'is one of ') : n === 1 ? 'is not ' : 'is none of ') + list;
  }
  const label = operatorsFor(kind).find((o) => o.op === filter.op)?.label ?? filter.op;
  const count = operands(filter.op);
  if (count === 0) return label;
  if (count === 2) return `${label} ${shownValue(filter.a, 18)} and ${shownValue(filter.b, 18)}`;
  return `${label} ${shownValue(filter.a)}`;
}
