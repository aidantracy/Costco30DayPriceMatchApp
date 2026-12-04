import { rowsInOrder } from '../stream';
import { parseWarehouseReceipt } from '../warehouseReceipt';
import { SIMPLE_RECEIPT } from '../__fixtures__/receipts';

// The invented SIMPLE_RECEIPT as the Costco app's pieces of text, in layout order.
const PIECES = [
  'SAMPLE #999',
  '100 EXAMPLE WAY',
  'SAMPLE CITY, ST 00000',
  '21099900201232610011030',
  'E',
  '1111111',
  'KS EXAMPLE A',
  '4.99',
  'Y',
  '2222222',
  'EXAMPLE GADGET',
  '24.99',
  'Y',
  '3333333',
  '/ 2222222',
  '5.00-',
  'E',
  '4444444',
  'EXAMPLE SNACK',
  '9.49 Y',
  'SUBTOTAL',
  '34.47',
  'TAX',
  '2.07',
  '****',
  'TOTAL',
  '36.54',
  'XXXXXXXXXXXX0000',
  'CHIP read',
  'APPROVED - PURCHASE',
  'AMOUNT: $36.54',
  '10/01/2026',
  '10:30',
  '999 2 123 45',
  'VISA',
  '36.54',
  'CHANGE',
  '0',
  'TOTAL NUMBER OF ITEMS SOLD = 3',
  'INSTANT SAVINGS',
  '$5.00',
  'Thank You!',
  'Please Come Again',
  'Whse:',
  '999',
  'Trm:',
  '2',
  'Trn:',
  '123',
  'OPT:',
  '45',
  'Items Sold: 3',
];

test('rebuilds receipt rows from text in layout order', () => {
  const rows = rowsInOrder(PIECES);
  expect(rows).toEqual(
    expect.arrayContaining([
      'E 1111111 KS EXAMPLE A 4.99 Y',
      '3333333 / 2222222 5.00-',
      'E 4444444 EXAMPLE SNACK 9.49 Y',
      '**** TOTAL 36.54',
      'XXXXXXXXXXXX0000 CHIP read',
      '10/01/2026 10:30 999 2 123 45',
      'CHANGE 0',
      'INSTANT SAVINGS $5.00',
      'Whse: 999 Trm: 2 Trn: 123 OPT: 45',
      'Items Sold: 3',
    ]),
  );
});

test('a receipt rebuilt from layout order reads like its screenshot', () => {
  const fromOrder = parseWarehouseReceipt(rowsInOrder(PIECES));
  const fromRows = parseWarehouseReceipt(SIMPLE_RECEIPT);
  expect(fromOrder.balanced).toBe(true);
  expect(fromOrder.items).toEqual(fromRows.items);
  expect(fromOrder.receiptId).toEqual(fromRows.receiptId);
  expect(fromOrder.itemsSold).toBe(3);
});

test('keeps a totals block read label column first together for the parser', () => {
  expect(rowsInOrder(['SUBTOTAL', 'TAX', '34.47', '2.07', '****', 'TOTAL', '36.54'])).toEqual([
    'SUBTOTAL TAX 34.47 2.07',
    '**** TOTAL 36.54',
  ]);
});
