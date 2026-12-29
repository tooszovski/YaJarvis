package local.yajarvis.session

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * YJ-150: the wiring of the foreground wake check in MainActivity. `:app` has no host test source set, so this test
 * reads the source with comments removed (as [AppThemeSourceTest] does). It is a check of known mistakes, not a
 * Compose or lifecycle run: the device gate in the README still applies.
 */
class ForegroundWakeSourceTest {
    private val main: String by lazy {
        val dir = File(requireNotNull(System.getProperty("yajarvis.appSources")) { "Gradle must set yajarvis.appSources" })
        stripComments(File(dir, "MainActivity.kt").readText())
    }

    private fun stripComments(source: String) =
        source.replace(Regex("""/\*[\s\S]*?\*/"""), " ").replace(Regex("""//[^\n]*"""), "")

    /** The body of the first function whose declaration contains [signature]. */
    private fun body(signature: String): String {
        val at = main.indexOf(signature)
        assertTrue("missing $signature", at >= 0)
        val open = main.indexOf('{', at)
        var depth = 0
        for (i in open until main.length) {
            if (main[i] == '{') depth++
            if (main[i] == '}') {
                depth--
                if (depth == 0) return main.substring(open + 1, i)
            }
        }
        error("unbalanced $signature")
    }

    @Test fun onlyTheExplicitTapHandlerStartsTheCheck() {
        assertEquals("one start call", 1, Regex("""\bscreenWake\.start\(""").findAll(main).count())
        val tap = body("private fun startScreenWake()")
        assertTrue(tap.contains("screenWake.start(visible() && focused, allowed())"))
        // A missing permission is requested and the handler returns: a new tap is needed.
        assertTrue(tap.contains("if (!allowed()) return request.launch(Manifest.permission.RECORD_AUDIO)"))
        // No service, no notification, no intent on this path.
        for (word in listOf("Intent", "BackgroundMicService", "notifications", "startService")) {
            assertFalse("start path uses $word", tap.contains(word))
        }
        // The permission results, the resume, the start and the creation never start it.
        for (signature in listOf("override fun onResume()", "override fun onStart()", "override fun onCreate(")) {
            assertFalse("$signature starts the check", body(signature).contains("startScreenWake()"))
        }
        val callbacks = Regex("""registerForActivityResult\(ActivityResultContracts\.RequestPermission\(\)\)\s*\{[^}]*}""")
            .findAll(main).toList()
        assertEquals("the two permission callbacks", 2, callbacks.size)
        for (callback in callbacks) {
            assertFalse("a permission result touches the check", callback.value.contains("screenWake"))
        }
        assertEquals("only the start button refers to the handler", 1, Regex("""::startScreenWake\b""").findAll(main).count())
    }

    @Test fun everyLifecyclePathStopsTheCheck() {
        val stop = "screenWake.stop(ForegroundWakeStop.LEFT_SCREEN)"
        for (signature in listOf(
            "override fun onPause()", "override fun onStop()", "override fun onDestroy()",
            "override fun onWindowFocusChanged(", "private fun leaveAudio()", "private fun closeProcess()"
        )) {
            assertTrue("$signature does not stop the check", body(signature).contains(stop))
        }
        // The focus loss stops it on the loss branch, not on the gain.
        val focus = body("override fun onWindowFocusChanged(")
        assertTrue(focus.indexOf(stop) > focus.indexOf("return"))
        assertTrue(main.contains("BackHandler(enabled = screenWakeState.active) { screenWake.stop(ForegroundWakeStop.BACK) }"))
        assertTrue(main.contains("private fun stopScreenWake() = screenWake.stop(ForegroundWakeStop.USER)"))
    }

    @Test fun preparingStatusDoesNotClaimTheMicrophoneIsClosed() {
        val active = body("private fun ScreenWakeActive(")
        val preparing = active.substringAfter("ForegroundWakeStage.PREPARING ->")
            .substringBefore("ForegroundWakeStage.LISTENING ->")
        assertTrue(preparing.contains("Подготовка проверки"))
        assertFalse(preparing.contains("микрофон пока закрыт"))
    }

    @Test fun watchdogTerminationDoesNotWaitForTaskCleanup() {
        val audio = stripComments(File(requireNotNull(System.getProperty("yajarvis.audioRuntimeSource"))).readText())
        val termination = audio.substringAfter("private fun terminate() {").substringBefore("}")
        assertEquals("Process.killProcess(Process.myPid())", termination.trim())
        assertFalse(termination.contains("appTasks"))
        assertFalse(termination.contains("finishAndRemoveTask"))
        assertFalse(termination.contains("startActivity"))
    }

    @Test fun theActiveScreenShowsStatusAndStopOnly() {
        val screen = body("private fun AudioScreen(")
        assertTrue(Regex("""if \(waking\) \{\s*ScreenWakeActive\(wake, now\)\s*} else \{""").containsMatchIn(screen))
        val active = body("private fun ScreenWakeActive(")
        assertTrue(active.contains("Button(wake.stop"))
        // The check never runs a command, plays sound or copies anything.
        for (word in listOf("dispatch", "Event.", "Clipboard", "speak", "submit")) {
            assertFalse("active check screen uses $word", active.contains(word))
        }
    }
}
