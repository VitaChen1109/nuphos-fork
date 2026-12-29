package ai.nuphos.android

// #8609, end to end. The real app on the real backend of i8609-stack.ts, signed in, opened by the app's own
// conversation link; opens the task summary and the running command by touch, and reads what the row shows.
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

@RunWith(AndroidJUnit4::class)
class I8609LiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val phase = args.getString("i8609Phase") ?: "head-light"
    private val app get() = inst.targetContext.applicationContext as NuphosApplication
    private val ui get() = inst.uiAutomation
    private fun note(text: String) { Log.i("I8609", text) }

    @Test fun open() {
        check(BuildConfig.DEBUG && NuphosApi.BASE_URL.startsWith("http://127.0.0.1:")) { "Not a local build" }
        val config = JSONObject(File(app.filesDir, "ready.json").readText())
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        val team = config.getString("teamId")
        app.getSharedPreferences("nuphos.prefs", Context.MODE_PRIVATE).edit().putString("nuphos.workspace.lastTeamId", team).commit()
        app.tokenStore.write(config.getString("token"))
        inst.runOnMainSync { app.authSession.restore() }
        until("the app to sign in", 30_000) { app.authSession.state is AuthSession.State.SignedIn }
        val link = ConversationLink(team, checkNotNull(args.getString("i8609Chat"))).url
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .setAction(Intent.ACTION_VIEW).setData(Uri.parse(link)))
        val summary = app.getString(R.string.chat_summary_open)
        tap("the summary button") { nodes().firstOrNull { it.contentDescription?.toString() == summary } }
        until("the summary") { sheet().isNotEmpty() }
        tap("the running command") { sheet().firstOrNull { node -> node.words().any { COMMAND in it } } }
        Thread.sleep(4_000)
        val first = lines()
        note("ROW ${sheet().flatMap { it.words() }.filter { it.isNotBlank() }.map { it.take(160).replace('\n', '/') }}")
        shoot("open")
        Thread.sleep(9_000)
        val later = lines()
        shoot("later")
        note("STOP $phase")
        val gone = poll(40_000) { if (sheet().let { it.isNotEmpty() && it.none { node -> node.words().any { word -> COMMAND in word } } }) true else null } != null
        shoot("ended")
        note("LINES $first then $later")
        note(if (first > 0) "OUTPUT shown" else "OUTPUT none")
        note(if (later > first) "LATER grew" else "LATER did not grow")
        note(if (gone) "ENDED gone" else "ENDED still there")
    }

    /** The newest line the row shows: 0 when it shows none. */
    private fun lines() = sheet().flatMap { it.words() }.flatMap { LINE.findAll(it).map { match -> match.groupValues[1].toInt() } }.maxOrNull() ?: 0
    private fun <T : Any> poll(ms: Long, find: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            find()?.let { return it }
            if (SystemClock.uptimeMillis() > end) return null
            Thread.sleep(200)
        }
    }
    private fun until(what: String, ms: Long = 20_000, ready: () -> Boolean) {
        if (poll(ms) { if (ready()) true else null } == null) stuck("waiting for $what")
    }
    private fun stuck(what: String): Nothing {
        shoot("stuck")
        note("stuck: $what; on screen: ${nodes().flatMap { it.words() }.filter { it.isNotBlank() }.distinct().take(40)}; tags: ${nodes().mapNotNull { it.tag() }.distinct().take(60)}")
        throw AssertionError("Stuck: $what")
    }
    private fun under(root: AccessibilityNodeInfo?, found: MutableList<AccessibilityNodeInfo>) {
        if (root == null) return
        if (root.isVisibleToUser) found += root
        for (index in 0 until root.childCount) under(runCatching { root.getChild(index) }.getOrNull(), found)
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        ui.clearCache()
        ui.windows.forEach { window -> under(runCatching { window.root }.getOrNull(), found) }
        return found
    }
    private fun sheet(): List<AccessibilityNodeInfo> = mutableListOf<AccessibilityNodeInfo>().also { found -> under(nodes().firstOrNull { it.tag() == "task-summary" }, found) }
    private fun AccessibilityNodeInfo.words() = listOfNotNull(text?.toString(), contentDescription?.toString())
    private fun AccessibilityNodeInfo.tag(): String? =
        if (runCatching { refreshWithExtraData(TAG_KEY, Bundle()) }.getOrDefault(false)) extras.getCharSequence(TAG_KEY)?.toString() else null
    private fun tap(what: String, find: () -> AccessibilityNodeInfo?) {
        poll(45_000, find) ?: stuck("cannot find $what")
        Thread.sleep(1_500)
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
        val bitmap = ui.takeScreenshot()?.copy(Bitmap.Config.ARGB_8888, false) ?: return
        val dir = File(app.getExternalFilesDir(null), "i8609").apply { mkdirs() }
        File(dir, "$phase-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private companion object {
        const val TAG_KEY = "androidx.compose.ui.semantics.testTag"
        const val COMMAND = "test:checkout"
        val LINE = Regex("checkout case (\\d+)")
    }
}
