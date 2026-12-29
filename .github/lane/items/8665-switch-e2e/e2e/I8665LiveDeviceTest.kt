package ai.nuphos.android

// The chat list already shows a new message; what does the chat show when it opens? The real app on the real backend of i8665-stack.ts.
// Reads what is on screen from the app's own semantics. It records and passes on both sides; `expect` in item.json judges the JUDGE and
// RESULT lines.
import ai.nuphos.android.data.NuphosApi
import ai.nuphos.android.session.AuthSession
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

@RunWith(AndroidJUnit4::class)
class I8665LiveDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val phase = args.getString("i8665Phase") ?: "x"
    private val app get() = inst.targetContext.applicationContext as NuphosApplication
    private val ui get() = inst.uiAutomation
    private lateinit var config: JSONObject

    private fun note(text: String) { Log.i("I8665", "[$phase] $text") }

    /** A node as laid out: `full` is where it would be, `seen` what its containers do not clip, both on the screen. */
    private class Item(val tag: String?, val words: List<String>, val full: Rect, val seen: Rect, val scrolls: Boolean,
        val scrollAt: Float, val scrollMax: Float, val node: SemanticsNode)

    @Suppress("UNCHECKED_CAST", "PrivateApi")
    private fun roots(): List<View> {
        val type = Class.forName("android.view.WindowManagerGlobal")
        val global = type.getMethod("getInstance").invoke(null)
        return (type.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<View>).toList()
    }
    private fun composeRoots(view: View): List<ViewRootForTest> =
        (if (view is ViewRootForTest) listOf(view) else emptyList()) +
            (if (view is ViewGroup) (0 until view.childCount).flatMap { composeRoots(view.getChildAt(it)) } else emptyList())
    private fun walk(node: SemanticsNode, visit: (SemanticsNode) -> Unit) { visit(node); node.children.forEach { walk(it, visit) } }
    private fun SemanticsNode.tag() = config.getOrNull(SemanticsProperties.TestTag)
    private fun SemanticsNode.words() = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun <T> main(read: () -> T): T {
        var result: Result<T>? = null
        inst.runOnMainSync { result = runCatching(read) }
        return result!!.getOrThrow()
    }
    private fun items(): List<Item> = main {
        val found = mutableListOf<Item>()
        for (view in roots().filter { it.isShown }.flatMap(::composeRoots)) {
            val at = IntArray(2).also(view.view::getLocationOnScreen)
            walk(view.semanticsOwner.unmergedRootSemanticsNode) { node ->
                val p = node.positionInRoot; val b = node.boundsInRoot
                val axis = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
                found += Item(node.tag(), node.words(),
                    Rect(at[0] + p.x.toInt(), at[1] + p.y.toInt(), at[0] + p.x.toInt() + node.size.width, at[1] + p.y.toInt() + node.size.height),
                    Rect(at[0] + b.left.toInt(), at[1] + b.top.toInt(), at[0] + b.right.toInt(), at[1] + b.bottom.toInt()),
                    axis != null, axis?.value?.invoke() ?: 0f, axis?.maxValue?.invoke() ?: 0f, node)
            }
        }
        found
    }
    private fun <T : Any> poll(ms: Long, find: () -> T?): T? {
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            find()?.let { return it }
            if (SystemClock.uptimeMillis() > end) return null
            Thread.sleep(30)
        }
    }
    private fun stuck(what: String): Nothing {
        shoot("stuck")
        val all = items()
        note("stuck: $what; texts: ${all.flatMap { it.words }.distinct().take(40)}; tags: ${all.mapNotNull { it.tag }.distinct().take(60)}")
        throw AssertionError("Stuck: $what")
    }
    private fun until(what: String, ms: Long = 20_000, ready: (List<Item>) -> Boolean) {
        if (poll(ms) { if (ready(items())) true else null } == null) stuck("waiting for $what")
    }
    private fun touch(points: List<Pair<Float, Float>>, stepMs: Long) {
        val start = SystemClock.uptimeMillis()
        points.forEachIndexed { index, (x, y) ->
            val action = when (index) { 0 -> MotionEvent.ACTION_DOWN; points.size - 1 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            if (!ui.injectInputEvent(event, true)) note("the system refused a touch")
            event.recycle()
            if (index < points.size - 1) Thread.sleep(stepMs)
        }
    }
    private fun tap(at: Rect) = touch(List(2) { at.exactCenterX() to at.exactCenterY() }, 40)
    private fun back() { ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }

    private fun shoot(name: String) {
        val bitmap = ui.takeScreenshot() ?: return note("no picture for $name")
        val dir = File(app.getExternalFilesDir(null), "i8665a").apply { mkdirs() }
        File(dir, "$phase-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
    /** One picture of the opened chat, and what the app's semantics said right before and right after it was taken. */
    private class Shot(val target: Long, val from: Long, val to: Long, val before: Frame?, val after: Frame?, val bitmap: Bitmap?)

    /** Pictures are kept in memory and written later: writing one takes long enough to miss the next moment. */
    private fun shotsAfterOpening(watch: Watch, opened: Long): List<Shot> = listOf(400L, 800L, 1_500L).map { target ->
        val left = opened + target - SystemClock.uptimeMillis()
        if (left > 0) Thread.sleep(left)
        val before = watch.last(); val from = SystemClock.uptimeMillis()
        val bitmap = ui.takeScreenshot()
        Shot(target, from, SystemClock.uptimeMillis(), before, watch.last(), bitmap)
    }
    /** How much of the message area is not plain background, per mille. An empty screen gives 0. */
    private fun ink(picture: Bitmap): Int {
        val back = picture.getPixel(4, picture.height / 2); var drawn = 0; var all = 0
        for (y in picture.height * 12 / 100 until picture.height * 85 / 100 step 6) for (x in 4 until picture.width - 4 step 6) {
            val at = picture.getPixel(x, y)
            val gap = Math.abs(Color.red(at) - Color.red(back)) + Math.abs(Color.green(at) - Color.green(back)) + Math.abs(Color.blue(at) - Color.blue(back))
            if (gap > 24) drawn++
            all++
        }
        return drawn * 1000 / all
    }
    private fun keep(name: String, shot: Shot, opened: Long, tapped: Long) {
        val raw = shot.bitmap ?: return note("shot $name target=${shot.target} NO PICTURE")
        val picture = if (raw.config == Bitmap.Config.HARDWARE) raw.copy(Bitmap.Config.ARGB_8888, false) else raw
        val file = "$phase-$name-2-opened-${shot.target}ms.png"
        val dir = File(app.getExternalFilesDir(null), "i8665a").apply { mkdirs() }
        File(dir, file).outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val drawn = ink(picture)
        note("shot $name target=${shot.target} afterOpen=${shot.from - opened}-${shot.to - opened}ms afterTap=${shot.from - tapped}ms ink=$drawn " +
            "newBefore=${shot.before?.new} newAfter=${shot.after?.new} oldBefore=${shot.before?.old} oldAfter=${shot.after?.old} file=$file")
        // New only when it was there before the picture was taken; not new only when it still was not there after.
        val shows = when { shot.before?.new == true -> "new"; shot.after?.new == false -> "not-new"; else -> "unclear" }
        note("JUDGE picture $name at=${shot.target}ms drawn=${if (drawn >= 5) "yes" else "no"} shows=$shows")
    }
    private fun control(path: String): String {
        val http = URL("${NuphosApi.BASE_URL.trimEnd('/')}/__ctl/$path").openConnection() as HttpURLConnection
        http.connectTimeout = 10_000; http.readTimeout = 20_000
        check(http.responseCode == 200) { "control $path answered ${http.responseCode}" }
        return http.inputStream.bufferedReader().use { it.readText() }.also { http.disconnect() }
    }
    private fun post(text: String): String = control("post?text=${URLEncoder.encode(text, "UTF-8")}")

    @Before fun signIn() {
        check(BuildConfig.DEBUG && NuphosApi.BASE_URL.startsWith("http://127.0.0.1:")) { "Not a local build" }
        config = JSONObject(File(app.filesDir, "ready.json").readText())
        app.getSharedPreferences("nuphos.prefs", Context.MODE_PRIVATE).edit().putString("nuphos.workspace.lastTeamId", config.getString("teamId")).commit()
        app.tokenStore.write(config.getString("token"))
        inst.runOnMainSync { app.authSession.restore() }
        if (poll(30_000) { if (app.authSession.state is AuthSession.State.SignedIn) true else null } == null) stuck("signing in")
        launch()
    }
    private fun launch() {
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK).setAction(Intent.ACTION_MAIN))
        Thread.sleep(1_500)
        until("the home screen", 40_000) { all -> all.any { it.tag == "home-tab-chats" } }
    }

    // The list already shows a new message; what does the chat show when it opens?

    /** `empty` counts the message bubbles that have no words yet, and `lastEmpty` says whether the lowest bubble is one of them. */
    private class Frame(val at: Long, val old: Boolean, val new: Boolean, val bubbles: Int, val empty: Int, val lastEmpty: Boolean)

    private fun hasWords(bubble: SemanticsNode): Boolean {
        var some = false
        walk(bubble) { node -> if (node.words().any { it.isNotBlank() }) some = true }
        return some
    }

    /** On every frame, what the transcript holds: read as the frame starts, so it is what the last one drew. */
    private inner class Watch(val old: String, val new: String) : Choreographer.FrameCallback {
        private val seen = mutableListOf<Frame>()
        fun frames() = synchronized(seen) { seen.toList() }
        fun last(): Frame? = synchronized(seen) { seen.lastOrNull() }
        @Volatile var on = true
        override fun doFrame(frameTimeNanos: Long) {
            if (!on) return
            val words = mutableListOf<String>(); val bubbles = mutableListOf<Pair<Float, Boolean>>(); var open = false
            for (view in roots().flatMap(::composeRoots)) walk(view.semanticsOwner.unmergedRootSemanticsNode) { node ->
                if (node.tag() == "channel-transcript" && node.size.height > 0) {
                    open = true
                    walk(node) { part ->
                        words += part.words()
                        if (part.tag() == "channel-bubble") bubbles += Pair(part.positionInRoot.y + part.size.height, hasWords(part))
                    }
                }
            }
            if (open) synchronized(seen) {
                seen += Frame(SystemClock.uptimeMillis(), words.any { old in it }, words.any { new in it },
                    bubbles.size, bubbles.count { !it.second }, bubbles.maxByOrNull { it.first }?.second == false)
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private val room get() = config.getString("room")
    private val row get() = "chat-row:$room"
    private fun previewHas(all: List<Item>, text: String): Boolean {
        val at = all.firstOrNull { it.tag == "chat-preview:$room" }?.node ?: return false
        return main { var hit = false; walk(at) { node -> if (node.words().any { text in it }) hit = true }; hit }
    }
    /** The chat's row, scrolled to when other chats push it below the fold. A row whose middle is in view is returned at once, without a touch. */
    private fun rowInView(): Rect {
        val size = app.resources.displayMetrics
        repeat(6) {
            val found = items().firstOrNull { it.tag == row }
            if (found != null && found.seen.contains(found.full.centerX(), found.full.centerY()) && found.full.exactCenterY() < size.heightPixels * 0.85f) return found.full
            swipeUp()
        }
        stuck("bringing the chat's row into view")
    }
    private fun swipeUp() {
        val size = app.resources.displayMetrics
        touch(List(13) { step -> size.widthPixels / 2f to size.heightPixels * (0.75f - 0.03f * step) }, 25)
        Thread.sleep(400)
    }
    /** Waits for the preview. A row below the fold is not laid out, so after 5 s without the row the list is scrolled, 4 times at most. */
    private fun untilPreview(what: String, text: String) {
        var swipes = 0; var since = SystemClock.uptimeMillis()
        until(what, 40_000) { all ->
            if (all.any { it.tag == row }) since = SystemClock.uptimeMillis()
            else if (swipes < 4 && SystemClock.uptimeMillis() - since > 5_000) { swipes++; swipeUp(); since = SystemClock.uptimeMillis() }
            previewHas(all, text)
        }
    }
    /**
     * Taps a control once its middle is on the screen and it has stopped moving, as on a sheet that rises. Never scrolls: every
     * control pressed here is on the first screen, and a swipe while the sheet rises would scroll it out of view.
     */
    private fun press(tag: String, what: String) {
        var last: Rect? = null; var since = 0L
        val at = poll(20_000) {
            val now = items().firstOrNull { it.tag == tag }?.takeIf { it.seen.contains(it.full.centerX(), it.full.centerY()) }?.full
            if (now != last) { last = now; since = SystemClock.uptimeMillis() }
            now?.takeIf { SystemClock.uptimeMillis() - since >= 300 }
        }
        if (at == null) {
            note("$what is at ${items().filter { it.tag == tag }.map { "full=${it.full.toShortString()} seen=${it.seen.toShortString()}" }}")
            stuck("waiting for $what to be in view and still")
        }
        tap(at)
    }
    /** Account, Switch team, the other workspace: as a person does it. */
    private fun switchTo(team: String) {
        press("home-account", "the Account button")
        press("account-team-switch", "Switch team")
        press("team-option-$team", "the workspace")
        until("Home after the switch") { all -> all.none { it.tag == "account-sheet" || it.tag == "team-switcher" } && all.any { it.tag == "home-tab-chats" } }
        press("home-tab-chats", "the Chats tab")
    }
    private fun leave() {
        back()
        until("the list again") { all -> all.none { it.tag == "channel-transcript" } && all.any { it.tag == row } }
    }
    private fun median(of: List<Long>) = of.sorted().let { if (it.isEmpty()) -1 else it[it.size / 2] }
    /** The newest message, for the next process: it opens on the chat this one kept on the device. */
    private val lastFile get() = File(app.filesDir, "i8665a-last.txt")
    // The number tells two messages apart; the colon ends it.
    private fun words(number: Int) = "Update $number: the launch checklist changed"

    private var saw = 0; private var sawLater = 0
    private val opened = mutableListOf<Long>(); private val previewed = mutableListOf<Long>()

    /** Priya posts, the list previews it, the row is tapped. Records what the chat shows until the message is there. */
    private fun trial(name: String, last: String, fresh: String, wait: Long, pictures: Boolean, arrive: () -> Unit = { post(fresh) }) {
        arrive()
        val sent = SystemClock.uptimeMillis()
        untilPreview("the preview of $fresh", fresh)
        val shownAfter = SystemClock.uptimeMillis() - sent
        if (wait > 0) Thread.sleep(wait)
        if (pictures) shoot("$name-1-list")
        val watch = Watch(last, fresh)
        main { Choreographer.getInstance().postFrameCallback(watch) }
        val at = rowInView()
        var tapped = SystemClock.uptimeMillis()
        tap(at)
        if (poll(6_000) { if (watch.frames().isNotEmpty()) true else null } == null) {
            note("$name: the tap opened nothing; tapping once more")
            val again = rowInView()
            tapped = SystemClock.uptimeMillis(); tap(again)
            if (poll(10_000) { if (watch.frames().isNotEmpty()) true else null } == null) stuck("the chat did not open in $name")
        }
        // The chat after it opened: on the parent, over a slow connection, the old messages are still there for about 3 s.
        val shots = if (pictures) shotsAfterOpening(watch, watch.frames().first().at) else emptyList()
        val done = poll(25_000) { if (watch.frames().any { it.new }) true else null }
        watch.on = false
        val frames = watch.frames(); val before = frames.takeWhile { !it.new }
        val old = before.any { it.old }; val shown = frames.firstOrNull { it.new }
        note("$name wait=${wait}ms oldFirst=$old tapToOpen=${frames.first().at - tapped}ms tapToNew=${shown?.let { it.at - tapped }}ms " +
            "openToNew=${shown?.let { it.at - frames.first().at }}ms postToPreview=${shownAfter}ms framesWithOnlyOld=${before.count { it.old }}")
        // Only a record, no rule reads it: a message whose bubble is there without its words yet, or a message that is not there at all?
        for (frame in before.filter { it.old }.takeLast(3) + listOfNotNull(shown)) note("$name frame afterOpen=${frame.at - frames.first().at}ms " +
            "new=${frame.new} bubbles=${frame.bubbles} withoutWords=${frame.empty} lowestWithoutWords=${frame.lastEmpty}")
        shots.forEach { keep(name, it, frames.first().at, tapped) }
        if (done == null) stuck("the new message never showed in $name")
        if (old) if (wait > 0) sawLater++ else saw++
        opened += shown!!.at - tapped; previewed += shownAfter
        if (pictures) { Thread.sleep(300); shoot("$name-3-after") }
        lastFile.writeText(fresh)
        Thread.sleep(1_500)
    }

    /** A chat opened before in this process, then left. */
    @Test fun keptInMemory() {
        val net = args.getString("i8665Net") ?: "normal"; val from = args.getString("i8665From")!!.toInt()
        val trials = args.getString("i8665Trials")!!.toInt(); val later = (args.getString("i8665Later") ?: "0").toInt()
        val pictures = (args.getString("i8665Pictures") ?: "0").toInt()
        control("set?latency=0")
        tap(items().first { it.tag == "home-tab-chats" }.full)
        var last = words(from)
        post(last)
        untilPreview("the first preview", last)
        tap(rowInView())
        until("the first message", 30_000) { all -> all.any { it.tag == "channel-transcript" } && all.any { item -> item.words.any { last in it } } }
        Thread.sleep(2_000); leave()
        control("set?latency=${if (net == "slow") 1500 else 0}"); Thread.sleep(4_000)
        for (n in 1..trials + later) {
            val fresh = words(from + n)
            trial("trial$n", last, fresh, if (n > trials) 2_000 else 0, n <= pictures)
            leave(); last = fresh
        }
        note("RESULT memory net=$net immediately=$saw/$trials after2s=$sawLater/$later medianTapToNew=${median(opened)}ms medianPostToPreview=${median(previewed)}ms")
        val band = when { saw == 0 && sawLater == 0 -> "never"; saw >= 8 -> "at-least-8"; else -> "sometimes" }
        note("JUDGE net=$net trials=$trials later=$later oldFirstAtOnce=$band")
        control("set?latency=0")
    }

    /** A chat only the device's cache keeps: the last process opened it, this one has not. */
    @Test fun keptOnDisk() {
        val last = lastFile.readText(); val fresh = words(args.getString("i8665From")!!.toInt())
        tap(items().first { it.tag == "home-tab-chats" }.full)
        untilPreview("the preview from last time", last)
        Thread.sleep(4_000)
        trial("disk", last, fresh, 0, false)
        leave()
        note("RESULT disk oldFirst=$saw/1 tapToNew=${opened.first()}ms postToPreview=${previewed.first()}ms")
    }

    private fun often(old: Int, of: Int) = when { old == 0 -> "never"; old * 5 >= of * 4 -> "mostly"; else -> "sometimes" }

    /**
     * The chat is opened and left in one workspace, Priya posts while the person is in the other, and they come back. The first trials
     * give the read that follows the preview time to end; the last ones tap at once, and are only recorded.
     */
    @Test fun afterAnotherWorkspace() {
        val net = args.getString("i8665Net") ?: "normal"; val from = args.getString("i8665From")!!.toInt()
        val trials = args.getString("i8665Trials")!!.toInt(); val atOnce = (args.getString("i8665AtOnce") ?: "0").toInt()
        val pictures = (args.getString("i8665Pictures") ?: "0").toInt(); val wait = args.getString("i8665Wait")!!.toLong()
        control("set?latency=0&refuse=0")
        tap(items().first { it.tag == "home-tab-chats" }.full)
        var last = words(from)
        post(last)
        untilPreview("the first preview", last)
        tap(rowInView())
        until("the first message", 30_000) { all -> all.any { it.tag == "channel-transcript" } && all.any { item -> item.words.any { last in it } } }
        Thread.sleep(2_000); leave()
        control("set?latency=${if (net == "slow") 1500 else 0}"); Thread.sleep(4_000)
        for (n in 1..trials + atOnce) {
            val fresh = words(from + n)
            trial("trial$n", last, fresh, if (n > trials) 0 else wait, n <= pictures) {
                switchTo(config.getString("otherTeam"))
                until("the other workspace's list") { all -> all.none { it.tag == row } }
                post(fresh); Thread.sleep(1_000)
                switchTo(config.getString("teamId"))
            }
            leave(); last = fresh
        }
        // `trial` counts those that waited in sawLater, and those that did not in saw.
        note("JUDGE switched net=$net trials=$trials oldFirst=${often(sawLater, trials)}")
        note("RECORD switched net=$net waited=${wait}ms oldFirst=$sawLater/$trials atOnce oldFirst=$saw/$atOnce")
        control("set?latency=0")
    }

    /** A chat only the device's cache keeps, whose first read after the message is refused. Reads work again before the tap. */
    @Test fun afterARefusedRead() {
        val last = lastFile.readText(); val fresh = words(args.getString("i8665From")!!.toInt()); var refused = 0
        control("set?latency=0&refuse=0")
        tap(items().first { it.tag == "home-tab-chats" }.full)
        untilPreview("the preview from last time", last)
        Thread.sleep(4_000)
        // The new preview is awaited while reads are refused, then again by the trial, which finds it at once.
        trial("retry", last, fresh, 8_000, false) {
            control("set?refuse=1")
            post(fresh)
            untilPreview("the preview after a refused read", fresh)
            refused = control("set?refuse=0").trim().toInt()
        }
        leave()
        note("RECORD retry refusedReads=$refused oldFirst=$sawLater/1")
        note("JUDGE retry refused=${if (refused > 0) "yes" else "no"} oldFirst=${if (sawLater > 0) "yes" else "no"}")
    }
}
