import { useFocusEffect, useNavigation } from '@react-navigation/native';
import { useCallback, useEffect, useRef, useState } from 'react';
import { ScrollView, StyleSheet, Text } from 'react-native';

import { useAuth } from '../auth/AuthContext';
import { todayIso } from '../dates';
import { formatCents } from '../money';
import { refreshDropAlerts } from '../prices/dropAlerts';
import { createTestDrop, removeTestDrops } from '../prices/testDrop';
import { Button, Card } from '../ui/components';
import { colors, space } from '../ui/theme';
import { useLoad } from '../ui/useLoad';

/** Seconds to leave the app before the test alert is sent, so it shows as a banner. */
const TEST_WAIT_SECONDS = 10;

export function SettingsScreen() {
  const { api, signOut } = useAuth();
  const navigation = useNavigation<{ navigate: (tab: string, params: object) => void }>();
  const load = useCallback(async () => ({ me: await api.me(), savings: await api.savings() }), [api]);
  const { data, reload } = useLoad(load);
  const [busy, setBusy] = useState(false);
  const [test, setTest] = useState<{ busy: boolean; message: string }>({
    busy: false,
    message: '',
  });
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(
    () => () => {
      if (timer.current) clearTimeout(timer.current);
    },
    [],
  );

  /** Makes a test drop on the server, then sends its alert after a pause to leave the app. */
  async function sendTestDrop() {
    setTest({ busy: true, message: 'Setting up a test price drop…' });
    try {
      if (!(await createTestDrop(api, todayIso()))) {
        setTest({ busy: false, message: "The server didn't flag the test drop. Try again." });
        return;
      }
    } catch (e) {
      setTest({ busy: false, message: (e as Error).message });
      return;
    }
    let left = TEST_WAIT_SECONDS;
    const tick = () => {
      if (left > 0) {
        setTest({
          busy: true,
          message: `Press Home now to leave the app. The alert arrives in ${left} s.`,
        });
        left -= 1;
        timer.current = setTimeout(tick, 1000);
        return;
      }
      void refreshDropAlerts(api).then((sent) =>
        setTest({
          busy: false,
          message: sent
            ? 'Alert sent. Tap it to open the claim card, then remove the test drop below.'
            : 'Notifications are off for this app. Turn them on in Android settings, then try again.',
        }),
      );
    };
    tick();
  }

  async function removeTest() {
    setTest({ busy: true, message: 'Removing the test drop…' });
    try {
      const count = await removeTestDrops(api);
      void refreshDropAlerts(api);
      setTest({
        busy: false,
        message: count ? 'Test drop removed.' : 'There was no test drop to remove.',
      });
    } catch (e) {
      setTest({ busy: false, message: (e as Error).message });
    }
  }

  useFocusEffect(
    useCallback(() => {
      void reload();
    }, [reload]),
  );

  return (
    <ScrollView style={styles.flex} contentContainerStyle={styles.container}>
      <Card>
        <Text style={styles.label}>Saved so far</Text>
        <Text style={styles.total}>
          {data ? formatCents(data.savings.total_refunded_cents) : '—'}
        </Text>
        {data?.savings.alert_accuracy != null ? (
          <Text style={styles.muted}>
            {Math.round(data.savings.alert_accuracy * 100)}% of decided claims were refunded
          </Text>
        ) : null}
      </Card>
      <Card>
        <Text style={styles.label}>Signed in as</Text>
        <Text style={styles.value}>{data?.me.email ?? '—'}</Text>
        <Text style={styles.label}>Time zone</Text>
        <Text style={styles.value}>{data?.me.time_zone ?? '—'}</Text>
      </Card>
      <Button
        title="Costco warehouse for prices"
        variant="secondary"
        onPress={() => navigation.navigate('DropsTab', { screen: 'ChooseWarehouse' })}
      />
      <Card>
        <Text style={styles.label}>Test price-drop alerts</Text>
        <Text style={styles.muted}>
          Makes a pretend purchase and a sale price for it, then sends the alert 10 seconds later so
          you can leave the app and see it arrive. Remove it when you&apos;re done.
        </Text>
        {test.message ? <Text style={styles.value}>{test.message}</Text> : null}
      </Card>
      <Button
        title="Send a test price drop"
        variant="secondary"
        busy={test.busy}
        onPress={() => void sendTestDrop()}
      />
      <Button
        title="Remove the test drop"
        variant="secondary"
        disabled={test.busy}
        onPress={() => void removeTest()}
      />
      <Button
        title="Sign out"
        variant="secondary"
        busy={busy}
        onPress={async () => {
          setBusy(true);
          await signOut();
        }}
      />
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.background },
  container: { padding: space.lg },
  label: { fontSize: 13, color: colors.muted, marginTop: space.xs },
  value: { fontSize: 16, color: colors.text, marginBottom: space.sm },
  total: { fontSize: 32, fontWeight: '800', color: colors.success },
  muted: { fontSize: 14, color: colors.muted },
});
