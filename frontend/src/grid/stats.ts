// Aggregates over cells of a result: what the status bar and the column summary show.
import type { GridColumn, GridRow } from '../api';
import { addDec, compareDec, divDec, parseDec, plainDec, showDec, toSignificant, trimDec, type Dec } from './decimal';
import { kindOf } from './filter';

/** A figure as shown, and as copied. */
export interface Figure {
  text: string;
  raw: string;
}

export interface Stats {
  /** Cells that hold a value. */
  count: number;
  nulls: number;
  distinct: number;
  /** Over the numeric cells; null when there is none. */
  sum: Figure | null;
  avg: Figure | null;
  median: Figure | null;
  /** Over numbers, or over dates and times when the cells hold no numbers. */
  min: Figure | null;
  max: Figure | null;
}

// java.sql.Types: FLOAT, REAL, DOUBLE
const APPROXIMATE = new Set([6, 7, 8]);

const figure = (d: Dec): Figure => ({ text: showDec(d), raw: plainDec(d) });
const asText = (v: string): Figure => ({ text: v, raw: v });

/**
 * Sum, average, minimum, maximum (and optionally the median) of the cells where the given rows and columns cross. As in a
 * spreadsheet, cells of text columns are counted but not added up, even when they look like numbers (codes, phone numbers).
 */
export function summarize(rows: GridRow[], columns: GridColumn[], cols: number[], withMedian = false): Stats {
  let count = 0;
  let nulls = 0;
  const seen = new Set<string>();
  const numbers: Dec[] = [];
  let sum: Dec = { n: 0n, s: 0 };
  let summed = 0;
  let low: Dec | null = null;
  let high: Dec | null = null;
  let first: string | null = null;
  let last: string | null = null;
  let approximate = false;

  for (const col of cols) {
    const kind = kindOf(columns[col]);
    if (APPROXIMATE.has(columns[col].sqlType)) approximate = true;
    for (const row of rows) {
      const value = row.c[col];
      if (value === null) {
        nulls++;
        continue;
      }
      count++;
      seen.add(value);
      if (kind === 'number') {
        const n = parseDec(value); // NaN and Infinity are values, but nothing to add up
        if (!n) continue;
        summed++;
        sum = addDec(sum, n);
        if (!low || compareDec(n, low) < 0) low = n;
        if (!high || compareDec(n, high) > 0) high = n;
        if (withMedian) numbers.push(n);
      } else if (kind === 'temporal' && value !== '') {
        if (first === null || value < first) first = value;
        if (last === null || value > last) last = value;
      }
    }
  }

  const tidy = (d: Dec): Dec => (approximate ? trimDec(toSignificant(d, 15)) : d);
  // an average gets a few more places than the values have, without a tail of zeros
  const mean = (d: Dec, by: number): Dec => {
    const q = divDec(d, by, Math.max(d.s, Math.min(d.s + 4, 6)));
    return approximate ? tidy(q) : trimDec(q, d.s);
  };
  let median: Figure | null = null;
  if (numbers.length > 0) {
    numbers.sort(compareDec);
    const mid = numbers.length >> 1;
    median = figure(numbers.length % 2 === 1 ? tidy(numbers[mid]) : mean(addDec(numbers[mid - 1], numbers[mid]), 2));
  }

  return {
    count,
    nulls,
    distinct: seen.size,
    sum: summed ? figure(tidy(sum)) : null,
    avg: summed ? figure(mean(sum, summed)) : null,
    median,
    min: low ? figure(low) : first !== null ? asText(first) : null,
    max: high ? figure(high) : last !== null ? asText(last) : null,
  };
}
