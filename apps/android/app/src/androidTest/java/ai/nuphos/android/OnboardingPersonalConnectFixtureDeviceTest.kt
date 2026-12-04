package ai.nuphos.android

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.nuphos.android.data.ConnectorApi
import ai.nuphos.android.data.Http
import ai.nuphos.android.data.OnboardingBotChat
import ai.nuphos.android.model.Team
import ai.nuphos.android.session.AgentStore
import ai.nuphos.android.session.AiAccess
import ai.nuphos.android.session.ConnectorsStore
import ai.nuphos.android.session.PersonalCredentialIntents
import ai.nuphos.android.ui.chats.OnboardingConnectorActions
import ai.nuphos.android.ui.theme.NuphosTheme
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The first Bot's Connect Gmail (#5851) end to end on a device, with the backend stubbed: the
 * member's own sign-in starts, opens the browser, comes back through the manifest's
 * `nuphos://personal-credential` and MainActivity, is claimed, and the Bot's session is given the
 * new Personal Credential, so the button turns into Try. Google itself is not reached.
 */
@RunWith(AndroidJUnit4::class)
class OnboardingPersonalConnectFixtureDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val token = "synthetic-personal-connect"
    private val team = Team("cccccccccccccccccccccccc", "Fixture Team")
    private val botId = "fixture-bot"
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var store: AgentStore
    private lateinit var original: OkHttpClient
    private var savedAccess: Any? = null
    private var savedOnRevoked: () -> Unit = {}
    @Volatile private var claimed = false
    @Suppress("UNCHECKED_CAST") private fun access() = AiAccess::class.java.getDeclaredField("state")
        .also { it.isAccessible = true }.get(AiAccess) as MutableState<Any?>

    private fun body(request: Request) = request.body?.let { Buffer().also(it::writeTo).readUtf8() }.orEmpty()

    @Before fun before() {
        val field = Http::class.java.getDeclaredField("client").also { it.isAccessible = true }
        original = field.get(null) as OkHttpClient
        field.set(null, OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += "${request.method} $path ${body(request)}"
            val text = when {
                path == "/agent/credential-options" -> if (claimed)
                    """{"options":{"personalCredentials":[{"provider":"gmail","login":"alex@example.com"}]}}"""
                    else """{"options":{}}"""
                path == "/personal-credentials/gmail/start" ->
                    """{"authorizeUrl":"https://accounts.example.com/o/oauth2/auth?fixture=1","state":"fixture-state"}"""
                path == "/personal-credentials/gmail/complete" -> { claimed = true; """{"provider":"gmail"}""" }
                path == "/agent/conversations/$botId" && request.method == "GET" -> """{"messages":[]}"""
                path == "/agent/conversations/$botId/credentials" -> """{}"""
                else -> """{"conversations":[],"hasMore":false}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(text.toResponseBody(Http.jsonMedia)).build()
        }.build())
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            savedAccess = access().value
            savedOnRevoked = AiAccess.onRevoked
            AiAccess.onRevoked = {}
            AiAccess.activate(token); AiAccess.grant(token)
            store = AgentStore(token, compose.activity)
            store.acceptMemberships(listOf(team), team.id)
        }
    }

    @After fun after() {
        PersonalCredentialIntents.callback.value = null
        if (::store.isInitialized) InstrumentationRegistry.getInstrumentation().runOnMainSync {
            store.disposeForConsent()
            access().value = savedAccess
            AiAccess.onRevoked = savedOnRevoked
        }
        Http::class.java.getDeclaredField("client").also { it.isAccessible = true }.set(null, original)
    }

    private fun render(dark: Boolean = false) {
        val target = OnboardingBotChat(team.id, botId, "Alex's assistant", botId, listOf("gmail", "google-calendar", "linear"))
        val connectors = ConnectorsStore(ConnectorApi(token))
        compose.runOnIdle {
            compose.activity.setContent {
                NuphosTheme(darkTheme = dark) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column {
                            Text(
                                "Hi Alex! Gmail, Google Drive and Google Calendar sign in with your own Google account. Tap Connect below.",
                                Modifier.padding(16.dp),
                            )
                            OnboardingConnectorActions(target, store, connectors, token) {}
                        }
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("onboarding.connect.gmail")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awayInTheBrowser() {
        compose.waitUntil(15_000) { requests.any { it.startsWith("POST /personal-credentials/gmail/start") } }
        compose.waitUntil(15_000) { !compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) }
    }

    /** Back to the app, as the browser's redirect or a plain return to the app would bring it. */
    private fun returnToApp(data: String?) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = if (data != null) Intent(Intent.ACTION_VIEW, Uri.parse(data)).setPackage(app.packageName)
            else Intent(app, MainActivity::class.java)
        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun connectGmail(dark: Boolean) {
        render(dark)
        compose.onNodeWithTag("onboarding.connect.gmail").performClick()
        awayInTheBrowser()
        returnToApp("nuphos://personal-credential?provider=gmail&state=fixture-state&code=fixture-code")
        val tryGmail = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.onboarding_connector_try, "Gmail")
        compose.waitUntil(20_000) { compose.onAllNodes(hasText(tryGmail)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(requests.any { it.startsWith("POST /personal-credentials/gmail/complete") &&
            it.contains("\"state\":\"fixture-state\"") && it.contains("\"code\":\"fixture-code\"") })
        val patch = requests.single { it.startsWith("PATCH /agent/conversations/$botId/credentials") }
        assertTrue(patch, patch.contains("\"personalCredentialIds\":[\"gmail\"]"))
        // Its team: the member's own sign-in needs no admin and no team connector route.
        assertFalse(requests.any { it.contains("/connectors") })
        capture("onboarding-personal-connect-${if (dark) "dark" else "light"}.png")
    }

    @Test fun connectGmailSignsInAndGivesTheBotItsCredentialLight() = connectGmail(dark = false)

    @Test fun connectGmailSignsInAndGivesTheBotItsCredentialDark() = connectGmail(dark = true)

    @Test fun aBrowserClosedWithoutSigningInLeavesConnect() {
        render()
        compose.onNodeWithTag("onboarding.connect.gmail").performClick()
        awayInTheBrowser()
        returnToApp(null)
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasTestTag("onboarding.connect.gmail") and androidx.compose.ui.test.isEnabled() and
                hasText(InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.onboarding_connector_connect, "Gmail")))
                .fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(requests.any { it.contains("/complete") || it.startsWith("PATCH") })
        // Cancelled quietly, as iOS: no failure dialog.
        val failed = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.onboarding_connector_failed)
        assertEquals(0, compose.onAllNodes(hasText(failed)).fetchSemanticsNodes().size)
    }

    @Test fun aMismatchedReturnSaysSoAndLeavesConnect() {
        render()
        compose.onNodeWithTag("onboarding.connect.gmail").performClick()
        awayInTheBrowser()
        returnToApp("nuphos://personal-credential?provider=gmail&state=someone-else&code=fixture-code")
        val failed = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.onboarding_connector_failed)
        compose.waitUntil(15_000) { compose.onAllNodes(hasText(failed)).fetchSemanticsNodes().isNotEmpty() }
        val mismatch = InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.storetext_personal_credential_mismatch)
        assertEquals(1, compose.onAllNodes(hasText(mismatch)).fetchSemanticsNodes().size)
        assertFalse(requests.any { it.contains("/complete") || it.startsWith("PATCH") })
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File(compose.activity.getExternalFilesDir(null), name).outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
