package ai.nuphos.android

// End-to-end check of voice input in the Inbox: the real app against inbox-voice-stack.ts, signed in as one person and driven by
// touches found through accessibility. It records with the device's own microphone; the emulator's hears silence.
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.nuphos.android.data.NuphosApi
import ai.nuphos.android.session.AuthSession
import org.json.JSONObject
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class InboxVoiceLiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val phase = InstrumentationRegistry.getArguments().getString("phase") ?: "head-light"
    private val theme = phase.substringAfter('-')
    private val app get() = inst.targetContext.applicationContext as NuphosApplication
    private val ui get() = inst.uiAutomation
    @get:Rule val name = TestName()
    private lateinit var config: JSONObject
    private fun question(key: String) = config.getJSONObject("questions").getString(key)
    /** What the stand-in for speech to text answers to any recording. */
    private val said get() = config.getString("said")

    private fun note(text: String) { Log.i("InboxVoiceLive", "[$phase] $text") }

    @Before fun signIn() {
        check(BuildConfig.DEBUG && NuphosApi.BASE_URL.startsWith("http://127.0.0.1:")) { "Not a local build" }
        config = JSONObject(File(app.filesDir, "ready.json").readText())
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        app.getSharedPreferences("nuphos.prefs", Context.MODE_PRIVATE).edit().putString("nuphos.workspace.lastTeamId", config.getString("teamId")).commit()
        app.tokenStore.write(config.getString("token"))
        inst.runOnMainSync { app.authSession.restore() }
        until("the app to sign in", 30_000) { app.authSession.state is AuthSession.State.SignedIn }
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).setAction(Intent.ACTION_MAIN))
        tapTag("home-tab-inbox")
    }

    private fun <T : Any> poll(ms: Long, find: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            find()?.let { return it }
            if (SystemClock.uptimeMillis() > end) return null
            Thread.sleep(150)
        }
    }
    private fun until(what: String, ms: Long = 20_000, ready: () -> Boolean) {
        if (poll(ms) { if (ready()) true else null } == null) stuck("waiting for $what")
    }
    private fun stuck(what: String): Nothing {
        shoot("stuck-${name.methodName}")
        note("stuck: $what; on screen: ${texts().take(40)}; tags: ${nodes().mapNotNull { it.tag() }.distinct().take(60)}")
        throw AssertionError("Stuck: $what")
    }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        ui.clearCache()
        fun add(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser) found += node
            for (index in 0 until node.childCount) add(runCatching { node.getChild(index) }.getOrNull())
        }
        ui.windows.forEach { window -> add(runCatching { window.root }.getOrNull()) }
        return found
    }
    private fun AccessibilityNodeInfo.words() = listOfNotNull(text?.toString(), contentDescription?.toString())
    private fun AccessibilityNodeInfo.tag(): String? =
        if (runCatching { refreshWithExtraData(TAG_KEY, Bundle()) }.getOrDefault(false)) extras.getCharSequence(TAG_KEY)?.toString() else null
    private fun texts() = nodes().flatMap { it.words() }.filter { it.isNotBlank() }.distinct()
    private fun seen(text: String) = texts().any { text in it }
    private fun byText(text: String) = nodes().firstOrNull { text in it.words() }
    private fun byTag(tag: String) = nodes().firstOrNull { it.tag() == tag }

    private fun tap(what: String, find: () -> AccessibilityNodeInfo?) {
        poll(20_000, find) ?: stuck("cannot find $what")
        Thread.sleep(400) // Read again once a sheet or menu has stopped moving.
        val at = Rect().also((find() ?: stuck("lost $what"))::getBoundsInScreen)
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, at.exactCenterX(), at.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            if (!ui.injectInputEvent(event, true)) note("the system refused a touch")
            event.recycle()
            Thread.sleep(60)
        }
    }
    private fun tapText(text: String) = tap("\"$text\"") { byText(text) }
    private fun tapTag(tag: String) = tap("#$tag") { byTag(tag) }

    private fun shoot(name: String) {
        Thread.sleep(700)
        val bitmap = ui.takeScreenshot() ?: return
        val dir = File(app.getExternalFilesDir(null), "inbox-voice").apply { mkdirs() }
        File(dir, "$phase-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun type(tag: String, value: String) {
        val field = byTag(tag) ?: stuck("no #$tag")
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })) { "#$tag was not set" }
    }
    private fun field() = byTag("bot-question-answer")?.text?.toString().orEmpty()
    private fun bounds(node: AccessibilityNodeInfo?) = node?.let { Rect().also(it::getBoundsInScreen).toShortString() }

    private fun openOther(question: String) {
        tap("the question") { nodes().firstOrNull { node -> node.words().any { question in it } } }
        until("the question's page") { byTag("inbox-detail") != null }
        if (byTag("bot-question-answer") == null) tapTag("bot-question-other")
        until("the answer field") { byTag("bot-question-answer") != null }
    }
    private fun record(): Boolean {
        tapText(MIC)
        // The first time, Android's own dialog asks for the microphone.
        val asked = poll(4_000) { byText(ALLOW) } != null
        if (asked) { shoot("permission"); tapText(ALLOW) }
        until("the recording") { byText(FINISH)?.isEnabled == true }
        Thread.sleep(3_000)
        return asked
    }

    @Test fun answer() {
        openOther(question(theme))
        type("bot-question-answer", "Not yet.")
        until("the typed words") { field() == "Not yet." }
        shoot("idle")
        val mic = byText(MIC)
        note("microphone shown=${mic != null}, clickable name=\"$MIC\" at ${bounds(mic)}; send named \"${byTag("bot-question-send")?.words()}\" at ${bounds(byTag("bot-question-send"))}")
        note("Android asked for the microphone=${record()}")
        if (byText(ARROW)?.isEnabled != true) stuck("the bar has no arrow")
        note("recording bar: square at ${bounds(byText(FINISH))}, arrow at ${bounds(byText(ARROW))}, cancel at ${bounds(byText("Cancel voice input"))}")
        shoot("recording")
        tapText(FINISH)
        until("the transcript in the field", 60_000) { field() == "Not yet. $said" }
        note("field after dictation: \"${field()}\"")
        shoot("transcribed")
        Thread.sleep(6_000) // The stack reads the database meanwhile: nothing may have been answered.
        if (byTag("bot-question-answer") == null) stuck("the question was answered by itself")
        type("bot-question-answer", "Not yet. Security review ends on Friday ($theme).")
        until("the edit") { field().endsWith("Friday ($theme).") }
        shoot("edited")
        tapTag("bot-question-send")
        until("the page to close or settle", 30_000) { byTag("bot-question-answer") == null }
        note("sent")
        shoot("sent")
    }

    /** The bar's arrow: one touch, and what was typed and said is the answer. */
    @Test fun arrow() {
        openOther(question("arrow"))
        type("bot-question-answer", "Not yet.")
        until("the typed words") { field() == "Not yet." }
        record()
        shoot("recording")
        tapText(ARROW)
        until("the question to be answered", 60_000) { !seen(question("arrow")) }
        note("sent by the arrow; nothing else was touched")
        shoot("sent")
    }

    /** A recording left behind: nothing is transcribed, and neither question gets words. */
    @Test fun leaving() {
        openOther(question("other"))
        record()
        tapTag("inbox-back")
        until("the list") { byTag("inbox-detail") == null }
        Thread.sleep(5_000)
        openOther(question("other"))
        until("the microphone again") { byText(MIC) != null }
        if (said in field()) stuck("the words of a recording left behind are there")
        note("reopened after leaving a recording: words from it=false, recording bar=${byTag("composer-voice-bar") != null}")
        shoot("reopened")
    }

    /** Whether the system itself is held awake for a window: its wake lock, not the app's own state. */
    private fun awake() = android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand("dumpsys power"))
        .bufferedReader().use { it.readText() }.lines().any { "SCREEN_BRIGHT_WAKE_LOCK" in it && "'WindowManager" in it }
    private fun other(index: Int) = tap("Other of question $index") { nodes().filter { it.tag() == "bot-question-other" }.getOrNull(index) }

    /** Record in the first field of a form, open the second meanwhile, cancel, close the second. Only then may the screen turn off again. */
    @Test fun form() {
        tap("the form") { nodes().firstOrNull { node -> node.words().any { question("form") in it } } }
        until("the form's page") { byTag("inbox-detail") != null }
        until("both questions") { nodes().count { it.tag() == "bot-question-other" } == 2 }
        if (awake()) stuck("the screen is held on before anything was recorded")
        other(0)
        until("the first field") { byTag("bot-question-answer") != null }
        record()
        until("the screen to be held on while recording") { awake() }
        other(1)
        until("the second field") { byTag("bot-question-answer") != null }
        shoot("recording")
        tapText("Cancel voice input")
        until("both fields") { nodes().count { it.tag() == "bot-question-answer" } == 2 }
        until("the screen to be let go once canceled") { !awake() }
        other(1)
        until("the second field to close") { nodes().count { it.tag() == "bot-question-answer" } == 1 }
        Thread.sleep(3_000)
        // The item says which it has to be on each side.
        note("SCREEN after the recording and the second field are closed: ${if (awake()) "held on" else "may turn off"}")
        shoot("closed")
    }

    private fun fields() = nodes().filter { it.tag() == "bot-question-answer" }
    private fun typeAt(index: Int, value: String) {
        val field = fields().getOrNull(index) ?: stuck("no field $index")
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })) { "Field $index was not set" }
        until("the words in field $index") { fields().getOrNull(index)?.text?.toString() == value }
    }
    private fun stillAsked(moment: String) {
        Thread.sleep(2_000)
        if (byTag("inbox-detail") == null || byTag("composer-voice-bar") == null) stuck("the form did not wait: $moment")
        note("WAITS $moment: still open; Send enabled=${byTag("bot-question-send")?.isEnabled}")
    }

    /** Send, and Return in the other field, touched while the first field of a complete form records and is transcribed. */
    @Test fun waits() {
        tap("the form") { nodes().firstOrNull { node -> node.words().any { question("waits") in it } } }
        until("both questions") { nodes().count { it.tag() == "bot-question-other" } == 2 }
        other(0)
        until("the first field") { fields().size == 1 }
        other(1)
        until("both fields") { fields().size == 2 }
        typeAt(0, "Not yet.")
        typeAt(1, "Not yet. Ask Grace.")
        until("Send") { byTag("bot-question-send")?.isEnabled == true }
        record()
        shoot("recording")
        tapTag("bot-question-send")
        stillAsked("Send while recording")
        tapText(FINISH)
        until("the transcription") { byText("Transcribing…") != null }
        tapTag("bot-question-send")
        stillAsked("Send while transcribing")
        shoot("transcribing")
        tapTag("bot-question-answer")
        Thread.sleep(1_000)
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) ui.injectInputEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER), true)
        stillAsked("Return while transcribing")
        until("Send again", 60_000) { byTag("bot-question-send")?.isEnabled == true }
        if (ui.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD })
            ui.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        until("the transcript in the first field") { fields().firstOrNull()?.text?.toString() == "Not yet. $said" }
        shoot("transcribed")
        tapTag("bot-question-send")
        until("the form to be answered", 30_000) { !seen(question("waits")) }
        note("sent by one touch on Send")
        shoot("sent")
    }

    /** The waiting Send in the other theme; canceled, it can be used again, and nothing is sent. */
    @Test fun waiting() {
        tap("the form") { nodes().firstOrNull { node -> node.words().any { question("form") in it } } }
        until("both questions") { nodes().count { it.tag() == "bot-question-other" } == 2 }
        tapText("Blog")
        other(0)
        until("the first field") { fields().size == 1 }
        typeAt(0, "Not yet.")
        record()
        stillAsked("Send left alone while recording")
        shoot("recording")
        tapText("Cancel voice input")
        until("Send again") { byTag("bot-question-send")?.isEnabled == true && fields().size == 1 }
        note("canceled: Send can be used again, words=\"${field()}\"")
        shoot("canceled")
    }

    private companion object {
        const val MIC = "Voice input"
        const val FINISH = "Transcribe and edit"
        const val ARROW = "Transcribe and send"
        const val ALLOW = "While using the app"
        const val TAG_KEY = "androidx.compose.ui.semantics.testTag"
    }
}
