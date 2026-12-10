import { useFocusEffect } from '@react-navigation/native';
import type { NativeStackScreenProps } from '@react-navigation/native-stack';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { Alert, AppState, Pressable, ScrollView, StyleSheet, Text, View } from 'react-native';

import { useAuth } from '../auth/AuthContext';
import { shortDate, todayIso } from '../dates';
import { readReceipts, toReceiptsBatch, type ReadReceipt } from '../import/receipts';
import { formatCents } from '../money';
import type { PurchasesStackParams } from '../navigation';
import { refreshDropAlerts } from '../prices/dropAlerts';
import { canRead, savingsReader, type ReaderStatus } from '../prices/savingsReader';
import { Button, Card, ErrorText, Message } from '../ui/components';
import { colors, space } from '../ui/theme';
import { ReaderSetup } from './ReaderSetup';

type Props = NativeStackScreenProps<PurchasesStackParams, 'ReadReceipts'>;

const POLL_MS = 1000;

const STEP_TEXT: Record<string, string> = {
  opening: 'Opening the Costco app…',
  waiting: 'Waiting for the Costco app…',
  finding: 'Opening your receipts…',
  reading: 'Reading your receipts…',
  recording: 'Recording…',
};

/** The reader's status when it's about receipts, not a Warehouse Savings reading. */
function receiptsStatus(): ReaderStatus | null {
  if (!canRead()) return null;
  const s = savingsReader.status();
  return s.mode === 'receipts' || s.mode === 'record' ? s : null;
}

/** Back from the Costco app while recording: that's the end of the recording. */
function stopRecording() {
  if (!canRead()) return;
  const s = savingsReader.status();
  if (s.mode === 'record' && s.state === 'running') savingsReader.stop();
}

export function ReadReceiptsScreen({ navigation }: Props) {
  const { api } = useAuth();
  const [enabled, setEnabled] = useState(() => canRead() && savingsReader.isServiceEnabled());
  const [status, setStatus] = useState<ReaderStatus | null>(() => receiptsStatus());
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const refresh = useCallback(() => {
    if (!canRead()) return;
    setEnabled(savingsReader.isServiceEnabled());
    setStatus(receiptsStatus());
  }, []);

  // Coming back from Settings or the Costco app.
  useEffect(() => {
    const sub = AppState.addEventListener('change', (s) => {
      if (s !== 'active') return;
      stopRecording();
      refresh();
    });
    return () => sub.remove();
  }, [refresh]);

  useFocusEffect(
    useCallback(() => {
      refresh();
    }, [refresh]),
  );

  const running = status?.state === 'running';
  useEffect(() => {
    if (!running) return;
    const timer = setInterval(refresh, POLL_MS);
    return () => clearInterval(timer);
  }, [running, refresh]);

  const read = useMemo(
    () => (status?.state === 'done' ? readReceipts(status.receipts, todayIso()) : null),
    [status],
  );

  function start() {
    setError(null);
    if (!savingsReader.start('record')) {
      setError("The Costco app isn't installed on this phone.");
      return;
    }
    refresh();
  }

  async function save(receipts: ReadReceipt[]) {
    const body = toReceiptsBatch(receipts, todayIso());
    if (!body) return;
    setBusy(true);
    setError(null);
    try {
      const result = await api.importReceipts(body);
      savingsReader.clear();
      void refreshDropAlerts(api);
      const parts = [`Added ${result.created} item${result.created === 1 ? '' : 's'}.`];
      if (result.duplicates) parts.push(`${result.duplicates} were already saved.`);
      for (const d of result.already_cheaper) {
        parts.push(
          `${d.description} is already cheaper: get ${formatCents(d.refund_due_cents)} back by ${shortDate(d.claim_deadline)}.`,
        );
      }
      Alert.alert('Receipts saved', parts.join('\n'), [
        { text: 'OK', onPress: () => navigation.goBack() },
      ]);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  if (!canRead()) {
    return (
      <Message
        title="Needs the latest app build"
        body="Reading receipts uses a part of the app that this build doesn't have yet. Rebuild the app in Android Studio, then try again."
        action={
          <Button
            title="Import screenshots instead"
            variant="secondary"
            onPress={() => navigation.replace('ImportReceipt')}
          />
        }
      />
    );
  }

  if (!enabled) return <ReaderSetup what="receipts" />;

  if (running && status?.mode === 'record') {
    const count = status.receipts.length;
    return (
      <Message
        title="Recording…"
        body={`${count ? `${count} receipt${count === 1 ? '' : 's'} recorded so far. ` : ''}In the Costco app, open Account → Orders & Purchases → Warehouse, open each receipt and scroll slowly to its bottom. Tap the green Done button on the Costco screen when you're finished.`}
        action={
          <Button
            title="Done"
            onPress={() => {
              savingsReader.stop();
              refresh();
            }}
          />
        }
      />
    );
  }

  if (running) {
    const count = status?.receipts.length ?? 0;
    return (
      <Message
        title={STEP_TEXT[status?.step ?? ''] ?? 'Reading your receipts…'}
        body={`${count ? `${count} read so far. ` : ''}If the Costco app doesn't open your receipts by itself, open Account → Orders & Purchases → Warehouse. The app comes back here when it's done.`}
        action={
          <Button
            title="Stop"
            variant="secondary"
            onPress={() => {
              savingsReader.cancel();
              refresh();
            }}
          />
        }
      />
    );
  }

  if (read && status) {
    return (
      <Review
        read={read}
        seen={status.pages}
        log={status.log}
        note={status.note}
        busy={busy}
        error={error}
        onSave={() => save(read)}
        onAgain={start}
        onScreenshots={() => navigation.replace('ImportReceipt')}
      />
    );
  }

  const problem =
    status?.state === 'failed'
      ? status.error || "Couldn't read your receipts."
      : status?.state === 'cancelled'
        ? 'Stopped.'
        : null;

  return (
    <ScrollView style={styles.flex} contentContainerStyle={styles.container}>
      <Card>
        <Text style={styles.title}>Record receipts from the Costco app</Text>
        <Text style={styles.body}>
          Tap Record: the Costco app opens. Go to Account → Orders &amp; Purchases → Warehouse, open
          each receipt from the last 30 days and scroll slowly to its bottom, then close it and open
          the next. A green border shows while it records. Tap the Done button when you&apos;re
          finished to check the receipts before they&apos;re saved.
        </Text>
        <Text style={styles.note}>
          Receipts you already saved are skipped, and gas station receipts are left out (nothing to
          price-match).
        </Text>
      </Card>
      {problem ? <Text style={styles.problem}>{problem}</Text> : null}
      <ErrorText>{error}</ErrorText>
      <Button title="Record receipts" onPress={start} />
    </ScrollView>
  );
}

/** One receipt; one that didn't read cleanly can show the lines that weren't recognized. */
function ReceiptRow({ read }: { read: ReadReceipt }) {
  const [open, setOpen] = useState(false);
  const { receipt, problems } = read;
  const id = receipt.receiptId;
  const paid = receipt.items.reduce((s, i) => s + i.pricePaidCents, 0);
  const units = receipt.items.reduce((s, i) => s + i.quantity, 0);
  return (
    <View style={styles.row}>
      <Text style={styles.description}>
        {id ? `Warehouse #${Number(id.warehouse)} · ${shortDate(id.date)}` : 'Receipt'}
      </Text>
      <Text style={styles.meta}>
        {units} item{units === 1 ? '' : 's'} · {formatCents(paid)} after instant savings
      </Text>
      {problems.length === 0 ? (
        <Text style={styles.ok}>Everything adds up.</Text>
      ) : (
        <>
          <Text style={styles.problem}>{problems[0]}</Text>
          <Pressable accessibilityRole="button" onPress={() => setOpen(!open)}>
            <Text style={styles.link}>{open ? 'Hide details' : 'Show details'}</Text>
          </Pressable>
          {open ? (
            <>
              <Text style={styles.label}>Items found</Text>
              {receipt.items.map((i) => (
                <Text key={i.lineNo} style={styles.unparsed}>
                  {i.itemNumber} {i.description} {formatCents(i.linePriceCents)}
                </Text>
              ))}
              <Text style={styles.label}>Lines not recognized</Text>
              {receipt.unparsedRows.slice(0, 20).map((row, k) => (
                <Text key={`${k}-${row}`} style={styles.unparsed}>
                  {row}
                </Text>
              ))}
              <Text style={styles.label}>All lines read ({read.rows.length})</Text>
              {read.rows.slice(0, 80).map((row, k) => (
                <Text key={`a${k}-${row}`} style={styles.unparsed}>
                  {row}
                </Text>
              ))}
            </>
          ) : null}
        </>
      )}
    </View>
  );
}

function Review(props: {
  read: ReadReceipt[];
  /** What the reader saw on the receipt list, shown when no receipts were found. */
  seen: ReaderStatus['pages'];
  log: string[];
  note: string;
  busy: boolean;
  error: string | null;
  onSave: () => void;
  onAgain: () => void;
  onScreenshots: () => void;
}) {
  const ready = props.read.filter((r) => r.problems.length === 0);
  const notReady = props.read.length - ready.length;

  return (
    <ScrollView style={styles.flex} contentContainerStyle={styles.container}>
      <Card>
        <Text style={styles.title}>
          {props.read.length} receipt{props.read.length === 1 ? '' : 's'} read
        </Text>
        {props.read.length === 0 ? (
          <Text style={styles.problem}>
            No in-warehouse receipts from the last 30 days were found.
          </Text>
        ) : (
          <Text style={styles.body}>
            {ready.length} add{ready.length === 1 ? 's' : ''} up and can be saved.
            {notReady
              ? ` ${notReady} didn't read cleanly; import ${notReady === 1 ? 'it' : 'them'} with screenshots instead.`
              : ''}
          </Text>
        )}
        {props.note ? <Text style={styles.problem}>{props.note}</Text> : null}
      </Card>

      {props.read.map((r, n) => {
        const id = r.receipt.receiptId;
        return (
          <ReceiptRow key={id ? `${id.terminal}-${id.transaction}-${id.date}` : `r${n}`} read={r} />
        );
      })}

      {notReady > 0 || props.read.length === 0 ? (
        <Card>
          <Text style={styles.label}>What the app did</Text>
          {props.log.map((l, n) => (
            <Text key={`${n}-${l}`} style={styles.unparsed}>
              {l}
            </Text>
          ))}
        </Card>
      ) : null}
      {props.read.length === 0 && props.seen.length > 0 ? (
        <Card>
          <Text style={styles.label}>What the app saw (stays on your phone)</Text>
          {props.seen
            .flat()
            .slice(0, 60)
            .map((l, n) => (
              <Text key={`${n}-${l.text}`} style={styles.unparsed}>
                {l.text}
              </Text>
            ))}
        </Card>
      ) : null}

      <ErrorText>{props.error}</ErrorText>
      {ready.length > 0 ? (
        <Button
          title={`Save ${ready.length} receipt${ready.length === 1 ? '' : 's'}`}
          busy={props.busy}
          onPress={props.onSave}
        />
      ) : null}
      {notReady > 0 ? (
        <Button
          title="Import screenshots instead"
          variant="secondary"
          onPress={props.onScreenshots}
        />
      ) : null}
      <Button title="Record again" variant="secondary" onPress={props.onAgain} />
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.background },
  container: { padding: space.lg },
  title: { fontSize: 18, fontWeight: '700', color: colors.text, marginBottom: space.xs },
  body: { fontSize: 15, color: colors.text, lineHeight: 21, marginTop: space.xs },
  note: { fontSize: 14, color: colors.muted, lineHeight: 20, marginTop: space.sm },
  ok: { fontSize: 14, color: colors.success, marginTop: space.xs, fontWeight: '600' },
  problem: { fontSize: 14, color: colors.warning, marginTop: space.sm, lineHeight: 20 },
  row: {
    backgroundColor: colors.surface,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: colors.border,
    padding: space.md,
    marginBottom: space.sm,
  },
  description: { fontSize: 16, fontWeight: '600', color: colors.text },
  label: { fontSize: 14, fontWeight: '600', color: colors.muted, marginBottom: space.xs },
  unparsed: { fontSize: 13, color: colors.muted, fontFamily: 'monospace' },
  link: { fontSize: 14, color: colors.primary, marginTop: space.sm, fontWeight: '600' },
  meta: { fontSize: 13, color: colors.muted, marginTop: 2 },
});
