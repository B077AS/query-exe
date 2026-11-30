import type { Completion, CompletionContext, CompletionResult, CompletionSource } from '@codemirror/autocomplete';
import { keywordCompletionSource, type SQLDialect } from '@codemirror/lang-sql';
import { expectationAt, findTable, resolve, type CatalogTable, type Expectation } from './context';

// Suggestions ordered by what fits where the caret is: tables after FROM or JOIN, columns where an expression goes,
// keywords after a name. The boosts rank the kinds against each other when they match what was typed equally well.

/** An identifier written the way the engine wants it when a plain name would not do (spaces, capitals on PostgreSQL, ...). */
export function quoteName(name: string, engine: string): string {
  const plain = engine === 'PostgreSQL' ? /^[a-z_][a-z\d_$]*$/ : /^[A-Za-z_][\w$]*$/;
  if (plain.test(name)) return name;
  if (engine === 'MySQL' || engine === 'MariaDB') return '`' + name.replace(/`/g, '``') + '`';
  if (engine === 'SQLServer') return '[' + name.replace(/]/g, ']]') + ']';
  return '"' + name.replace(/"/g, '""') + '"';
}

function suggestions(expected: Expectation, catalog: CatalogTable[], engine: string): Completion[] {
  const out: Completion[] = [];
  const seen = new Set<string>();
  const add = (label: string, type: string, boost: number, detail?: string, apply?: string): void => {
    const key = `${type}:${apply ?? label}`;
    if (seen.has(key)) return;
    seen.add(key);
    const written = apply ?? quoteName(label, engine);
    out.push({ label, type, boost, detail, apply: expected.quoted ? label : written });
  };
  const addColumns = (table: CatalogTable, boost: number): void => table.columns.forEach((c) => add(c, 'property', boost, table.name));
  const addTable = (table: CatalogTable, boost: number): void => add(table.name, table.view ? 'interface' : 'class', boost, table.view ? 'view' : 'table');
  const schemas = [...new Set(catalog.map((t) => t.schema))];

  if (expected.kind === 'member') {
    const table = resolve(catalog, expected.refs, expected.qualifier);
    if (table) addColumns(table, 60);
    const schema = expected.qualifier[expected.qualifier.length - 1].toLowerCase();
    catalog.filter((t) => t.schema.toLowerCase() === schema).forEach((t) => addTable(t, 50));
  } else if (expected.kind === 'table') {
    expected.ctes.forEach((name) => add(name, 'class', 70, 'with'));
    catalog.filter((t) => t.current).forEach((t) => addTable(t, 60));
    schemas.filter((s) => s !== '').forEach((s) => add(s, 'namespace', 20, 'schema'));
    // tables elsewhere are found by their name too, and written with their schema
    catalog.filter((t) => !t.current && t.schema !== '').forEach((t) => add(t.name, t.view ? 'interface' : 'class', 0, t.schema, `${quoteName(t.schema, engine)}.${quoteName(t.name, engine)}`));
  } else if (expected.kind === 'column') {
    const used = expected.refs.map((r) => findTable(catalog, r.path)).filter((t): t is CatalogTable => !!t);
    if (used.length > 0) used.forEach((t) => addColumns(t, 60));
    // no table named yet (SELECT is often written first): every column of the current schema, a little lower
    else catalog.filter((t) => t.current).forEach((t) => addColumns(t, 30));
    expected.refs.forEach((r) => add(r.alias ?? r.path[r.path.length - 1], 'variable', 20, r.alias ? r.path.join('.') : 'table'));
  }
  return out;
}

/** The completion source of an editor; `catalog` is read on every call, so a reloaded schema shows up at once. */
export function sqlCompletions(dialect: () => SQLDialect, engine: () => string, catalog: () => CatalogTable[]): CompletionSource {
  return (context: CompletionContext): CompletionResult | null => {
    const expected = expectationAt(context.state.doc.toString(), context.pos, engine());
    if (expected.kind === 'none') return null;
    // nothing pops up on its own until something is typed, or a dot asks for what is inside
    if (!context.explicit && expected.from === context.pos && expected.kind !== 'member') return null;
    const options = suggestions(expected, catalog(), engine());
    // where a table is wanted no keyword is: "or" after FROM means orders, not OR
    if ((expected.kind === 'column' || expected.kind === 'keyword') && !expected.quoted) {
      const keywords = keywordCompletionSource(dialect(), true)(context) as CompletionResult | null;
      // among the columns keywords still come (IS NULL, CASE) but below them, even when typed out in full
      const boost = expected.kind === 'keyword' ? 0 : -99;
      keywords?.options.forEach((o) => options.push({ ...o, boost }));
    }
    return options.length > 0 ? { from: expected.from, options, validFor: /^[\p{L}\p{N}_$]*$/u } : null;
  };
}
