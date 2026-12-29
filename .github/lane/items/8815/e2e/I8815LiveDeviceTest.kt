package ai.nuphos.android

// #8815, end to end. The real app on the real backend of i8815-stack.ts, signed in, opened by the app's
// own conversation link and driven by touches found through accessibility. It records what is on screen; item.json says what that has to be.
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.nuphos.android.data.NuphosApi
import ai.nuphos.android.session.AuthSession
import ai.nuphos.android.session.ConversationLink
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(AndroidJUnit4::class)
class I8815LiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val phase = InstrumentationRegistry.getArguments().getString("i8815Phase") ?: "head-light"
    private val case = InstrumentationRegistry.getArguments().getString("i8815Case") ?: "card-refused"
    private val app get() = inst.targetContext.applicationContext as NuphosApplication
    private val ui get() = inst.uiAutomation
    private fun note(text: String) { Log.i("I8815", "[$phase $case] $text") }

    @Test fun open() {
        check(BuildConfig.DEBUG && NuphosApi.BASE_URL.startsWith("http://127.0.0.1:")) { "Not a local build" }
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        val team = config.getString("teamId")
        app.getSharedPreferences("nuphos.prefs", Context.MODE_PRIVATE).edit().putString("nuphos.workspace.lastTeamId", team).commit()
        app.tokenStore.write(config.getString("token"))
        inst.runOnMainSync { app.authSession.restore() }
        until("the app to sign in", 30_000) { app.authSession.state is AuthSession.State.SignedIn }
        when (case) {
            // A waiting card in the Task, on a computer that refuses from the start.
            "card-refused" -> {
                computer("refuse")
                launch(Uri.parse(ConversationLink(team, config.getString("id")).url))
                until("the reply", 45_000) { shows("I need you to sign in first.") }
                tap("the Task summary") { word("Task summary") }
                tap("the question") { word(config.getString("question")) }
                refused(30_000)
                recovered("allow", "allowed")
            }
            // The same card while its computer is turned off: the backend answers for it.
            "card-offline" -> {
                computer("allow")
                computer("offline")
                try {
                    launch(Uri.parse(ConversationLink(team, config.getString("id")).url))
                    until("the reply", 45_000) { shows("I need you to sign in first.") }
                    tap("the Task summary") { word("Task summary") }
                    tap("the question") { word(config.getString("question")) }
                    refused(45_000, "offline")
                } catch (e: Throwable) { runCatching { computer("online") }; throw e }
                recovered("online", "online")
            }
            // The same card while its computer is connected and answers nothing: the app gives up by itself.
            "card-frozen" -> {
                computer("allow")
                launch(Uri.parse(ConversationLink(team, config.getString("id")).url))
                until("the reply", 45_000) { shows("I need you to sign in first.") }
                tap("the Task summary") { word("Task summary") }
                until("the question") { word(config.getString("question")) != null }
                computer("freeze")
                try {
                    tap("the question") { word(config.getString("question")) }
                    refused(45_000, "frozen")
                } catch (e: Throwable) { runCatching { computer("thaw") }; throw e }
                recovered("thaw", "thawed")
            }
            // The same card from Inbox, refused after its picture was shown.
            "card-dropped" -> {
                computer("allow")
                launch()
                tap("the Inbox tab", 45_000) { tagged("home-tab-inbox") }
                tap("the question in Inbox", 45_000) { word(config.getString("question")) }
                live()
                shoot("live")
                computer("refuse")
                refused(120_000)
            }
            // The computer's own screen from Computers, refused after its picture was shown.
            "computer-dropped" -> {
                computer("allow")
                launch()
                tap("Computers", 45_000) { tagged("home-runtimes") }
                // The local stack has four computers in no fixed order, so this one can be below the edge of the screen.
                tap("the computer's Desktop button", 45_000) { desktopButton() ?: run { if (tagged("runtime-inventory") != null) swipeUp(hold = 120); null } }
                live()
                shoot("live")
                computer("refuse")
                refused(120_000)
            }
            else -> error("No such case: $case")
        }
    }

    private val config by lazy { JSONObject(File(app.filesDir, "ready.json").readText()) }
    private fun launch(link: Uri? = null) = app.startActivity(Intent(app, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).apply { link?.let { setAction(Intent.ACTION_VIEW).setData(it) } })
    /** Turns the computer's screen program off or on. */
    private fun computer(step: String) {
        val open = URL("http://127.0.0.1:${config.getInt("controlPort")}/$step").openConnection() as HttpURLConnection
        open.connectTimeout = 10_000; open.readTimeout = 180_000
        note("computer: ${open.inputStream.bufferedReader().use { it.readText() }}")
    }
    /** Records what the screen says once it has given up. */
    private fun refused(ms: Long, name: String = "refused") {
        val start = SystemClock.uptimeMillis()
        until("the screen to give up", ms) { reveal("Try again") }
        val took = SystemClock.uptimeMillis() - start
        Thread.sleep(1_500)
        reveal("Take over")
        note("RESULT reason=${count(REASON)} offline=${count(OFFLINE)} server=${count(SERVER)} after=${took}ms")
        if (case.startsWith("card")) layout()
        note("on screen: ${texts().take(40)}")
        shoot(name)
    }
    /** The computer is back: Try again must bring the picture, and the words about the failure must go. */
    private fun recovered(step: String, name: String) {
        computer(step)
        tap("Try again") { button("Try again") }
        live()
        note("CLEARED live=1 text=${ERRORS.count { shows(it) }}")
        shoot(name)
    }
    /** The words, Try again and Take over, one below the other, whole and on the screen. */
    private fun layout() {
        val screen = app.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val dp = app.resources.displayMetrics.density
        val said = nodes().firstOrNull { node -> ERRORS.any { error -> node.words().any { error in it } } }?.box()
        val again = button("Try again")?.box()
        val take = button("Take over")?.box()
        val inside = listOfNotNull(said, again, take).all { !it.isEmpty && screen.contains(it) }
        val whole = listOfNotNull(again, take).all { it.height() >= 36 * dp }
        val ordered = said != null && again != null && take != null && said.bottom <= again.top && again.bottom <= take.top
        note("LAYOUT ok=${if (inside && whole && ordered) 1 else 0} text=$said again=$again take=$take screen=$screen density=$dp")
    }
    private fun live() = until("the live picture", 60_000) {
        if (shows("Could not decode this desktop")) stuck("the picture could not be decoded")
        reveal("Take over") && word("Take over")?.usable() == true
    }
    /** True when the words are on screen; otherwise scrolls a little and says no. */
    private fun reveal(words: String): Boolean {
        val found = button(words)
        if (found != null && (!case.startsWith("card") || swipes >= 4 || found.box().height() >= 36 * app.resources.displayMetrics.density)) return true
        val now = SystemClock.uptimeMillis()
        if (case.startsWith("card") && swipes < 4 && now - swiped > 5_000) { swiped = now; swipes++; swipeUp() }
        return false
    }
    private var swiped = 0L
    private var swipes = 0
    /** Compose marks the button, not the words in it, as disabled. */
    private fun AccessibilityNodeInfo.usable(): Boolean = generateSequence(this) { it.parent }.take(3).all { it.isEnabled }
    private fun button(words: String) = word(words)?.let { found -> generateSequence(found) { it.parent }.take(3).firstOrNull { it.isClickable } ?: found }
    private fun word(words: String) = nodes().firstOrNull { words in it.words() }
    private fun tagged(tag: String) = nodes().firstOrNull { it.tag() == tag }
    private fun count(part: String) = if (texts().any { part in it }) 1 else 0
    private fun shows(part: String) = count(part) > 0
    private fun AccessibilityNodeInfo.box() = Rect().also { getBoundsInScreen(it) }
    private fun desktopButton(): AccessibilityNodeInfo? {
        val all = nodes()
        val label = all.firstOrNull { config.getString("computer") in it.words() }?.box() ?: return null
        return all.filter { "Desktop" in it.words() && it.box().centerY() >= label.top }.minByOrNull { it.box().top }
    }
    /** With `hold` the finger rests before it lifts, so the list stops there instead of flying past a row. */
    private fun swipeUp(hold: Long = 0) {
        val size = app.resources.displayMetrics
        val x = size.widthPixels / 2f
        val start = SystemClock.uptimeMillis()
        for (step in 0..12) {
            if (step == 12) Thread.sleep(hold)
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 12 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, size.heightPixels * (0.8f - 0.03f * step), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            ui.injectInputEvent(event, true)
            event.recycle()
            Thread.sleep(25)
        }
        Thread.sleep(400)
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
        shoot("stuck")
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
    private fun tap(what: String, ms: Long = 20_000, find: () -> AccessibilityNodeInfo?) {
        poll(ms, find) ?: stuck("cannot find $what")
        Thread.sleep(400)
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
    private fun shoot(name: String) {
        Thread.sleep(700)
        val bitmap = ui.takeScreenshot() ?: return
        val dir = File(app.getExternalFilesDir(null), "i8815").apply { mkdirs() }
        File(dir, "$phase-$case-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
    private companion object {
        const val TAG_KEY = "androidx.compose.ui.semantics.testTag"
        const val REASON = "Screen Recording is not allowed for Nuphos yet."
        const val OFFLINE = "It may be offline"
        const val SERVER = "The computer running this agent is offline"
        val ERRORS = listOf(REASON, OFFLINE, SERVER)
    }
}
