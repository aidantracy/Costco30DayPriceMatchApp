import { MISREAD_RECEIPT, SIMPLE_RECEIPT } from '../../parsing/__fixtures__/receipts';
import type { OcrElement } from '../../parsing/types';
import { readReceipts, toReceiptsBatch } from '../receipts';

/** A receipt read in two overlapping pages, as rows of text. */
function pages(rows: string[]): OcrElement[][] {
  return [rows.slice(0, 12), rows.slice(8)].map((p) => p.map((text) => ({ text })));
}

describe('readReceipts', () => {
  it('flags a receipt that does not add up', () => {
    const [r] = readReceipts([pages(MISREAD_RECEIPT)], '2026-10-02');
    expect(r.problems.length).toBeGreaterThan(0);
  });

  it('keeps a receipt read twice once, with the cleaner reading', () => {
    const read = readReceipts([pages(MISREAD_RECEIPT), pages(SIMPLE_RECEIPT)], '2026-10-02');
    expect(read).toHaveLength(1);
    expect(read[0].problems).toEqual([]);
    expect(read[0].receipt.receiptId).toMatchObject({ warehouse: '999', date: '2026-10-01' });
  });

  it('flags a receipt dated after today', () => {
    const [r] = readReceipts([pages(SIMPLE_RECEIPT)], '2026-09-30');
    expect(r.problems).toContain('The receipt date is in the future.');
  });
});

describe('toReceiptsBatch', () => {
  it('sends only the receipts that add up, as a sync import', () => {
    const broken = SIMPLE_RECEIPT.map((r) => r.replace('Trn: 123', 'Trn: 124')).map((r) =>
      r.replace('24.99', '29.99'),
    );
    const read = readReceipts([pages(SIMPLE_RECEIPT), pages(broken)], '2026-10-02');
    expect(read.map((r) => r.problems.length > 0)).toEqual([false, true]);
    const body = toReceiptsBatch(read, '2026-10-02');
    expect(body?.source).toBe('sync');
    expect(body?.receipts.map((r) => r.receipt_id)).toEqual(['999-2-123-2026-10-01']);
    expect(body?.receipts[0].items).toHaveLength(3);
  });

  it('is null when nothing can be saved', () => {
    expect(
      toReceiptsBatch(readReceipts([pages(MISREAD_RECEIPT)], '2026-10-02'), '2026-10-02'),
    ).toBeNull();
  });
});
