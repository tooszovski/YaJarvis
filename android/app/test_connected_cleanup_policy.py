import pathlib
import unittest

SOURCE = pathlib.Path(__file__).parent / 'src/connected/kotlin/ConnectedRemoteFeatures.kt'

class ConnectedCleanupPolicy(unittest.TestCase):
    def test_preflight_is_explicit_and_activation_closed(self):
        source = SOURCE.read_text()
        entry = source.split('override fun enter()', 1)[1].split('private fun start', 1)[0]
        self.assertNotIn('LocalReadiness.run', entry)
        self.assertNotIn('ConnectedComposition.create', source)
        self.assertIn('enabled = false', source)
        self.assertIn('DEVICE_PENDING', source)

    def test_stale_result_and_deadline(self):
        source = SOURCE.read_text()
        self.assertIn('id == sequence && !cancel.cancelled', source)
        self.assertIn('if (signal === cancel)', source)
        self.assertIn('processRemoteBlocked = true', source)
        self.assertIn('main.postDelayed(it, remaining)', source)
        self.assertIn('processOwner = null', source)

    def test_callback_checks_monotonic_deadline_before_removal_and_result(self):
        source = SOURCE.read_text()
        callback = source.split('val completed = result', 1)[1].split('private fun stop()', 1)[0]
        check = callback.index('ConnectedClock.nowMillis() >= cleanupDeadlineMillis')
        self.assertLess(check, callback.index('main.removeCallbacks(it)'))
        self.assertLess(check, callback.index('if (entered && id == sequence'))
        self.assertIn('deadline?.run()', callback)
        self.assertIn('cleanupDeadlineMillis = minOf(cleanupDeadlineMillis, now + 2000L)', source)
        self.assertIn('cleanupDeadlineMillis = ConnectedClock.nowMillis() + 17000L', source)

    def test_late_stop_never_extends_original_deadline(self):
        source = SOURCE.read_text()
        stop = source.split('private fun stop()', 1)[1].split('override fun leave', 1)[0]
        self.assertIn('val now = ConnectedClock.nowMillis()', stop)
        self.assertIn('cleanupDeadlineMillis = minOf(cleanupDeadlineMillis, now + 2000L)', stop)
        self.assertIn('val remaining = cleanupDeadlineMillis - ConnectedClock.nowMillis()', stop)
        self.assertIn('if (remaining <= 0L) it.run() else main.postDelayed(it, remaining)', stop)
        self.assertNotIn('cleanupDeadlineMillis = ConnectedClock.nowMillis() + 2000L', stop)

    def test_recreated_activity_waits_for_other_owner(self):
        source = SOURCE.read_text()
        self.assertIn('processOwner: ConnectedRemoteFeatures? by mutableStateOf(null)', source)
        self.assertIn('processOwner != null && processOwner !== this', source)
        self.assertIn('Ожидание завершения очистки предыдущей операции', source)
        self.assertEqual(source.count('enabled = !waitingForCleanup && !running && !blocked'), 2)
        self.assertIn('if (!waitingForCleanup) Text("Локальная проверка:', source)
        self.assertIn('BackHandler { if (!waitingForCleanup) onLeave() }', source)
        self.assertIn('currentRemote?.host?.remoteChanged()', source)


if __name__ == "__main__":
    unittest.main()
