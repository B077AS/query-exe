import type { DiagramData } from './api';

// The ER diagram as a standalone picture. On screen the cards are HTML (DiagramDialog.vue), which cannot be saved as it is,
// so this draws the same diagram as pure SVG: a visual change to the cards has to be made in both places.

export const CARD_W = 232;
export const HEAD_H = 30;
export const ROW_H = 22;
export const PAD_Y = 6;
export const STUB = 20;

export const heightOf = (table: DiagramData['tables'][number]): number => HEAD_H + table.columns.length * ROW_H + PAD_Y;

export interface DiagramScene {
  tables: DiagramData['tables'];
  pos: Record<string, { x: number; y: number }>;
  lines: { d: string; childMark: string; parentMark: string }[];
}

export interface DiagramImage { svg: string; width: number; height: number }

// room around the cards; sideways it must also hold the lines that loop out of a card's side
const MARGIN_X = 64;
const MARGIN_Y = 32;
// a canvas beyond these sizes comes out empty or exhausts memory
const MAX_SIDE = 16384;
const MAX_AREA = 64_000_000;

/** The current theme as plain #rrggbb colours: other programs do not understand CSS variables or color-mix(). */
function theme() {
  const probe = document.body.appendChild(document.createElement('span'));
  const ctx = document.createElement('canvas').getContext('2d', { willReadFrequently: true })!;
  const color = (name: string): string => {
    probe.style.color = `var(${name})`;
    ctx.fillStyle = getComputedStyle(probe).color;
    ctx.fillRect(0, 0, 1, 1);
    const [r, g, b] = ctx.getImageData(0, 0, 1, 1).data;
    return '#' + [r, g, b].map((v) => v.toString(16).padStart(2, '0')).join('');
  };
  try {
    const root = getComputedStyle(document.documentElement);
    return {
      bg: color('--bg'), card: color('--bg-raised'), head: color('--accent-tint'), border: color('--border'),
      strong: color('--border-strong'), text: color('--text'), text3: color('--text-3'), key: color('--warn'),
      font: root.getPropertyValue('--font').trim(), mono: root.getPropertyValue('--mono').trim(),
    };
  } finally {
    probe.remove();
  }
}

const escape = (text: string): string =>
  text.replace(/[^\t\n\r\x20-퟿-�\u{10000}-\u{10FFFF}]/gu, '')
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');

/** Cuts a text with an ellipsis to fit `max` pixels (SVG has no text-overflow). */
function fitter() {
  const ctx = document.createElement('canvas').getContext('2d')!;
  return (text: string, font: string, max: number): { text: string; width: number } => {
    ctx.font = font;
    let width = ctx.measureText(text).width;
    if (width <= max) return { text, width };
    const chars = [...text];
    let cut = text;
    while (chars.length && width > max) {
      chars.pop();
      cut = chars.join('') + '…';
      width = ctx.measureText(cut).width;
    }
    return { text: cut, width };
  };
}

/** The whole diagram, whatever part of it is on screen, in the colours of the current theme. */
export function diagramSvg(scene: DiagramScene, keyIcon: string): DiagramImage {
  const c = theme();
  const fit = fitter();
  const placed = scene.tables.map((t) => ({ t, p: scene.pos[t.name], h: heightOf(t) }));
  const left = Math.floor(Math.min(...placed.map((i) => i.p.x)) - MARGIN_X);
  const top = Math.floor(Math.min(...placed.map((i) => i.p.y)) - MARGIN_Y);
  const width = Math.ceil(Math.max(...placed.map((i) => i.p.x + CARD_W)) + MARGIN_X) - left;
  const height = Math.ceil(Math.max(...placed.map((i) => i.p.y + i.h)) + MARGIN_Y) - top;

  const text = (x: number, y: number, value: string, size: number, fill: string, font: string, extra = ''): string =>
    `<text x="${x}" y="${y}" dominant-baseline="central" font-family="${escape(font)}" font-size="${size}" fill="${fill}"${extra}>${escape(value)}</text>`;

  const wires = scene.lines.map((l) => `<path d="${l.d}"/><path d="${l.childMark}"/><path d="${l.parentMark}"/>`).join('');

  const cards = placed.map(({ t, p, h }) => {
    const r = 6;
    const title = fit(t.name, `600 12.5px ${c.font}`, CARD_W - 20).text;
    const rows = t.columns.map((column, i) => {
      const y = HEAD_H + i * ROW_H;
      const mid = y + ROW_H / 2;
      const weight = column.primaryKey ? 600 : 400;
      const type = fit(column.type, `10.5px ${c.mono}`, 90);
      const name = fit(column.name, `${weight} 11.5px ${c.mono}`, CARD_W - 27 - 6 - type.width - 10);
      return (i ? `<line x1="1" x2="${CARD_W - 1}" y1="${y}" y2="${y}" stroke="${c.border}" stroke-opacity="0.5"/>` : '')
        + (column.primaryKey ? `<path d="${keyIcon}" fill="${c.key}" transform="translate(8 ${mid - 6.5}) scale(${13 / 24})"/>` : '')
        + text(27, mid, name.text, 11.5, c.text, c.mono, ` font-weight="${weight}"`)
        + text(CARD_W - 10, mid, type.text, 10.5, c.text3, c.mono, ' text-anchor="end"');
    }).join('');
    return `<g transform="translate(${p.x} ${p.y})">`
      + `<rect width="${CARD_W}" height="${h}" rx="${r}" fill="${c.card}"/>`
      + `<path d="M0,${HEAD_H} V${r} Q0,0 ${r},0 H${CARD_W - r} Q${CARD_W},0 ${CARD_W},${r} V${HEAD_H} Z" fill="${c.head}"/>`
      + `<line x1="0" x2="${CARD_W}" y1="${HEAD_H - 0.5}" y2="${HEAD_H - 0.5}" stroke="${c.border}"/>`
      + text(10, HEAD_H / 2, title, 12.5, c.text, c.font, ' font-weight="600"')
      + rows
      + `<rect x="0.5" y="0.5" width="${CARD_W - 1}" height="${h - 1}" rx="${r}" fill="none" stroke="${c.strong}"/>`
      + '</g>';
  }).join('');

  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="${left} ${top} ${width} ${height}">`
    + `<rect x="${left}" y="${top}" width="${width}" height="${height}" fill="${c.bg}"/>`
    + `<g fill="none" stroke="${c.text3}" stroke-width="1.4">${wires}</g>`
    + cards
    + '</svg>';
  return { svg, width, height };
}

/** The picture as a PNG (base64), at twice its size so small text stays sharp, or less when that would be too large. */
export async function diagramPng({ svg, width, height }: DiagramImage): Promise<{ base64: string; scale: number }> {
  const scale = Math.min(2, MAX_SIDE / width, MAX_SIDE / height, Math.sqrt(MAX_AREA / (width * height)));
  const w = Math.max(1, Math.floor(width * scale));
  const h = Math.max(1, Math.floor(height * scale));
  const image = new Image();
  // the SVG states its final pixel size, so it is drawn sharp instead of being stretched afterwards
  const sized = svg.replace(`width="${width}" height="${height}"`, `width="${w}" height="${h}"`);
  image.src = 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(sized);
  await image.decode();
  const canvas = document.createElement('canvas');
  canvas.width = w;
  canvas.height = h;
  canvas.getContext('2d')!.drawImage(image, 0, 0, w, h);
  const url = canvas.toDataURL('image/png');
  const base64 = url.slice(url.indexOf(',') + 1);
  if (!url.startsWith('data:image/png') || !base64) throw new Error('The diagram is too large for a PNG. Save it as SVG instead.');
  return { base64, scale };
}
