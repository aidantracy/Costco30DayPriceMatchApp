import type { OcrElement } from './types';

/**
 * Rebuilds receipt rows from recognized text. Text engines often split one printed
 * row into separate pieces per column (item number, description, price), so pieces
 * whose vertical centers fall within three quarters of a line height of the row are
 * joined, left to right. That is wide enough for an item number printed between the two
 * lines of a wrapped description, and narrow enough to keep neighboring rows apart (rows
 * are about two line heights apart). Pieces without a box are kept as rows, in order.
 */
export function assembleRows(
  elements: OcrElement[],
  options: { tallByFirstLine?: boolean } = {},
): string[] {
  const boxed = elements.filter((e) => e.frame && e.text.trim());
  const unboxed = elements.filter((e) => !e.frame && e.text.trim());
  if (boxed.length === 0) {
    return unboxed.map((e) => normalizeSpaces(e.text));
  }

  const heights = boxed.map((e) => e.frame!.bottom - e.frame!.top).sort((a, b) => a - b);
  // With tall elements in the mix, the middle height overstates a line; a lower one doesn't.
  const pick = options.tallByFirstLine ? 0.25 : 0.5;
  const medianHeight = heights[Math.floor(heights.length * pick)] || 1;
  const tolerance = medianHeight * 0.75;
  // Text read from the Costco app comes as whole elements, so a wrapped description or a
  // price over its tax flag is one tall element. Its row is its first line, not its middle.
  const middle = (e: OcrElement): number =>
    options.tallByFirstLine && e.frame!.bottom - e.frame!.top > medianHeight * 1.5
      ? e.frame!.top + medianHeight / 2
      : center(e);
  const rowMiddle = (row: OcrElement[]): number =>
    row.reduce((sum, e) => sum + middle(e), 0) / row.length;

  const sorted = [...boxed].sort((a, b) => middle(a) - middle(b));
  const rows: OcrElement[][] = [];
  for (const el of sorted) {
    const row = rows[rows.length - 1];
    if (row && Math.abs(middle(el) - rowMiddle(row)) <= tolerance) {
      row.push(el);
    } else {
      rows.push([el]);
    }
  }
  return rows.map((row) =>
    normalizeSpaces(
      row
        .sort((a, b) => a.frame!.left - b.frame!.left)
        .map((e) => e.text)
        .join(' '),
    ),
  );
}

function center(e: OcrElement): number {
  return (e.frame!.top + e.frame!.bottom) / 2;
}

export function normalizeSpaces(text: string): string {
  return text.replace(/\s+/g, ' ').trim();
}
