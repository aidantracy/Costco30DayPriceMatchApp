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
 */
export function readReceipts(receipts: OcrElement[][][], today: string): ReadReceipt[] {
  const out: ReadReceipt[] = [];
  const byId = new Map<string, number>();
  for (const pages of receipts) {
    const rows = receiptRows(pages);
    const receipt = parseWarehouseReceipt(rows);
    const found = problems(receipt, recheck(receipt, receipt.items));
    const id = receipt.receiptId;
    if (id && id.date > today) found.push('The receipt date is in the future.');
    if (receipt.items.length === 0) found.push('No items were found on this receipt.');
    const read = { receipt, problems: found, rows };
    if (!id) {
      out.push(read);
      continue;
    }
    // Read twice: keep the reading with fewer problems.
    const key = `${id.warehouse}-${id.terminal}-${id.transaction}-${id.date}`;
    const at = byId.get(key);
    if (at === undefined) {
      byId.set(key, out.length);
      out.push(read);
    } else if (found.length < out[at].problems.length) {
      out[at] = read;
    }
  }
  return out;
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
