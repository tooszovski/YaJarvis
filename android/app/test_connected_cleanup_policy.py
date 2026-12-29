import pathlib
import unittest


SOURCE = pathlib.Path(__file__).parent / 'src/connected/kotlin/ConnectedRemoteFeatures.kt'


class ConnectedCleanupPolicy(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = SOURCE.read_text()

    def test_deadline_is_generation_scoped_and_cancelled(self):
        source = self.source
        self.assertIn('val generation = ++cleanupGeneration', source)
        self.assertIn('Runnable { finishDiscard(false, generation) }', source)
        self.assertIn('old.closeAfterCleanup { ok -> main.post { finishDiscard(ok, generation) } }', source)
        self.assertIn('if (!cleaning || generation != cleanupGeneration) return', source)
        self.assertIn('cleanupTimer?.let { main.removeCallbacks(it) }', source)
        self.assertIn('cleanupDeadline = SystemClock.elapsedRealtime() + 2000L', source)
        self.assertIn('main.postDelayed(timer, 2000L)', source)

    def test_process_admission_releases_and_notifies_current_host_on_failure(self):
        source = self.source
        self.assertIn('override val busy: Boolean get() = processOwner != null', source)
        finish = source.split('private fun finishDiscard', 1)[1].split('private fun update', 1)[0]
        self.assertIn('if (!success) processRemoteBlocked = true', finish)
        self.assertIn('if (processOwner === this) processOwner = null', finish)
        self.assertIn('if (currentRemote !== this) currentRemote?.host?.remoteChanged()', finish)
        self.assertIn('if (currentRemote === this) currentRemote = null', source)
        self.assertIn('if (blocked) return RemoteEntry.BLOCKED', source)

    def test_fallback_uses_display_theme_and_readable_style(self):
        fallback = self.source.split('if (session == null || starting || cleaning)', 1)[1]
        self.assertIn('YaJarvisTheme(display)', fallback)
        self.assertIn('MaterialTheme.typography.bodyLarge', fallback)


if __name__ == '__main__':
    unittest.main()
