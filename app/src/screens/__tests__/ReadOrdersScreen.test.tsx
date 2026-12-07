import { fireEvent, render, screen } from '@testing-library/react-native';
import { Share } from 'react-native';

import type { ReaderStatus } from '../../prices/savingsReader';
import { ReadOrdersScreen } from '../ReadOrdersScreen';

const base: ReaderStatus = {
  state: 'idle',
  mode: 'orders',
  step: '',
  error: '',
  note: '',
  pages: [],
  receipts: [],
  log: [],
};

const mockReader = {
  enabled: true,
  installed: true,
  status: base,
  start: jest.fn(),
  stop: jest.fn(),
  clear: jest.fn(),
};

jest.mock('@react-navigation/native', () => ({
  useFocusEffect: (callback: () => void) => {
    // eslint-disable-next-line @typescript-eslint/no-require-imports
    require('react').useEffect(callback, [callback]);
  },
}));
jest.mock('../../prices/savingsReader', () => ({
  canRead: () => true,
  savingsReader: {
    isServiceEnabled: () => mockReader.enabled,
    start: (mode: string) => {
      mockReader.start(mode);
      return mockReader.installed;
    },
    stop: () => mockReader.stop(),
    clear: () => mockReader.clear(),
    status: () => mockReader.status,
  },
}));

const lines = (...texts: string[]) => texts.map((text) => ({ text }));

beforeEach(() => {
  jest.clearAllMocks();
  mockReader.enabled = true;
  mockReader.installed = true;
  mockReader.status = base;
});

describe('ReadOrdersScreen', () => {
  it('starts an orders recording', async () => {
    await render(<ReadOrdersScreen />);
    await fireEvent.press(screen.getByText('Record online orders'));
    expect(mockReader.start).toHaveBeenCalledWith('orders');
  });

  it('says so when the Costco app is missing', async () => {
    mockReader.installed = false;
    await render(<ReadOrdersScreen />);
    await fireEvent.press(screen.getByText('Record online orders'));
    expect(screen.getByText("The Costco app isn't installed on this phone.")).toBeTruthy();
  });

  it('shows how many screens were recorded while recording and ends it with Done', async () => {
    mockReader.status = {
      ...base,
      state: 'running',
      pages: [lines('Order', 'Item A', 'Total'), lines('Item B', 'Total', 'Delivered')],
    };
    await render(<ReadOrdersScreen />);
    expect(screen.getByText(/2 screens recorded so far/)).toBeTruthy();
    await fireEvent.press(screen.getByText('Done'));
    expect(mockReader.stop).toHaveBeenCalled();
  });

  it('shows the recorded text, shares it and records again', async () => {
    const share = jest
      .spyOn(Share, 'share')
      .mockResolvedValue({ action: 'dismissedAction', activityType: undefined });
    mockReader.status = {
      ...base,
      state: 'done',
      pages: [lines('Order', 'Item A', 'Total'), lines('Item B', 'Total', 'Delivered')],
    };
    await render(<ReadOrdersScreen />);
    expect(screen.getByText('2 screens recorded')).toBeTruthy();
    await fireEvent.press(screen.getByText('Share this text'));
    expect(share).toHaveBeenCalledWith({
      message: 'Order\nItem A\nTotal\n\n----\n\nItem B\nTotal\nDelivered',
    });
    await fireEvent.press(screen.getByText('Record again'));
    expect(mockReader.clear).toHaveBeenCalled();
  });
});
