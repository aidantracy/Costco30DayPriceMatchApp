import { requireOptionalNativeModule } from 'expo';

import type { OcrElement } from '../parsing/types';

export type ReaderState = 'idle' | 'running' | 'done' | 'failed' | 'cancelled';

/**
 * What a reading is for: Warehouse Savings, recent warehouse receipts opened by the app,
 * receipts recorded while the owner opens and scrolls through them, or the text of online
 * orders recorded the same way (ADR 0011).
 */
export type ReaderMode = 'savings' | 'receipts' | 'record' | 'orders';

export interface ReaderStatus {
  state: ReaderState;
  mode: ReaderMode;
  /** What the reader is doing: opening, waiting, finding, reading. */
  step: string;
  error: string;
  /** Something to tell the owner about a finished reading, or "". */
  note: string;
  /** Warehouse Savings: text on screen at each scroll position, for the savings parser. */
  pages: OcrElement[][];
  /** Receipts: each receipt's pages in scroll order, for the receipt parser. */
  receipts: OcrElement[][][];
  /** What the reader did, for diagnosing a reading that went wrong. */
  log: string[];
}

interface NativeLine {
  text: string;
  left: number;
  top: number;
  right: number;
  bottom: number;
}

interface NativeStatus {
  state: ReaderState;
  mode?: ReaderMode;
  step: string;
  error: string;
  note?: string;
  pages: NativeLine[][];
  receipts?: NativeLine[][][];
  log?: string[];
}

interface CostcoSavingsModule {
  isCostcoInstalled(): boolean;
  isServiceEnabled(): boolean;
  openSettings(): void;
  start(mode: ReaderMode): boolean;
  status(): NativeStatus;
  cancel(): void;
  stop?(): void;
  clear(): void;
}

// The in-repo native module (modules/costco-savings), Android only. Missing in Expo Go and in
// builds made before it was added.
const native = requireOptionalNativeModule<CostcoSavingsModule>('CostcoSavings');

export function canRead(): boolean {
  return native !== null;
}

function mod(): CostcoSavingsModule {
  if (!native) throw new Error('Reading the Costco app needs the latest app build.');
  return native;
}

const page = (lines: NativeLine[]): OcrElement[] =>
  lines.map(({ text, left, top, right, bottom }) => ({
    text,
    frame: { left, top, right, bottom },
  }));

/** Reads the Costco app through the accessibility service (ADR 0008, ADR 0010). */
export const savingsReader = {
  isCostcoInstalled: () => mod().isCostcoInstalled(),
  isServiceEnabled: () => mod().isServiceEnabled(),
  openSettings: () => mod().openSettings(),
  /** Opens the Costco app and starts reading. False when the Costco app isn't installed. */
  start: (mode: ReaderMode = 'savings') => mod().start(mode),
  cancel: () => mod().cancel(),
  /** Ends a recording and keeps what was recorded. */
  stop: () => {
    const m = mod();
    if (m.stop) m.stop();
    else m.cancel();
  },
  clear: () => mod().clear(),
  status(): ReaderStatus {
    const s = mod().status();
    return {
      state: s.state,
      mode: s.mode ?? 'savings',
      step: s.step,
      error: s.error,
      note: s.note ?? '',
      pages: s.pages.map(page),
      receipts: (s.receipts ?? []).map((r) => r.map(page)),
      log: s.log ?? [],
    };
  },
};
