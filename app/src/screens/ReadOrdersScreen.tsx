import { useFocusEffect } from '@react-navigation/native';
import { useCallback, useEffect, useState } from 'react';
import { AppState, ScrollView, Share, StyleSheet, Text } from 'react-native';

import { canRead, savingsReader, type ReaderStatus } from '../prices/savingsReader';
import { Button, Card, ErrorText, Message } from '../ui/components';
import { colors, space } from '../ui/theme';
import { ReaderSetup } from './ReaderSetup';

const POLL_MS = 1000;

/** The reader's status when it's about online orders. */
function ordersStatus(): ReaderStatus | null {
  if (!canRead()) return null;
  const s = savingsReader.status();
  return s.mode === 'orders' ? s : null;
}

/** Back from the Costco app while recording: that's the end of the recording. */
function stopRecording() {
  if (!canRead()) return;
  const s = savingsReader.status();
  if (s.mode === 'orders' && s.state === 'running') savingsReader.stop();
}

/** The text of every recorded screen, one block per screen. */
export function ordersText(status: ReaderStatus): string {
  return status.pages.map((page) => page.map((line) => line.text).join('\n')).join('\n\n----\n\n');
}

/**
 * Records the Costco app's online orders while the owner opens and scrolls through them and
 * shows the text it saw (ADR 0011). The orders aren't saved or price-checked yet: this is for
 * learning how the Costco app lays them out.
 */
export function ReadOrdersScreen() {
  const [enabled, setEnabled] = useState(() => canRead() && savingsReader.isServiceEnabled());
  const [status, setStatus] = useState<ReaderStatus | null>(() => ordersStatus());
  const [error, setError] = useState<string | null>(null);

  const refresh = useCallback(() => {
    if (!canRead()) return;
    setEnabled(savingsReader.isServiceEnabled());
    setStatus(ordersStatus());
  }, []);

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

  function start() {
    setError(null);
    if (!savingsReader.start('orders')) {
      setError("The Costco app isn't installed on this phone.");
      return;
    }
    refresh();
  }

  function clear() {
    savingsReader.clear();
    refresh();
  }

  if (!canRead()) {
    return (
      <Message
        title="Needs the latest app build"
        body="Recording orders uses a part of the app that this build doesn't have yet. Rebuild the app in Android Studio, then try again."
      />
    );
  }

  if (!enabled) return <ReaderSetup what="online orders" />;

  if (running) {
    const count = status?.pages.length ?? 0;
    return (
      <Message
        title="Recording…"
        body={`${count} screen${count === 1 ? '' : 's'} recorded so far. In the Costco app, open Account → Orders & Purchases → Online, open each order and scroll to its bottom. Tap the green Done button when you're finished.`}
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

  if (status?.state === 'done') {
    const text = ordersText(status);
    return (
      <ScrollView style={styles.flex} contentContainerStyle={styles.container}>
        <Card>
          <Text style={styles.title}>
            {status.pages.length} screen{status.pages.length === 1 ? '' : 's'} recorded
          </Text>
          <Text style={styles.note}>
            Orders aren&apos;t saved yet; this is the text the app saw. It can include your name,
            address and card details: read it before you share it.
          </Text>
        </Card>
        <Button title="Share this text" onPress={() => void Share.share({ message: text })} />
        <Button title="Record again" variant="secondary" onPress={clear} />
        <Card>
          <Text selectable style={styles.mono}>
            {text}
          </Text>
        </Card>
      </ScrollView>
    );
  }

  const problem =
    status?.state === 'failed'
      ? status.error || "Couldn't record your orders."
      : status?.state === 'cancelled'
        ? 'Stopped.'
        : null;

  return (
    <ScrollView style={styles.flex} contentContainerStyle={styles.container}>
      <Card>
        <Text style={styles.title}>Record online orders (test)</Text>
        <Text style={styles.body}>
          Tap Record: the Costco app opens. Go to Account → Orders &amp; Purchases → Online, open
          each order from the last 30 days and scroll to its bottom. A green border shows while it
          records. Tap Done when you&apos;re finished.
        </Text>
        <Text style={styles.note}>
          This only shows what the app can read from the Costco app, so online orders can be
          price-checked later. Nothing is saved or sent.
        </Text>
      </Card>
      {problem ? <Text style={styles.problem}>{problem}</Text> : null}
      <ErrorText>{error}</ErrorText>
      <Button title="Record online orders" onPress={start} />
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.background },
  container: { padding: space.lg },
  title: { fontSize: 18, fontWeight: '700', color: colors.text, marginBottom: space.xs },
  body: { fontSize: 15, color: colors.text, lineHeight: 21, marginTop: space.xs },
  note: { fontSize: 14, color: colors.muted, lineHeight: 20, marginTop: space.sm },
  mono: { fontSize: 12, color: colors.text, lineHeight: 17, fontFamily: 'monospace' },
  problem: { fontSize: 14, color: colors.warning, marginBottom: space.sm },
});
