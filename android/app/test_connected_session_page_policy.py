"""Regression checks for the actual connected UI entry. Device interaction remains separate."""
import pathlib
import unittest
import runpy

code_only = runpy.run_path(str(pathlib.Path(__file__).with_name("panel_gate.py")))["code_only"]

SOURCE = pathlib.Path(__file__).parent / 'src/connected/kotlin/ConnectedSessionPage.kt'


class ConnectedPagePolicy(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = code_only(SOURCE.read_text())

    def test_explicit_revision_bound_actions(self):
        for expression in (
            'session.confirmCatalogLoad(notice.serial)',
            'session.bindScenario(slot, catalog.serial, entry.index)',
            'session.launchScenario(card.serial)',
            'session.grantAiConsent(consent.prompt)',
            'session.previewAi(made.draft)',
            'session.sendAi(preview.serial)',
            'session.cancelOperation(op.ticket)',
        ):
            self.assertEqual(self.source.count(expression), 1, expression)
        self.assertIn('if (preview.sendable && preview.blockedText == null)', self.source)
        self.assertIn('Button({ act(session.sendAi(preview.serial)) }', self.source)
        self.assertEqual(self.source.count('TypedDraft.fromAiKeyboard(draft)'), 1)

    def test_credential_entry_disclosure_and_count_only(self):
        credentials = self.source.split('private fun CredentialsSection(', 1)[1].split('private fun CredentialRow(', 1)[0]
        self.assertLess(credentials.index('PrivateEntryWarning()'), credentials.index('EntryPanel(session'))
        self.assertLess(credentials.index('YandexScopeLines()'), credentials.index('CredentialRow(session'))
        entry = self.source.split('private fun EntryPanel(', 1)[1].split('private fun credentialKeys(', 1)[0]
        self.assertLess(entry.index('Text(entry.noticeText)'), entry.index('session.acceptEntryNotice()'))
        self.assertIn('CredentialKeyboard(entry.length,', entry)
        self.assertEqual(self.source.count('session.typeCredentialChar(action.char)'), 1)
        self.assertIn('remember(screen, projection.entry != null)', self.source)

    def test_lifecycle_and_local_draft(self):
        self.assertIn('BackHandler { back() }', self.source)
        self.assertIn('if (projection.screen != null) session.leave() else onLeave()', self.source)
        self.assertIn('key(visit) { AiSection(', self.source)
        self.assertIn('session.aiDraftChanged()', self.source)
        self.assertIn('YaJarvisTheme(display)', self.source)
        for forbidden in ('rememberSaveable', 'TextField(', 'LocalClipboardManager', 'session.start(', 'session.shutdown('):
            self.assertNotIn(forbidden, self.source)


if __name__ == '__main__':
    unittest.main()
