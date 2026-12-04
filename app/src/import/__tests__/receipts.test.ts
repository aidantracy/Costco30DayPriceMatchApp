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

/**
 * The same invented receipt laid out the way the Costco app's receipt window reads: each item
 * as item number, description and a tall price element ("4.99" over its "Y" flag), with the
 * window's title and Close button on every page.
 */
function appPages(rows: string[]): OcrElement[][] {
  const H = 34;
  const el = (text: string, left: number, top: number, height = H): OcrElement => ({
    text,
    frame: { left, top, right: left + text.length * 18, bottom: top + height },
  });
  const ITEM = /^(E )?(\d{4,9}) (.+?) (\d+\.\d{2}-?)( Y)?$/;
  const body: OcrElement[] = [];
  let top = 130;
  rows.forEach((row) => {
    const m = ITEM.exec(row);
    // Item rows are far apart; totals and footer lines sit close together, like SUBTOTAL over TAX.
    top += m ? 80 : 44;
    if (!m) {
      body.push(el(row, 80, top));
      return;
    }
    if (m[1]) body.push(el('E', 80, top));
    body.push(el(m[2], 200, top), el(m[3], 420, top));
    // The price and its tax flag are one element, two lines tall, like "12.99" over "Y".
    body.push(el(`${m[4]}${m[5] ?? ''}`, 820, top, m[5] ? 2 * H + 6 : H));
  });
  const window = (shift: number) => [
    el('In-Warehouse Receipt', 80, 120),
    ...body
      .filter((e) => e.frame!.top - shift >= 160 && e.frame!.top - shift < 1500)
      .map((e) => ({
        ...e,
        frame: { ...e.frame!, top: e.frame!.top - shift, bottom: e.frame!.bottom - shift },
      })),
    el('Close', 400, 1560),
  ];
  return [window(0), window(1000)];
}

describe('receipts read from the Costco app', () => {
  it('reads tall price elements and ignores the window title and Close button', () => {
    const [r] = readReceipts([appPages(SIMPLE_RECEIPT)], '2026-10-02');
    expect(r.problems).toEqual([]);
    expect(r.receipt.items.map((i) => i.itemNumber)).toEqual(['1111111', '2222222', '4444444']);
    expect(r.rows).not.toContain('Close');
    expect(r.rows.join(' ')).not.toContain('In-Warehouse Receipt');
  });

  it('finishes a scrolled reading that lost the bottom with the layout-order reading', () => {
    // Layout order without positions (-1); its middle is missing, its bottom isn't.
    const pieces = SIMPLE_RECEIPT.filter((r) => !r.startsWith('E 4444444')).flatMap((row) =>
      /^(E )?\d{4,9} .+ \d+\.\d{2} Y$/.test(row) ? row.split(/ (?=\d+\.\d{2} Y$)/) : [row],
    );
    const whole = [
      ['In-Warehouse Receipt', ...pieces, 'Close'].map((text) => ({
        text,
        frame: { left: -1, top: -1, right: -1, bottom: -1 },
      })),
    ];
    const cut = appPages(SIMPLE_RECEIPT.slice(0, 12));
    const read = readReceipts([cut, whole], '2026-10-02');
    expect(read).toHaveLength(1);
    expect(read[0].problems).toEqual([]);
    expect(read[0].receipt.items).toHaveLength(3);
    expect(read[0].receipt.itemsSold).toBe(3);
  });

  it('ignores a layout-order reading that does not add up on its own', () => {
    const whole = [
      ['21099900201232610011030', 'SUBTOTAL', '34.47'].map((text) => ({
        text,
        frame: { left: -1, top: -1, right: -1, bottom: -1 },
      })),
    ];
    expect(readReceipts([whole], '2026-10-02')).toEqual([]);
  });
});
