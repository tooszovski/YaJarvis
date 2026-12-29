package local.yajarvis.session

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-164: the wiring of the local voice reply in MainActivity. `:app` has no host test source set, so this test reads
 * the sources with comments removed (as [ForegroundWakeSourceTest] does). The behaviour of the binding itself is
 * tested in `VoiceBindingTest`. This is a check of known mistakes, not a Compose or lifecycle run: the device
 * checklist in VoiceReplies.kt still applies.
 */
class VoiceReplySourceTest {
    private val dir: File by lazy {
        File(requireNotNull(System.getProperty("yajarvis.appSources")) { "Gradle must set yajarvis.appSources" })
    }
    private val main: String by lazy { stripComments(File(dir, "MainActivity.kt").readText()) }
    private val panel: String by lazy { stripComments(File(dir, "VoiceReplies.kt").readText()) }

    private fun stripComments(source: String) =
        source.replace(Regex("""/\*[\s\S]*?\*/"""), " ").replace(Regex("""//[^\n]*"""), "")

    private fun count(text: String, part: String) = Regex(Regex.escape(part)).findAll(text).count()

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

    private fun assertBefore(text: String, first: String, second: String) {
        val a = text.indexOf(first)
        val b = text.indexOf(second)
        assertTrue("missing $first", a >= 0)
        assertTrue("missing $second", b >= 0)
        assertTrue("$first must come before $second", a < b)
    }

    @Test fun oneLoopAfterTheCoordinatorAndOneRunnerBeforeTheSession() {
        assertEquals(1, count(main, "VoiceLoop("))
        assertBefore(main, "private val commands = CommandCoordinator(", "private val voiceLoop = VoiceLoop(commands, ")
        assertEquals(1, count(main, "VoiceBinding("))
        assertEquals(1, count(main, "androidReplyAudio("))
        assertEquals(1, count(main, "ReplyBankAudio.backend(this)"))
        val create = body("override fun onCreate(")
        assertBefore(create, "ReplyBankAudio.backend(this)", "voice = VoiceBinding(")
        assertBefore(create, "voice = VoiceBinding(", "session = Session(")
        assertTrue(create.contains("voiceLoop, androidReplyAudio(this, replyBackend)"))
    }

    @Test fun theRenderObservesTheCoordinatorFirstThenTheLoopOnce() {
        assertEquals(1, count(main, "voice.observe("))
        val create = body("override fun onCreate(")
        val render = create.substringAfter("render = {")
        assertBefore(render, "commands.observe(it)", "voice.observe(it)")
        assertBefore(render, "voice.observe(it)", "refreshCommands()")
    }

    @Test fun onlyAnAdmittedTapDispatchesSpeech() {
        // The single Speech dispatch is the binding callback, which runs for an admitted loop tap only.
        assertEquals(1, count(main, "Event.Speech("))
        assertTrue(main.contains("speech = { dispatch(Event.Speech(true)) }"))
        assertEquals(1, count(main, "voice.speak("))
        assertTrue(body("private fun speak()").contains("voice.speak(allowed())"))
        assertEquals(1, count(main, "voice.followUp("))
        assertTrue(body("private fun followUp(").contains("voice.followUp(ticket, allowed())"))
        assertEquals("only the follow-up control refers to the handler", 1, count(main, "::followUp"))
        // A missing permission goes to the existing launcher; the result starts nothing.
        assertTrue(main.contains("permission = { if (visible()) request.launch(Manifest.permission.RECORD_AUDIO) }"))
        val callbacks = Regex("""registerForActivityResult\(ActivityResultContracts\.RequestPermission\(\)\)\s*\{[^}]*}""")
            .findAll(main).toList()
        assertEquals(2, callbacks.size)
        for (callback in callbacks) assertFalse(callback.value.contains("voice"))
        for (signature in listOf(
            "override fun onCreate(", "override fun onStart()", "override fun onResume()",
            "override fun onWindowFocusChanged(", "private fun syncCommands()", "private fun refreshCommands()"
        )) {
            val text = body(signature)
            for (call in listOf("voice.speak(", "voice.followUp(", "voice.replies(", "speak()", "followUp(")) {
                assertFalse("$signature calls $call", text.contains(call))
            }
        }
    }

    @Test fun theOptInIsAVisibleTapOnlyAndNeverSaved() {
        assertEquals(1, count(main, "voice.replies("))
        assertTrue(body("private fun voiceReplies(").contains("voice.replies(enabled)"))
        assertEquals(1, count(main, "::voiceReplies"))
        assertFalse(main.contains("replies(true)"))
        assertFalse(body("override fun onSaveInstanceState(").contains("voice"))
        assertTrue(panel.contains("onValueChange = voice.replies"))
        assertTrue(panel.contains("role = Role.Switch"))
    }

    @Test fun everyDepartureLeavesTheLoopBeforeTheCoordinator() {
        assertBefore(body("private fun leaveCommands("), "voice.leave(reason)", "commands.leave()")
        val sync = body("private fun syncCommands()")
        assertBefore(sync, "voice.leave(Stop.USER)", "commands.leave()")
        assertTrue(sync.contains("voice.enter()"))
        assertTrue(body("override fun onPause()").contains("leaveCommands(Stop.PAUSE)"))
        assertTrue(body("override fun onStop()").contains("leaveCommands(Stop.BACKGROUND)"))
        val focus = body("override fun onWindowFocusChanged(")
        assertTrue(focus.indexOf("leaveCommands(Stop.WINDOW)") > focus.indexOf("return"))
        assertTrue(main.contains("BackHandler(enabled = audioScreen || state.operation != null || state.releasing || voice.held)"))
        assertTrue(main.contains("if (!audioScreen) leaveCommands(Stop.BACK)"))
        assertTrue(main.contains("if (state.operation != null || voiceHeld) interrupt(Stop.BACK)"))
        assertTrue(main.contains("else if (!state.releasing && !voiceHeld) leaveAudio()"))
        // Close only after the leave effect: VoiceBinding.close performs the leave first, and it comes first here.
        val destroy = body("override fun onDestroy()")
        assertBefore(destroy, "voice.close()", "commands.close()")
        assertBefore(destroy, "voice.close()", "session.close()")
        assertBefore(body("private fun closeProcess()"), "voice.close()", "commands.close()")
    }

    @Test fun everyOtherAdmissionRefusesWhileTheLoopIsHeld() {
        // Both are expression bodies: read up to the next declaration or the end of the line.
        assertTrue(main.substringAfter("private fun settingsAdmitted()").substringBefore("private fun").contains("!voice.held"))
        assertTrue(main.substringAfter("private fun commandAdmitted()").substringBefore("\n").contains("!voice.held"))
        for (signature in listOf(
            "private fun submit()", "private fun edit(", "private fun showAudio()", "private fun startDry()",
            "private fun startCapture()", "private fun startWake()", "private fun startScreenWake()",
            "private fun audioEvent("
        )) {
            assertTrue("$signature ignores the voice loop", body(signature).contains("voice.held"))
        }
        // A typed submit and an edit end the voice interaction first.
        assertBefore(body("private fun submit()"), "voice.edit()", "dispatch(Event.Text(text))")
        assertTrue(body("private fun edit(").contains("voice.edit()"))
        // The audio screen starts go through the guard; a stop always passes.
        assertTrue(main.contains("actions, ::audioEvent, ::closeProcess"))
        assertTrue(body("private fun audioEvent(").contains("event !is Event.Interrupt"))
    }

    @Test fun stopEndsAVoiceReplyAndTheScreenShowsTheLoop() {
        assertTrue(main.contains("stop = ::stopCommand"))
        assertBefore(body("private fun stopCommand()"), "voice.stop()", "interrupt(Stop.USER)")
        assertTrue(body("private fun stopCommand()").contains("\n        interrupt(Stop.USER)"))
        val screen = body("private fun CommandScreen(")
        assertTrue(screen.contains("val idle = state.idle && !voice.held"))
        assertTrue(screen.contains("if (running || voice.speaking) {"))
        assertTrue(screen.contains("VoiceReplyPanel(voice, idle)"))
        // The follow-up countdown keeps the screen reading the loop.
        assertTrue(body("private fun refreshCommands()").contains("loop.followUp != null"))
    }

    @Test fun theAppBuildsNoReplyContent() {
        // The payload comes only from the loop planner; the app never builds, picks or speaks a reply itself.
        for (text in listOf(main, panel)) {
            for (word in listOf(
                "ReplyRequest", "ReplyPayload", "SpokenText", "ReplyPlanner", "VoiceEffect", "replyDone", ".play(",
                "TextToSpeech", "Answer("
            )) {
                assertFalse("app source uses $word", text.contains(word))
            }
        }
        // The reply panel shows no answer, transcript or input text.
        for (word in listOf("answer", "state.", "input", "command")) assertFalse(panel.contains(word))
    }
}
