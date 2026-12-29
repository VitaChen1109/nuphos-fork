package ai.nuphos.android

// #8814, end to end. The real app on the real backend of i8814-stack.ts, signed in, opened by the app's own
// conversation link; opens the group chat's member list by touch and reads each Bot row's dot colour off the screen.
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.graphics.toArgb
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.nuphos.android.data.NuphosApi
import ai.nuphos.android.session.AuthSession
import ai.nuphos.android.session.ConversationLink
import ai.nuphos.android.ui.theme.AttentionDark
import ai.nuphos.android.ui.theme.AttentionLight
import ai.nuphos.android.ui.theme.DangerDark
import ai.nuphos.android.ui.theme.DangerLight
import ai.nuphos.android.ui.theme.SuccessDark
import ai.nuphos.android.ui.theme.SuccessLight
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class I8814LiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val phase = InstrumentationRegistry.getArguments().getString("i8814Phase") ?: "head-light"
    private val app get() = inst.targetContext.applicationContext as NuphosApplication
    private val ui get() = inst.uiAutomation
    private val words = mapOf("Atlas" to "Online", "Scribe" to "Offline", "Quill" to "Needs sign-in", "Newton" to "Out of usage")
    private fun note(text: String) { Log.i("I8814", text) }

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
        val link = ConversationLink(team, config.getString("groupChat")).url
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            .setAction(Intent.ACTION_VIEW).setData(Uri.parse(link)))
        tap("the chat title") { nodes().firstOrNull { it.tag() == "chat-title" } }
        until("the four Bots' words", 45_000) { val seen = texts(); words.values.all { word -> seen.any { word in it } } && rows().size == 4 }
        Thread.sleep(2_000)
        val screen = shoot("members") ?: stuck("no screenshot")
        val found = mutableSetOf<String>()
        for (row in rows()) {
            val at = Rect().also(row::getBoundsInScreen)
            val inside = nodes().filter { node -> at.contains(Rect().also(node::getBoundsInScreen)) }.flatMap { it.words() }.filter { it.isNotBlank() }.distinct()
            val bot = words.keys.firstOrNull { name -> inside.any { it.startsWith(name) } } ?: continue
            // The dot is the only strongly coloured thing in the right half of a row.
            var best = 0; var chroma = -1
            for (y in at.top.coerceAtLeast(0) until at.bottom.coerceAtMost(screen.height)) for (x in at.centerX() until at.right.coerceAtMost(screen.width)) {
                val pixel = screen.getPixel(x, y)
                val c = maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) - minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel))
                if (c > chroma) { chroma = c; best = pixel }
            }
            note("DOT ${bot.lowercase()} ${kind(best)} ${"#%06X".format(best and 0xFFFFFF)} ${inside.joinToString(" | ")}")
            found += bot
        }
        check(found == words.keys) { "Rows read: $found" }
    }

    /** Which status colour of the app this is, in the theme of this phase. More than 2 of 255 away from each of them is "other". */
    private fun kind(pixel: Int): String {
        val (green, red, orange) =
            if (phase.endsWith("dark")) listOf(SuccessDark, DangerDark, AttentionDark) else listOf(SuccessLight, DangerLight, AttentionLight)
        fun near(token: Int) = listOf(16, 8, 0).all { abs((pixel shr it and 0xFF) - (token shr it and 0xFF)) <= 2 }
        return when {
            near(green.toArgb()) -> "green"
            near(red.toArgb()) -> "red"
            near(orange.toArgb()) -> "orange"
            else -> "other"
        }
    }
    private fun rows() = nodes().filter { it.tag() == "member-row" }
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
    private fun shoot(name: String): Bitmap? {
        Thread.sleep(700)
        val bitmap = ui.takeScreenshot()?.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        val dir = File(app.getExternalFilesDir(null), "i8814").apply { mkdirs() }
        File(dir, "$phase-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bitmap
    }
    private companion object { const val TAG_KEY = "androidx.compose.ui.semantics.testTag" }
}
