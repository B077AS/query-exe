// Exact decimal arithmetic on cell texts. The grid holds every value as the text Java produced, and going through a double
// would round BIGINT keys and add noise to money ("0.1 + 0.2"), so numbers are compared and summed as scaled integers.

/** The value `n / 10^s`, with `s >= 0`. */
export interface Dec {
  n: bigint;
  s: number;
}

const NUMBER = /^\s*([+-])?(\d*)(?:\.(\d*))?(?:[eE]([+-]?\d{1,4}))?\s*$/;
/** Beyond this a text is not treated as a number: no real column needs it, and 10^(huge) would freeze the page. */
const MAX_SCALE = 1000;

const POWERS: bigint[] = [1n];
function pow10(e: number): bigint {
  for (let i = POWERS.length; i <= e; i++) POWERS[i] = POWERS[i - 1] * 10n;
  return POWERS[e];
}

/** The number a text spells (plain or in E notation), or null: NaN, Infinity and anything else that is not a finite number. */
export function parseDec(text: string): Dec | null {
  const m = NUMBER.exec(text);
  if (!m) return null;
  const whole = m[2];
  const fraction = m[3] ?? '';
  if (whole === '' && fraction === '') return null;
  const exponent = m[4] ? Number(m[4]) : 0;
  if (Math.abs(exponent) > MAX_SCALE || whole.length + fraction.length > MAX_SCALE) return null;
  let n = BigInt(whole + fraction);
  if (m[1] === '-') n = -n;
  let s = fraction.length - exponent;
  if (s < 0) {
    n *= pow10(-s);
    s = 0;
  }
  return { n, s };
}

export function compareDec(a: Dec, b: Dec): number {
  const x = a.s < b.s ? a.n * pow10(b.s - a.s) : a.n;
  const y = b.s < a.s ? b.n * pow10(a.s - b.s) : b.n;
  return x < y ? -1 : x > y ? 1 : 0;
}

export function addDec(a: Dec, b: Dec): Dec {
  if (a.s === b.s) return { n: a.n + b.n, s: a.s };
  const s = Math.max(a.s, b.s);
  return { n: a.n * pow10(s - a.s) + b.n * pow10(s - b.s), s };
}

/** `n / d` rounded half away from zero; `d` is positive. */
function roundedDiv(n: bigint, d: bigint): bigint {
  const abs = n < 0n ? -n : n;
  const q = (abs * 2n + d) / (d * 2n);
  return n < 0n ? -q : q;
}

/** `a / count` with `scale` decimal places. */
export function divDec(a: Dec, count: number, scale: number): Dec {
  const s = Math.max(scale, a.s);
  return { n: roundedDiv(a.n * pow10(s - a.s), BigInt(count)), s };
}

/** Rounds to at most `digits` significant digits (for REAL and DOUBLE columns, whose further digits are noise). */
export function toSignificant(a: Dec, digits: number): Dec {
  const length = (a.n < 0n ? -a.n : a.n).toString().length;
  const drop = Math.min(length - digits, a.s);
  return drop > 0 ? { n: roundedDiv(a.n, pow10(drop)), s: a.s - drop } : a;
}

/** Removes trailing zeros of the fraction, keeping at least `keep` decimal places. */
export function trimDec(a: Dec, keep = 0): Dec {
  let { n, s } = a;
  while (s > keep && n % 10n === 0n) {
    n /= 10n;
    s--;
  }
  return { n, s };
}

/** The plain text of a number: `-1234.50`. What goes to the clipboard. */
export function plainDec(a: Dec): string {
  const digits = (a.n < 0n ? -a.n : a.n).toString().padStart(a.s + 1, '0');
  const whole = digits.slice(0, digits.length - a.s);
  return (a.n < 0n ? '-' : '') + whole + (a.s > 0 ? '.' + digits.slice(-a.s) : '');
}

const decimalMark = new Intl.NumberFormat().formatToParts(1.5).find((p) => p.type === 'decimal')?.value ?? '.';

/** The number as shown to people: grouped and with the decimal mark of the system, like the row counts next to it. */
export function showDec(a: Dec): string {
  const [whole, fraction] = plainDec(a).replace('-', '').split('.');
  return (a.n < 0n ? '-' : '') + BigInt(whole).toLocaleString() + (fraction ? decimalMark + fraction : '');
}
