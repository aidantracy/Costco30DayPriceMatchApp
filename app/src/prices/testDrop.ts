import type { ApiClient } from '../api/client';

/**
 * A made-up purchase and a lower price for it, to check that price-drop alerts reach the
 * phone. It goes through the real server and the real alert code, so a drop here means the
 * whole chain works. Test purchases are told apart by their description and removed again.
 */
export const TEST_DESCRIPTION = 'TEST DROP (safe to delete)';
const PAID_CENTS = 1999;
const SALE_CENTS = 1499;

type TestApi = Pick<ApiClient, 'purchases' | 'deletePurchase' | 'addPurchase' | 'recordPrices'>;

/** Deletes every test purchase (and with it its drop). Returns how many there were. */
export async function removeTestDrops(api: TestApi): Promise<number> {
  const tests = (await api.purchases('all')).filter((p) => p.description === TEST_DESCRIPTION);
  for (const p of tests) await api.deletePurchase(p.id, true);
  return tests.length;
}

/**
 * Replaces any earlier test with a new test purchase and a sale price that beats it. True when
 * the server flagged the drop. The item number is made up (a 999 prefix) and new each time.
 */
export async function createTestDrop(
  api: TestApi,
  today: string,
  random: () => number = Math.random,
): Promise<boolean> {
  await removeTestDrops(api);
  const item = `999${String(Math.floor(random() * 1_000_000)).padStart(6, '0')}`;
  await api.addPurchase({
    channel: 'online',
    item_number: item,
    description: TEST_DESCRIPTION,
    quantity: 1,
    unit_price_cents: PAID_CENTS,
    purchase_date: today,
  });
  const result = await api.recordPrices([
    { item_number: item, channel: 'online', price_cents: SALE_CENTS, seen_on: today },
  ]);
  return result.flagged.length > 0;
}
