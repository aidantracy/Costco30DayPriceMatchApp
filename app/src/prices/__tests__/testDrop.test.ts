import type { Purchase } from '../../api/types';
import { createTestDrop, removeTestDrops, TEST_DESCRIPTION } from '../testDrop';

const purchase = (id: string, description: string) => ({ id, description }) as Purchase;

function fakeApi(existing: Purchase[] = [], flagged = [{ id: 'f1' }]) {
  return {
    purchases: jest.fn().mockResolvedValue(existing),
    deletePurchase: jest.fn().mockResolvedValue(null),
    addPurchase: jest.fn().mockResolvedValue({ purchase: {}, already_cheaper: null }),
    recordPrices: jest.fn().mockResolvedValue({ recorded: 1, duplicates: 0, flagged }),
  };
}

test('removes only test purchases', async () => {
  const api = fakeApi([purchase('a', TEST_DESCRIPTION), purchase('b', 'KIRKLAND WATER')]);
  expect(await removeTestDrops(api as never)).toBe(1);
  expect(api.deletePurchase).toHaveBeenCalledTimes(1);
  expect(api.deletePurchase).toHaveBeenCalledWith('a', true);
});

test('buys a made-up item and records a lower price for it', async () => {
  const api = fakeApi([purchase('old', TEST_DESCRIPTION)]);
  expect(await createTestDrop(api as never, '2026-12-09', () => 0.5)).toBe(true);
  expect(api.deletePurchase).toHaveBeenCalledWith('old', true);
  expect(api.addPurchase).toHaveBeenCalledWith({
    channel: 'online',
    item_number: '999500000',
    description: TEST_DESCRIPTION,
    quantity: 1,
    unit_price_cents: 1999,
    purchase_date: '2026-12-09',
  });
  expect(api.recordPrices).toHaveBeenCalledWith([
    { item_number: '999500000', channel: 'online', price_cents: 1499, seen_on: '2026-12-09' },
  ]);
});

test('says when the server did not flag a drop', async () => {
  const api = fakeApi([], []);
  expect(await createTestDrop(api as never, '2026-12-09')).toBe(false);
});
