package ai.nuphos.android

// #8835, end to end. The real app on the real backend of i8835-stack.ts, signed in, opened by the app's own conversation link:
// taps the design link a teammate posted in a group chat, hands the same page over as the website does, then leaves and comes back.
// It only notes what happens. Each side's `expect` says what that has to be.
//
// The app treats pages of nuphos.ai as its own only while it is on Nuphos Cloud, and here it is on a backend of this runner. With
// i8835Cloud=true this test names Nuphos Cloud as the current server around each step, the same on both sides. The app's code is
// not changed. Requests of a signed-in person go to the server their sign-in came from, so they stay on this runner.
import android.accessibilityservice.AccessibilityService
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
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.nuphos.android.data.BackendOrigin
import ai.nuphos.android.data.NuphosApi
import ai.nuphos.android.session.AuthSession
import ai.nuphos.android.session.ConversationLink
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeoutException

@RunWith(AndroidJUnit4::class)
class I8835LiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val phase = args.getString("i8835Phase") ?: "head-light"
    private val cloud = args.getString("i8835Cloud") == "true"
    private val app get() = inst.targetContext.applicationContext as NuphosApplication
    private val ui get() = inst.uiAutomation
    private fun note(text: String) { Log.i("I8835", text) }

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
        val link = ConversationLink(team, config.getString("room")).url
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .setAction(Intent.ACTION_VIEW).setData(Uri.parse(link)))
        find("the design link")
        Thread.sleep(2_000)
        shoot("chat")

        val said = messageAfter("tap") { touchLink() }
        note("TAP says ${said ?: "nothing"}")
        val left = poll(if (said != null) 3_000 else 15_000) { if (away()) true else null } == true
        note(if (left) "TAP leaves the app for ${front()}" else "TAP stays in the app")
        if (said == null) { Thread.sleep(4_000); shoot("tap") }
        if (left) comeBack()
        find("the chat again")

        // What the website's "Open in Nuphos" sends. No component is named, so the manifest routes it as it does from a browser.
        val page = config.getString("design")
        val handoff = Uri.Builder().scheme("nuphos").authority("open")
            .appendQueryParameter("url", page).appendQueryParameter("path", checkNotNull(Uri.parse(page).path)).build()
        val handed = messageAfter("handoff") {
            app.startActivity(Intent(Intent.ACTION_VIEW, handoff).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        note("HANDOFF says ${handed ?: "nothing"}")
        if (handed == null) shoot("handoff")
        find("the chat after the hand-off")
        Thread.sleep(3_000)
        ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        until("the home screen") { away() }
        note("RETURN says ${messageAfter("return") { comeBack() } ?: "nothing"}")
        find("the chat after coming back")
    }

    /** The app's short message within 6 s of [action], with a picture of it; null when there is none. */
    private fun messageAfter(step: String, action: () -> Unit): String? = onCloud {
        var text: String? = null
        try {
            ui.executeAndWaitForEvent(action, { event ->
                if (event.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED || event.packageName != app.packageName ||
                    event.className == "android.app.Notification") return@executeAndWaitForEvent false
                text = event.text.joinToString(" ")
                true
            }, 6_000)
            shoot(step)
        } catch (_: TimeoutException) {
            // No message: the caller notes that.
        }
        text
    }
    /** The server's address has to be HTTPS to be selected, which this runner's is not, so the field is set and put back. */
    private fun <T> onCloud(step: () -> T): T {
        if (!cloud) return step()
        val current = BackendOrigin::class.java.getDeclaredField("current").apply { isAccessible = true }
        val real = BackendOrigin.current
        current.set(null, BackendOrigin.DEFAULT)
        try {
            check(BackendOrigin.isCloud()) { "The app does not take the server for Nuphos Cloud" }
            return step()
        } finally {
            current.set(null, real)
        }
    }
    private fun front() = ui.rootInActiveWindow?.packageName?.toString()
    /** Another app is in front. Nothing readable, as while windows change, is not that. */
    private fun away() = front().let { it != null && it != app.packageName }
    /** As a tap on the app's icon. */
    private fun comeBack() = app.startActivity(checkNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName)))
    /** The post is only the link, so the smallest node with its words is where it is. */
    private fun link(): Rect? = nodes().filter { it.packageName == app.packageName && it.words().any { word -> LINK in word } }
        .map { node -> Rect().also(node::getBoundsInScreen) }.filter { !it.isEmpty }.minByOrNull { it.width() * it.height() }
    private fun find(what: String) { poll(45_000) { link() } ?: stuck("cannot find $what") }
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
    private fun touchLink() {
        val at = link() ?: stuck("lost the design link")
        val x = minOf(at.left + 24 * app.resources.displayMetrics.density, at.exactCenterX())
        val start = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, at.exactCenterY(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            if (!ui.injectInputEvent(event, true)) note("the system refused a touch")
            event.recycle()
            Thread.sleep(60)
        }
    }
    private fun shoot(name: String) {
        Thread.sleep(700)
        val bitmap = ui.takeScreenshot()?.copy(Bitmap.Config.ARGB_8888, false) ?: return
        val dir = File(app.getExternalFilesDir(null), "i8835").apply { mkdirs() }
        File(dir, "$phase-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private companion object {
        const val TAG_KEY = "androidx.compose.ui.semantics.testTag"
        const val LINK = "Launch poster"
    }
}
