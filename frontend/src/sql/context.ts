// What the SQL around a position is about: whether a table or a column fits there, which tables the statement names, and
// which table a word refers to. Plain text analysis (no parser, no editor), tolerant of statements still being written.

export interface CatalogTable {
  schema: string;
  name: string;
  /** Empty for a view: the tree only knows their names. */
  columns: string[];
  view: boolean;
  /** In the database/schema the connection is using. */
  current: boolean;
}

export interface Token {
  kind: 'word' | 'quoted' | 'string' | 'number' | 'comment' | 'punct';
  text: string;
  from: number;
  to: number;
  /** False for a string or comment that still goes on at its end. */
  closed: boolean;
}

export interface TableRef {
  /** The name as written, outermost first: [table] or [schema, table]; quotes removed. */
  path: string[];
  alias: string | null;
}

export interface Expectation {
  /** `member`: after a dot. `none`: nothing should be suggested (a string, a comment, a new name). */
  kind: 'table' | 'column' | 'keyword' | 'member' | 'none';
  /** The names before the dot, for `member`. */
  qualifier: string[];
  /** Where the word being typed starts. */
  from: number;
  /** The word is being typed inside quotes, so it must not be quoted again. */
  quoted: boolean;
  refs: TableRef[];
  /** Names defined by the statement's WITH clause. */
  ctes: string[];
}

const KEYWORDS = new Set(('add all alter and any as asc between by case check column constraint create cross default delete desc describe distinct drop else end except '
  + 'exists explain fetch for foreign from full group having if ilike in index inner insert intersect into is join key lateral left like limit natural not null offset '
  + 'on or order outer over partition primary recursive references returning right select set table then top truncate union unique update using values view when where with').split(' '));

/** Keywords after which an expression, and so a column, comes next. */
const BEFORE_COLUMN = new Set('select distinct where and or not by having set when then else case like ilike between in using returning on all top'.split(' '));

const WORD_END = /[\p{L}\p{N}_$]*$/u;

export function tokenize(text: string, engine: string): Token[] {
  const mysql = engine === 'MySQL' || engine === 'MariaDB';
  const brackets = engine === 'SQLServer' || engine === 'SQLite';
  const pattern = new RegExp([
    '(?<comment>--[^\\n]*' + (mysql ? '|#[^\\n]*' : '') + '|/\\*[\\s\\S]*?(?:\\*/|$))',
    // in MySQL double quotes make a string, elsewhere an identifier
    "(?<string>'(?:''|" + (mysql ? '\\\\[\\s\\S]|' : '') + "[^'" + (mysql ? '\\\\' : '') + "])*'?" + (mysql ? '|"(?:""|\\\\[\\s\\S]|[^"\\\\])*"?' : '') + ')',
    '(?<quoted>`(?:``|[^`])*`?|"(?:""|[^"\\n])*"?' + (brackets ? '|\\[(?:\\]\\]|[^\\]\\n])*\\]?' : '') + ')',
    '(?<number>\\d+(?:\\.\\d+)?)',
    '(?<word>[\\p{L}_@$][\\p{L}\\p{N}_$]*)',
    '(?<punct><>|!=|<=|>=|\\|\\||::|[^\\s])',
  ].join('|'), 'gu');
  const out: Token[] = [];
  for (const match of text.matchAll(pattern)) {
    const [kind, value] = Object.entries(match.groups!).find(([, v]) => v !== undefined) as [Token['kind'], string];
    let closed = true;
    if (kind === 'comment') closed = value.startsWith('/*') && value.length >= 4 && value.endsWith('*/');
    else if (kind === 'string' || kind === 'quoted') closed = value.length > 1 && value.endsWith(value[0] === '[' ? ']' : value[0]);
    out.push({ kind, text: value, from: match.index, to: match.index + value.length, closed });
  }
  return out;
}

const lower = (t: Token | undefined): string => (t?.kind === 'word' ? t.text.toLowerCase() : '');
const isName = (t: Token | undefined): boolean => !!t && (t.kind === 'quoted' || (t.kind === 'word' && !KEYWORDS.has(t.text.toLowerCase())));
const bare = (t: Token): string => (t.kind === 'quoted' ? t.text.slice(1, t.closed ? -1 : undefined) : t.text);

/** The tokens, without comments, of the statement (between semicolons) that holds the position. */
function statementAt(tokens: Token[], pos: number): Token[] {
  let start = 0;
  let end = tokens.length;
  for (let i = 0; i < tokens.length; i++) {
    if (tokens[i].text !== ';') continue;
    if (tokens[i].to <= pos) start = i + 1;
    else {
      end = i;
      break;
    }
  }
  return tokens.slice(start, end).filter((t) => t.kind !== 'comment');
}

/** The dotted name starting at a token, and the index after it. */
function readName(tokens: Token[], at: number): { path: string[]; next: number } | null {
  if (!isName(tokens[at])) return null;
  const path = [bare(tokens[at])];
  let i = at + 1;
  while (tokens[i]?.text === '.' && isName(tokens[i + 1])) {
    path.push(bare(tokens[i + 1]));
    i += 2;
  }
  return { path, next: i };
}

function tableRefs(tokens: Token[]): TableRef[] {
  const refs: TableRef[] = [];
  for (let i = 0; i < tokens.length; i++) {
    const keyword = lower(tokens[i]);
    if (!['from', 'join', 'into', 'update', 'table', 'describe', 'truncate'].includes(keyword)) continue;
    let at = i + 1;
    for (;;) {
      const name = readName(tokens, at);
      if (!name) break;
      let next = name.next;
      if (lower(tokens[next]) === 'as') next++;
      const alias = isName(tokens[next]) ? bare(tokens[next++]) : null;
      refs.push({ path: name.path, alias });
      // "from a, b" names several
      if ((keyword !== 'from' && keyword !== 'update') || tokens[next]?.text !== ',') break;
      at = next + 1;
    }
  }
  return refs;
}

function cteNames(tokens: Token[]): string[] {
  if (lower(tokens[0]) !== 'with') return [];
  return tokens.filter((t, i) => {
    const before = tokens[i - 1];
    const after = tokens[i + 1];
    return isName(t) && (lower(before) === 'with' || lower(before) === 'recursive' || before?.text === ',') && (lower(after) === 'as' ? tokens[i + 2]?.text === '(' : after?.text === '(');
  }).map(bare);
}

/** The clause the end of these tokens is in, with parentheses opening a level of their own. */
function clauseAt(tokens: Token[]): { clause: string; depth: number } {
  const stack = [''];
  tokens.forEach((t, i) => {
    if (t.text === '(') stack.push(stack[stack.length - 1]);
    else if (t.text === ')') {
      if (stack.length > 1) stack.pop();
    } else {
      const word = lower(t);
      const clause = ({ select: 'select', returning: 'select', from: 'from', join: 'from', on: 'on', where: 'where', having: 'having', set: 'set', group: 'by', order: 'by',
        into: 'into', values: 'values', create: 'create', alter: 'ddl', drop: 'ddl', limit: 'limit', offset: 'limit', with: 'with' } as Record<string, string>)[word]
        // "for update" and "on duplicate key update" are not the statement that updates a table
        ?? (word === 'update' && (i === 0 || tokens[i - 1].text === '(' || tokens[i - 1].text === ')') ? 'update' : undefined);
      if (clause) stack[stack.length - 1] = clause;
    }
  });
  return { clause: stack[stack.length - 1], depth: stack.length - 1 };
}

function kindAfter(before: Token[]): Expectation['kind'] {
  const prev = before[before.length - 1];
  if (!prev) return 'keyword';
  const earlier = before[before.length - 2];
  const first = lower(before[0]);
  const { clause, depth } = clauseAt(before);
  const word = lower(prev);

  if (word && KEYWORDS.has(word)) {
    if (word === 'from') return lower(earlier) === 'distinct' ? 'column' : 'table';
    if (word === 'join' || word === 'into' || word === 'references' || word === 'truncate' || word === 'describe') return 'table';
    if (word === 'desc' && before.length === 1) return 'table';
    if (word === 'update') return clause === 'update' ? 'table' : lower(earlier) === 'key' ? 'column' : 'keyword';
    // after CREATE comes a new name, which nothing can suggest
    if (word === 'table' || word === 'view') return first === 'create' ? 'none' : 'table';
    if (word === 'exists' && first === 'drop') return 'table';
    if (word === 'on' && first === 'create') return 'table';
    if (word === 'as') return depth > 0 ? 'keyword' : 'none';
    return BEFORE_COLUMN.has(word) ? 'column' : 'keyword';
  }
  if (prev.kind === 'punct') {
    if (prev.text === ')') return 'keyword';
    if (prev.text === '*') {
      // a star standing for every column is a value; between two values it multiplies
      const star = !earlier || earlier.text === ',' || earlier.text === '.' || earlier.text === '(' || ['select', 'distinct', 'all'].includes(lower(earlier));
      return star ? 'keyword' : 'column';
    }
    if (prev.text === ',') {
      if (clause === 'from' || clause === 'update') return 'table';
      return ['limit', 'create', 'ddl', 'with'].includes(clause) ? 'keyword' : 'column';
    }
    if (prev.text === '(') return ['from', 'create', 'with'].includes(clause) ? 'keyword' : 'column';
    return 'column';
  }
  // after a value or a name comes a keyword
  return lower(earlier) === 'top' ? 'column' : 'keyword';
}

export function expectationAt(text: string, pos: number, engine: string): Expectation {
  const typed = WORD_END.exec(text.slice(0, pos))![0];
  const from = pos - typed.length;
  const tokens = tokenize(text, engine);
  const inside = tokens.find((t) => t.from < pos && (pos < t.to || (pos === t.to && !t.closed)));
  const quoted = !!tokens.find((t) => t.kind === 'quoted' && t.from === from - 1);
  const end = quoted ? from - 1 : from;
  const statement = statementAt(tokens, end);
  const result: Expectation = { kind: 'none', qualifier: [], from, quoted, refs: tableRefs(statement), ctes: cteNames(statement) };
  if (inside && (inside.kind === 'string' || inside.kind === 'comment')) return result;
  if (/^\d/.test(typed)) return result;

  const before = statement.filter((t) => t.to <= end);
  if (before[before.length - 1]?.text === '.') {
    let i = before.length - 1;
    while (before[i]?.text === '.' && before[i - 1] && (before[i - 1].kind === 'word' || before[i - 1].kind === 'quoted')) {
      result.qualifier.unshift(bare(before[i - 1]));
      i -= 2;
    }
    result.kind = result.qualifier.length > 0 ? 'member' : 'none';
    return result;
  }
  result.kind = kindAfter(before);
  return result;
}

const same = (a: string, b: string): boolean => a.toLowerCase() === b.toLowerCase();

/** The table a name written as [table] or [..., schema, table] means; without a schema the current one comes first. */
export function findTable(catalog: CatalogTable[], path: string[]): CatalogTable | null {
  const name = path[path.length - 1];
  const schema = path.length > 1 ? path[path.length - 2] : null;
  const found = catalog.filter((t) => same(t.name, name) && (schema === null || same(t.schema, schema)));
  // names that differ only in case can both exist: the one written exactly wins
  const rank = (t: CatalogTable): number => (t.current ? 2 : 0) + (t.name === name ? 1 : 0);
  return found.sort((a, b) => rank(b) - rank(a))[0] ?? null;
}

/** The table an alias or a (possibly qualified) name stands for inside a statement. */
export function resolve(catalog: CatalogTable[], refs: TableRef[], path: string[]): CatalogTable | null {
  if (path.length === 1) {
    const aliased = refs.find((r) => r.alias !== null && same(r.alias, path[0]));
    if (aliased) return findTable(catalog, aliased.path);
  }
  return findTable(catalog, path);
}

/** The table the word at a position refers to (its name or an alias of it), with where that word is. */
export function tableAt(text: string, pos: number, engine: string, catalog: CatalogTable[]): { table: CatalogTable; from: number; to: number } | null {
  const statement = statementAt(tokenize(text, engine), pos);
  const index = statement.findIndex((t) => t.from <= pos && pos <= t.to && isName(t));
  if (index < 0) return null;
  const token = statement[index];
  let start = index;
  while (statement[start - 1]?.text === '.' && isName(statement[start - 2])) start -= 2;
  const path = statement.slice(start, index + 1).filter((t) => t.text !== '.').map(bare);
  const refs = tableRefs(statement);

  // a name followed by "(" is a function, except where a table is followed by its column list
  if (statement[index + 1]?.text === '(' && !['into', 'table', 'references'].includes(lower(statement[start - 1]))) return null;
  // a word on its own that is a column of a table in the statement means the column
  if (path.length === 1 && !refs.some((r) => (r.path.length === 1 && same(r.path[0], path[0])) || (r.alias !== null && same(r.alias, path[0])))
    && refs.some((r) => findTable(catalog, r.path)?.columns.some((c) => same(c, path[0])))) return null;

  const table = resolve(catalog, refs, path);
  return table ? { table, from: token.from, to: token.to } : null;
}
