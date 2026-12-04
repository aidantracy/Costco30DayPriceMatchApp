import { act, fireEvent, render, screen } from '@testing-library/react-native';
import type { ComponentProps } from 'react';
import { Alert } from 'react-native';

import { fakeFetch, TOKENS } from '../../api/__fixtures__/fakeServer';
import { AuthProvider } from '../../auth/AuthContext';
import { memoryTokenStore } from '../../auth/tokenStore';
import { MISREAD_RECEIPT, SIMPLE_RECEIPT } from '../../parsing/__fixtures__/receipts';
import type { ReaderStatus } from '../../prices/savingsReader';
import { ReadReceiptsScreen } from '../ReadReceiptsScreen';

const base: ReaderStatus = {
  state: 'idle',
  mode: 'receipts',
  step: '',
  error: '',
  note: '',
  pages: [],
  receipts: [],
  log: [],
};
const pages = (rows: string[]) =>
  [rows.slice(0, 12), rows.slice(8)].map((p) => p.map((text) => ({ text })));

const mockReader = {
  available: true,
  enabled: true,
  installed: true,
  status: base,
  start: jest.fn(),
  stop: jest.fn(),
  clear: jest.fn(),
};

jest.mock('../../config', () => ({ API_URL: 'https://api.example.test' }));
jest.mock('../../prices/dropAlerts', () => ({ refreshDropAlerts: jest.fn() }));
jest.mock('../../prices/savingsReader', () => ({
  canRead: () => mockReader.available,
  savingsReader: {
    isServiceEnabled: () => mockReader.enabled,
    openSettings: jest.fn(),
    start: (mode: 'receipts' | 'record') => {
      mockReader.start(mode);
      if (!mockReader.installed) return false;
      mockReader.status = { ...mockReader.status, state: 'running', mode, step: 'opening' };
      return true;
    },
    cancel: jest.fn(),
    stop: () => {
      mockReader.stop();
      mockReader.status = { ...mockReader.status, state: 'done' };
    },
    clear: () => mockReader.clear(),
    status: () => mockReader.status,
  },
}));
jest.mock('@react-navigation/native', () => ({
  useFocusEffect: (cb: () => void) => {
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    const { useEffect } = require('react');
    useEffect(cb, [cb]);
  },
}));

type Props = ComponentProps<typeof ReadReceiptsScreen>;

async function setup() {
  const server = fakeFetch({
    'POST /auth/refresh': () => ({ status: 200, body: TOKENS(1) }),
    'POST /purchases/batch': () => ({
      status: 200,
      body: { created: 3, duplicates: 0, already_cheaper: [] },
    }),
  });
  const navigation = { goBack: jest.fn(), replace: jest.fn() };
  const props = { navigation, route: { key: 'k', name: 'ReadReceipts' } } as unknown as Props;
  await render(
    <AuthProvider
      baseUrl="https://api.example.test"
      tokens={memoryTokenStore('r0')}
      fetch={server.fetch}
    >
      <ReadReceiptsScreen {...props} />
    </AuthProvider>,
  );
  return { navigation, calls: server.calls };
}

beforeEach(() => {
  jest.useFakeTimers({ now: new Date(2026, 9, 2, 9, 0) });
  Object.assign(mockReader, { available: true, enabled: true, installed: true, status: base });
  jest.clearAllMocks();
  jest.spyOn(Alert, 'alert').mockImplementation(() => undefined);
});

afterEach(() => {
  jest.useRealTimers();
});

test('asks for the accessibility permission first', async () => {
  mockReader.enabled = false;
  await setup();
  expect(screen.getByText('Let the app read the Costco app')).toBeTruthy();
});

test('ignores a Warehouse Savings reading', async () => {
  mockReader.status = { ...base, mode: 'savings', state: 'done' };
  await setup();
  expect(screen.getByRole('button', { name: 'Record receipts' })).toBeTruthy();
});

test('records receipts while the owner scrolls, then stops on Done', async () => {
  await setup();
  await fireEvent.press(screen.getByRole('button', { name: 'Record receipts' }));
  expect(mockReader.start).toHaveBeenCalledWith('record');
  expect(screen.getByText('Recording…')).toBeTruthy();

  mockReader.status = { ...mockReader.status, receipts: [pages(SIMPLE_RECEIPT)] };
  await act(async () => {
    jest.advanceTimersByTime(1000);
  });
  expect(screen.getByText(/1 receipt recorded so far/)).toBeTruthy();

  await fireEvent.press(screen.getByRole('button', { name: 'Done' }));
  expect(mockReader.stop).toHaveBeenCalled();
  expect(screen.getByText('1 receipt read')).toBeTruthy();
  expect(screen.getByText('Everything adds up.')).toBeTruthy();
});

test('reads receipts, shows which add up and saves those', async () => {
  const broken = SIMPLE_RECEIPT.map((r) => r.replace('Trn: 123', 'Trn: 124')).map((r) =>
    r.replace('24.99', '29.99'),
  );
  const { calls, navigation } = await setup();
  await fireEvent.press(screen.getByRole('button', { name: 'Record receipts' }));
  expect(mockReader.start).toHaveBeenCalledWith('record');

  mockReader.status = {
    ...base,
    state: 'done',
    receipts: [pages(SIMPLE_RECEIPT), pages(broken)],
    note: 'Only the first 10 receipts in the Costco app were read.',
  };
  await act(async () => {
    jest.advanceTimersByTime(1000);
  });
  expect(screen.getByText('2 receipts read')).toBeTruthy();
  expect(screen.getByText('Only the first 10 receipts in the Costco app were read.')).toBeTruthy();
  expect(screen.getByText('Everything adds up.')).toBeTruthy();

  jest.useRealTimers();
  await fireEvent.press(screen.getByRole('button', { name: 'Save 1 receipt' }));
  const post = calls.find((c) => c.path === '/purchases/batch');
  const body = post?.body as { source: string; receipts: { receipt_id: string }[] };
  expect(body.source).toBe('sync');
  expect(body.receipts.map((r) => r.receipt_id)).toEqual(['999-2-123-2026-10-01']);
  expect(mockReader.clear).toHaveBeenCalled();
  const [title, , buttons] = (Alert.alert as jest.Mock).mock.calls[0];
  expect(title).toBe('Receipts saved');
  buttons[0].onPress();
  expect(navigation.goBack).toHaveBeenCalled();
});

test('offers screenshots for receipts that did not read cleanly', async () => {
  mockReader.status = { ...base, state: 'done', receipts: [pages(MISREAD_RECEIPT)] };
  const { navigation } = await setup();
  expect(screen.queryByRole('button', { name: /^Save/ })).toBeNull();
  await fireEvent.press(screen.getByRole('button', { name: 'Import screenshots instead' }));
  expect(navigation.replace).toHaveBeenCalledWith('ImportReceipt');
});

test('shows what it saw when no receipts were found', async () => {
  mockReader.status = {
    ...base,
    state: 'done',
    pages: [[{ text: 'Orders and Purchases', frame: { left: 0, top: 0, right: 100, bottom: 20 } }]],
    log: ['End of the list page'],
  };
  await setup();
  expect(screen.getByText(/No in-warehouse receipts/)).toBeTruthy();
  expect(screen.getByText('Orders and Purchases')).toBeTruthy();
  expect(screen.getByText('End of the list page')).toBeTruthy();
});

test('shows the items and unrecognized lines of a receipt that did not add up', async () => {
  mockReader.status = {
    ...base,
    state: 'done',
    receipts: [pages(MISREAD_RECEIPT)],
    log: ['Read a receipt in 2 pages'],
  };
  await setup();
  expect(screen.getByText('Read a receipt in 2 pages')).toBeTruthy();
  await fireEvent.press(screen.getByRole('button', { name: 'Show details' }));
  expect(screen.getByText('Items found')).toBeTruthy();
  expect(screen.getByText('Lines not recognized')).toBeTruthy();
});
