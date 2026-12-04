import type { ReceiptBatchIn } from '../api/types';
import { mergeScreenshots } from '../parsing/merge';
import { assembleRows } from '../parsing/rows';
import { rowsInOrder } from '../parsing/stream';
import type { OcrElement, ParsedReceipt } from '../parsing/types';
import { parseWarehouseReceipt } from '../parsing/warehouseReceipt';
import { problems, recheck, toBatch } from './receipt';

// The receipt window's own title and buttons, which stay on screen while the receipt scrolls.
const WINDOW_TEXT = /^(in-warehouse receipt|gas station receipt|print receipt|close)$/i;

/** A receipt read whole in layout order: its pieces of text have no position (-1). */
const inLayoutOrder = (pages: OcrElement[][]) =>
  pages.length === 1 && pages[0].length > 0 && pages[0].every((e) => e.frame?.left === -1);

/** The receipt's rows from the pages read in the Costco app, in order, overlaps joined. */
export function receiptRows(pages: OcrElement[][]): string[] {
  if (inLayoutOrder(pages)) {
    return rowsInOrder(pages[0].map((e) => e.text).filter((t) => !WINDOW_TEXT.test(t.trim())));
  }
  return mergeScreenshots(
    pages.map((page) =>
      assembleRows(
        page.filter((e) => !WINDOW_TEXT.test(e.text.trim())),
        { tallByFirstLine: true },
      ),
    ),
  );
}

/** One receipt read from the Costco app, with what's wrong with it, if anything. */
export interface ReadReceipt {
  receipt: ParsedReceipt;
  /** Plain-language problems; empty when the receipt adds up and can be saved. */
  problems: string[];
  /** The rows the parser saw, for checking a receipt that didn't read cleanly (phone only). */
  rows: string[];
}

/**
 * Parses receipts read from the Costco app (each as its pages in scroll order) with the same
 * parser as screenshots. A receipt read twice is kept once, the cleaner reading.
 *
 * A recording also reads each receipt whole in layout order. That reading often has the
 * receipt's bottom (which scrolling can miss) but can lack lines in the middle, so it is used to
 * finish a scrolled reading: the rows after the last row both readings share are added. On its
 * own it only counts when it adds up.
 */
export function readReceipts(receipts: OcrElement[][][], today: string): ReadReceipt[] {
  const out: ReadReceipt[] = [];
  const byId = new Map<string, number>();
  const layout: string[][] = [];
  for (const pages of receipts) {
    if (inLayoutOrder(pages)) {
      layout.push(receiptRows(pages));
      continue;
    }
    const read = readRows(receiptRows(pages), today);
    const key = idKey(read);
    if (!key) {
      out.push(read);
      continue;
    }
    // Read twice: keep the reading with fewer problems.
    const at = byId.get(key);
    if (at === undefined) {
      byId.set(key, out.length);
      out.push(read);
    } else if (read.problems.length < out[at].problems.length) {
      out[at] = read;
    }
  }
  for (const rows of layout) {
    const whole = readRows(rows, today);
    const key = idKey(whole);
    if (!key) continue;
    const at = byId.get(key);
    if (at === undefined) {
      if (whole.problems.length === 0) {
        byId.set(key, out.length);
        out.push(whole);
      }
      continue;
    }
    const current = out[at];
    if (current.problems.length === 0) continue;
    const joined = finish(current.rows, rows);
    const finished = joined ? readRows(joined, today) : null;
    if (finished && finished.problems.length < current.problems.length) out[at] = finished;
    else if (whole.problems.length === 0) out[at] = whole;
  }
  return out;
}

function readRows(rows: string[], today: string): ReadReceipt {
  const receipt = parseWarehouseReceipt(rows);
  const found = problems(receipt, recheck(receipt, receipt.items));
  const id = receipt.receiptId;
  if (id && id.date > today) found.push('The receipt date is in the future.');
  if (receipt.items.length === 0) found.push('No items were found on this receipt.');
  return { receipt, problems: found, rows };
}

function idKey(read: ReadReceipt): string | null {
  const id = read.receipt.receiptId;
  return id ? `${id.warehouse}-${id.terminal}-${id.transaction}-${id.date}` : null;
}

/**
 * The scrolled rows, then the layout-order rows after the last row they share. Null when they
 * share none.
 */
function finish(scrolled: string[], layout: string[]): string[] | null {
  for (let i = scrolled.length - 1; i >= 0; i--) {
    const j = layout.lastIndexOf(scrolled[i]);
    if (j >= 0) return [...scrolled.slice(0, i + 1), ...layout.slice(j + 1)];
  }
  return null;
}

/** One import request for every receipt that adds up. Null when none do. */
export function toReceiptsBatch(receipts: ReadReceipt[], today: string): ReceiptBatchIn | null {
  const batches = receipts
    .filter((r) => r.problems.length === 0)
    .map((r) => toBatch(r.receipt, r.receipt.items, today, 'sync'))
    .filter((b): b is ReceiptBatchIn => b !== null);
  if (batches.length === 0) return null;
  return { source: 'sync', receipts: batches.flatMap((b) => b.receipts) };
}
