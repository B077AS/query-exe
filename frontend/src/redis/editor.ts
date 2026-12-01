// The command editor of a Redis tab: colouring, and suggestions for command and key names.
import type { Completion, CompletionContext, CompletionResult, CompletionSource } from '@codemirror/autocomplete';
import { LanguageSupport, StreamLanguage } from '@codemirror/language';

/** One command per line: the first word is the command; lines starting with # are comments. */
const language = StreamLanguage.define<{ first: boolean }>({
  startState: () => ({ first: true }),
  token(stream, state) {
    if (stream.sol()) state.first = true;
    if (stream.eatSpace()) return null;
    if (state.first && stream.peek() === '#') {
      stream.skipToEnd();
      return 'comment';
    }
    if (state.first) {
      stream.eatWhile(/\S/);
      state.first = false;
      return 'keyword';
    }
    if (stream.match(/^"(?:\\.|[^"\\])*"?/) || stream.match(/^'(?:\\.|[^'\\])*'?/)) return 'string';
    if (stream.match(/^-?\d+(\.\d+)?(?=\s|$)/)) return 'number';
    stream.eatWhile(/\S/);
    return null;
  },
});

export const redisLanguage = new LanguageSupport(language);

const COMMANDS: [string, string][] = Object.entries({
  APPEND: 'key value', AUTH: '[username] password', BITCOUNT: 'key [start end]', BLPOP: 'key [key ...] timeout', BRPOP: 'key [key ...] timeout',
  CLIENT: 'LIST | INFO | KILL', CONFIG: 'GET parameter', COPY: 'source destination', DBSIZE: '', DECR: 'key', DECRBY: 'key decrement',
  DEL: 'key [key ...]', DISCARD: '', ECHO: 'message', EVAL: 'script numkeys [key ...] [arg ...]', EXEC: '', EXISTS: 'key [key ...]',
  EXPIRE: 'key seconds', EXPIREAT: 'key unix-time-seconds', EXPIRETIME: 'key', FLUSHALL: '', FLUSHDB: '', GET: 'key', GETDEL: 'key',
  GETEX: 'key [EX seconds]', GETRANGE: 'key start end', HDEL: 'key field [field ...]', HEXISTS: 'key field', HGET: 'key field', HGETALL: 'key',
  HINCRBY: 'key field increment', HKEYS: 'key', HLEN: 'key', HMGET: 'key field [field ...]', HSCAN: 'key cursor [MATCH pattern]',
  HSET: 'key field value [field value ...]', HVALS: 'key', INCR: 'key', INCRBY: 'key increment', INFO: '[section]', KEYS: 'pattern (slow on large databases)',
  LINDEX: 'key index', LINSERT: 'key BEFORE|AFTER pivot element', LLEN: 'key', LPOP: 'key [count]', LPUSH: 'key element [element ...]',
  LRANGE: 'key start stop', LREM: 'key count element', LSET: 'key index element', LTRIM: 'key start stop', MEMORY: 'USAGE key', MGET: 'key [key ...]',
  MSET: 'key value [key value ...]', MULTI: '', OBJECT: 'ENCODING key', PERSIST: 'key', PEXPIRE: 'key milliseconds', PING: '', PTTL: 'key',
  PUBLISH: 'channel message', RENAME: 'key newkey', RPOP: 'key [count]', RPUSH: 'key element [element ...]', SADD: 'key member [member ...]',
  SCAN: 'cursor [MATCH pattern] [COUNT count]', SCARD: 'key', SDIFF: 'key [key ...]', SELECT: 'index', SET: 'key value [EX seconds]',
  SETEX: 'key seconds value', SETNX: 'key value', SINTER: 'key [key ...]', SISMEMBER: 'key member', SLOWLOG: 'GET [count]', SMEMBERS: 'key',
  SPOP: 'key [count]', SREM: 'key member [member ...]', SSCAN: 'key cursor [MATCH pattern]', STRLEN: 'key', SUNION: 'key [key ...]', TTL: 'key',
  TYPE: 'key', UNLINK: 'key [key ...]', UNWATCH: '', WATCH: 'key [key ...]', XADD: 'key * field value [field value ...]', XDEL: 'key id [id ...]',
  XINFO: 'STREAM key', XLEN: 'key', XRANGE: 'key start end [COUNT count]', XREVRANGE: 'key end start [COUNT count]',
  ZADD: 'key score member [score member ...]', ZCARD: 'key', ZCOUNT: 'key min max', ZINCRBY: 'key increment member',
  ZRANGE: 'key start stop [WITHSCORES]', ZRANGEBYSCORE: 'key min max [WITHSCORES]', ZRANK: 'key member', ZREM: 'key member [member ...]',
  ZREVRANGE: 'key start stop [WITHSCORES]', ZSCAN: 'key cursor [MATCH pattern]', ZSCORE: 'key member',
});

/** Command names at the start of a line, the names of the loaded keys after it; `keys` is read on every call. */
export function redisCompletions(keys: () => string[]): CompletionSource {
  return (context: CompletionContext): CompletionResult | null => {
    const line = context.state.doc.lineAt(context.pos);
    const before = line.text.slice(0, context.pos - line.from);
    if (before.trimStart().startsWith('#')) return null;
    const word = /\S*$/.exec(before)![0];
    if (word === '' && !context.explicit) return null;
    const isCommand = before.slice(0, before.length - word.length).trim() === '';
    const options: Completion[] = isCommand
      ? COMMANDS.map(([label, detail]) => ({ label, detail, type: 'keyword', apply: label + (detail ? ' ' : '') }))
      : keys().map((label) => ({ label, type: 'variable' }));
    return options.length > 0 ? { from: context.pos - word.length, options, validFor: /^\S*$/ } : null;
  };
}
