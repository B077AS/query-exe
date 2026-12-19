// Just enough Markdown for release notes: headings, bullet lists, paragraphs, **bold** and `code`. Everything is returned as data (never
// HTML), so the page draws it with normal templates and nothing a release author writes can run.

export interface Span {
  text: string;
  bold?: boolean;
  code?: boolean;
}
export type Block =
  | { kind: 'heading'; spans: Span[] }
  | { kind: 'list'; items: Span[][] }
  | { kind: 'paragraph'; spans: Span[] };

export function spans(text: string): Span[] {
  const plain = text.replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1').replace(/<\/?[a-z][^>]*>/gi, '');
  const out: Span[] = [];
  const pattern = /\*\*([^*]+)\*\*|`([^`]+)`/g;
  let last = 0;
  for (let m = pattern.exec(plain); m; m = pattern.exec(plain)) {
    if (m.index > last) out.push({ text: plain.slice(last, m.index) });
    out.push(m[1] !== undefined ? { text: m[1], bold: true } : { text: m[2], code: true });
    last = m.index + m[0].length;
  }
  if (last < plain.length) out.push({ text: plain.slice(last) });
  return out;
}

export function parseMarkdown(body: string): Block[] {
  const blocks: Block[] = [];
  let list: Span[][] | null = null;
  let paragraph: string[] = [];
  const endParagraph = () => {
    if (paragraph.length) blocks.push({ kind: 'paragraph', spans: spans(paragraph.join(' ')) });
    paragraph = [];
  };
  for (const raw of body.replace(/<!--[\s\S]*?-->/g, '').split(/\r?\n/)) {
    const line = raw.trimEnd();
    const heading = /^#{1,6}\s+(.*)$/.exec(line);
    const item = /^\s*[-*+]\s+(.*)$/.exec(line);
    if (heading || item || !line.trim()) {
      endParagraph();
      if (!item) list = null;
    }
    if (heading) {
      blocks.push({ kind: 'heading', spans: spans(heading[1]) });
    } else if (item) {
      if (!list) {
        list = [];
        blocks.push({ kind: 'list', items: list });
      }
      list.push(spans(item[1]));
    } else if (line.trim()) {
      paragraph.push(line.trim());
    }
  }
  endParagraph();
  return blocks;
}
