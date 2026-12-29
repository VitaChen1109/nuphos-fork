package ai.nuphos.android

// Trial only. The real app against the backend people-mention-stack.ts starts, signed in as one fictional person and
// driven by touches and typing found through accessibility.
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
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
class PeopleMentionLiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val phase = InstrumentationRegistry.getArguments().getString("phase") ?: "light"
    private val app get() = inst.targetContext.applicationContext as NuphosApplication
    private val ui get() = inst.uiAutomation
    @get:Rule val name = TestName()
    private lateinit var config: JSONObject
    private fun note(text: String) { Log.i("PeopleMentionLive", "[$phase] $text") }

    @Before fun signIn() {
        check(BuildConfig.DEBUG && NuphosApi.BASE_URL.startsWith("http://127.0.0.1:")) { "Not a local build" }
        config = JSONObject(File(app.filesDir, "people-mention.json").readText())
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        app.getSharedPreferences("nuphos.prefs", Context.MODE_PRIVATE).edit().putString("nuphos.workspace.lastTeamId", config.getString("teamId")).commit()
        app.tokenStore.write(config.getString("token"))
        inst.runOnMainSync { app.authSession.restore() }
        until("the app to sign in", 30_000) { app.authSession.state is AuthSession.State.SignedIn }
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).setAction(Intent.ACTION_MAIN))
        tapTag("home-tab-chats")
        // Under a group's name its row also reads the last message.
        tap("the group") { nodes().firstOrNull { node -> node.words().any { it.startsWith(config.getString("title")) } } }
        until("the group") { field() != null }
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
    private fun tapTag(tag: String) = tap("#$tag") { byTag(tag) }

    private fun shoot(name: String) {
        Thread.sleep(700)
        val bitmap = ui.takeScreenshot() ?: return
        val dir = File(app.getExternalFilesDir(null), "people-mention").apply { mkdirs() }
        File(dir, "$phase-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun field() = nodes().firstOrNull { it.isEditable && it.words().any { text -> "Message ${config.getString("title")}" in text } }
        ?: nodes().firstOrNull { it.isEditable }
    private fun written() = field()?.text?.toString().orEmpty()
    /** Replaces the draft; the cursor ends after it. */
    private fun type(value: String) {
        val field = field() ?: stuck("no message field")
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })) { "The draft was not set" }
        until("the draft") { written() == value }
    }
    /** What the open `@` menu says, from the top; rows below its fold are scrolled to, then it is put back. */
    private fun menuRows(): List<String> {
        val rows = linkedSetOf<String>()
        fun words(node: AccessibilityNodeInfo?): List<String> =
            if (node == null) emptyList() else node.words() + (0 until node.childCount).flatMap { words(node.getChild(it)) }
        fun read() = byTag("composer-mentions")?.also { menu ->
            for (index in 0 until menu.childCount) words(menu.getChild(index)).joinToString(", ").takeIf { it.isNotBlank() }?.let(rows::add)
        }
        read()
        repeat(4) {
            if (byTag("composer-mentions")?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) != true) return@repeat
            Thread.sleep(700); read()
        }
        repeat(4) { if (byTag("composer-mentions")?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) == true) Thread.sleep(500) }
        return rows.toList()
    }
    private fun open(query: String): List<String> {
        tap("the message field") { field() }
        type(query)
        until("the @ menu", 30_000) { byTag("composer-mentions") != null }
        Thread.sleep(2_000) // People and Bots are read apart.
        return menuRows()
    }
    private fun pick(email: String) {
        // Two rows read the same name; the email under a finger is what tells them apart.
        tap("the row of $email") { nodes().firstOrNull { email in it.words() } }
        until("the pick") { "@Casey Morgan" in written() }
    }
    private fun send(what: String) {
        tapTag("composer-send")
        until("the field to empty") { written().let { it.isEmpty() || it.startsWith("Message ") } }
        until("the message in the chat") { texts().any { what in it } }
        Thread.sleep(2_000)
        note("sent: $what")
    }

    @Test fun menu() {
        val rows = open("@")
        note("the @ menu offers ${rows.size}: $rows")
        shoot("menu")
        val people = rows.filter { "Casey Morgan" in it || "Sam Park" in it }
        if (rows.take(3).toSet() != people.toSet() || people.size != 3) stuck("the three people are not first: $rows")
        if (rows.none { "Launch planner" in it }) stuck("the Bot is not offered: $rows")
        if (rows.any { "Alex Rivera" in it || "Noah Outside" in it }) stuck("the viewer or someone outside the chat is offered: $rows")
    }

    /** Picked, then deleted before sending. */
    @Test fun deleted() {
        open("@casey")
        pick(config.getString("caseyEmail"))
        type("This one is for nobody by name")
        send("nobody by name")
    }

    @Test fun picked() {
        note("typing the email offers: ${open("@${config.getString("caseyEmail").substringBefore('@').take(12)}")}")
        note("the menu for @casey: ${open("@casey")}")
        shoot("casey")
        pick(config.getString("caseyEmail"))
        type(written() + "can you check the pricing page?")
        shoot("picked")
        send("the pricing page")
        shoot("sent")
    }

    private companion object {
        const val TAG_KEY = "androidx.compose.ui.semantics.testTag"
    }
}
