import { ScrollView, StyleSheet, Text } from 'react-native';

import { savingsReader } from '../prices/savingsReader';
import { Button, Card } from '../ui/components';
import { colors, space } from '../ui/theme';

/** One-time setup: turning on the accessibility service that reads the Costco app. */
export function ReaderSetup({ what }: { what: string }) {
  return (
    <ScrollView style={styles.flex} contentContainerStyle={styles.container}>
      <Card>
        <Text style={styles.title}>Let the app read the Costco app</Text>
        <Text style={styles.body}>
          The app opens the Costco app and reads your {what} for you. Android needs your permission
          once.
        </Text>
        <Text style={styles.body}>1. Tap Open settings.</Text>
        <Text style={styles.body}>
          2. Under Downloaded apps (or Installed apps), tap &quot;Price Match Tracker: read the
          Costco app&quot; and turn it on.
        </Text>
        <Text style={styles.body}>3. Come back here.</Text>
        <Text style={styles.note}>
          It only works inside the Costco app and only right after you tap Read. Nothing else on
          your phone is read, and only prices and purchased items are saved to your account.
        </Text>
      </Card>
      <Button title="Open settings" onPress={() => savingsReader.openSettings()} />
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.background },
  container: { padding: space.lg },
  title: { fontSize: 18, fontWeight: '700', color: colors.text, marginBottom: space.xs },
  body: { fontSize: 15, color: colors.text, lineHeight: 21, marginTop: space.xs },
  note: { fontSize: 14, color: colors.muted, lineHeight: 20, marginTop: space.sm },
});
