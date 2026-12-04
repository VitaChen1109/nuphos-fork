package ai.nuphos.android.connectors

import ai.nuphos.android.data.ConnectorHttpFailure
import ai.nuphos.android.data.ConnectorTransport
import ai.nuphos.android.data.JsonValue
import ai.nuphos.android.data.PersonalCredentialTransport
import ai.nuphos.android.session.ConnectorCallback
import ai.nuphos.android.session.ConnectorIntents
import ai.nuphos.android.session.ConnectorsStore
import ai.nuphos.android.session.PersonalCredentialCallback
import ai.nuphos.android.session.PersonalCredentialIntents
import ai.nuphos.android.session.PersonalSignIn
import ai.nuphos.android.ui.chats.awaitPersonalReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Signing in to the member's own Google account (#5851), as iOS `ConnectorsStore.connectPersonal`:
 * `start` with the team, the browser, a `nuphos://personal-credential` return checked for its
 * provider and state, then `complete` with the one-time code.
 */
class PersonalCredentialSignInTest {
    private val calls = mutableListOf<String>()
    private var startFails = false
    private var completeFails = false
    private val personal = PersonalCredentialTransport { method, path, body ->
        calls += "$method $path ${body?.let(::render)}"
        when {
            path.endsWith("/start") -> if (startFails) throw ConnectorHttpFailure(400)
                else JsonValue.parse("""{"authorizeUrl":"https://accounts.example/o/oauth2/auth?x=1","state":"s1"}""")!!
            path.endsWith("/complete") -> if (completeFails) throw ConnectorHttpFailure(400) else JsonValue.obj("provider" to JsonValue.Str("gmail"))
            else -> error("unexpected $path")
        }
    }
    private val store = ConnectorsStore(ConnectorTransport { _, _, _, _, _ -> error("not a team route") }, personal = personal)

    private fun render(value: JsonValue): String =
        (value as JsonValue.Obj).value.entries.sortedBy { it.key }.joinToString(",", "{", "}") { "${it.key}=${it.value.stringValue}" }

    private suspend fun signIn(returnUri: String?, open: (String) -> Unit = {}) =
        store.connectPersonal("gmail", "team1", open) { returnUri }

    @After fun clear() { PersonalCredentialIntents.callback.value = null }

    @Test fun aMatchingReturnIsClaimedWithItsCode() = runTest {
        var opened: String? = null
        val result = signIn("nuphos://personal-credential?provider=gmail&state=s1&code=c%2B1") { opened = it }
        assertEquals(PersonalSignIn.Saved, result)
        assertEquals("https://accounts.example/o/oauth2/auth?x=1", opened)
        assertEquals(listOf(
            "POST personal-credentials/gmail/start {teamId=team1}",
            "POST personal-credentials/gmail/complete {code=c+1,state=s1}",
        ), calls)
        assertNull(store.connectingPersonal)
    }

    @Test fun aReturnForAnotherStateIsRefusedWithoutClaiming() = runTest {
        val result = signIn("nuphos://personal-credential?provider=gmail&state=other&code=c1")
        assertEquals(PersonalSignIn.Failed("The provider came back with a mismatched request. Please try again."), result)
        assertFalse(calls.any { it.contains("/complete") })
    }

    @Test fun aReturnForAnotherProviderIsRefusedWithoutClaiming() = runTest {
        val result = signIn("nuphos://personal-credential?provider=google-drive&state=s1&code=c1")
        assertEquals(PersonalSignIn.Failed("The provider came back with a mismatched request. Please try again."), result)
        assertFalse(calls.any { it.contains("/complete") })
    }

    @Test fun aRepeatedKeyIsRefused() = runTest {
        val result = signIn("nuphos://personal-credential?provider=gmail&state=s1&state=s2&code=c1")
        assertEquals(PersonalSignIn.Failed("The provider came back with a mismatched request. Please try again."), result)
        assertFalse(calls.any { it.contains("/complete") })
    }

    @Test fun aReturnWithoutCodeSaysSo() = runTest {
        val result = signIn("nuphos://personal-credential?provider=gmail&state=s1")
        assertEquals(PersonalSignIn.Failed("The provider came back without a confirmation code. Please try again."), result)
        assertFalse(calls.any { it.contains("/complete") })
    }

    @Test fun theProvidersRefusalIsShown() = runTest {
        val result = signIn("nuphos://personal-credential?provider=gmail&error=access_denied")
        assertEquals(PersonalSignIn.Failed("access_denied"), result)
        assertFalse(calls.any { it.contains("/complete") })
    }

    @Test fun aBrowserClosedWithoutAReturnIsCancelledQuietly() = runTest {
        assertEquals(PersonalSignIn.Cancelled, signIn(null))
        assertFalse(calls.any { it.contains("/complete") })
        assertNull(store.connectingPersonal)
    }

    @Test fun aStartThatFailsSaysSoAndOpensNothing() = runTest {
        startFails = true
        var opened = false
        assertEquals(PersonalSignIn.Failed("Could not start authorization. Try again."), signIn("unused") { opened = true })
        assertFalse(opened)
    }

    @Test fun aBrowserThatCannotOpenSaysSo() = runTest {
        val result = signIn("unused") { throw IllegalStateException("No Activity found to handle Intent") }
        assertEquals(PersonalSignIn.Failed("The browser could not open. Refresh connectors before trying again."), result)
    }

    @Test fun aClaimThatFailsSaysSo() = runTest {
        completeFails = true
        val result = signIn("nuphos://personal-credential?provider=gmail&state=s1&code=c1")
        assertEquals(PersonalSignIn.Failed("Could not confirm authorization. Refresh and review connectors before starting again."), result)
    }

    @Test fun oneSignInAtATime() = runTest {
        val back = CompletableDeferred<String?>()
        val first = async { store.connectPersonal("gmail", "team1", {}) { back.await() } }
        testScheduler.runCurrent()
        assertEquals("gmail", store.connectingPersonal)
        assertEquals(PersonalSignIn.Cancelled, store.connectPersonal("google-drive", "team1", {}) { null })
        back.complete(null)
        assertEquals(PersonalSignIn.Cancelled, first.await())
        assertEquals(1, calls.count { it.contains("/start") })
    }

    @Test fun withoutAPersonalTransportItCannotStart() = runTest {
        val teamOnly = ConnectorsStore(ConnectorTransport { _, _, _, _, _ -> JsonValue.Null })
        assertEquals(PersonalSignIn.Failed("Could not start authorization. Try again."), teamOnly.connectPersonal("gmail", "team1", {}) { null })
    }

    @Test fun onlyThePersonalReturnReachesThePersonalSignIn() {
        val uri = "nuphos://personal-credential?provider=gmail&state=s1&code=c1"
        assertFalse(ConnectorCallback.isConnectorUri(uri))
        assertFalse(ConnectorIntents.dispatch(uri))
        assertFalse(PersonalCredentialIntents.dispatch("nuphos://linear-callback?state=s1"))
        assertTrue(PersonalCredentialIntents.dispatch(uri))
        assertEquals(uri, PersonalCredentialIntents.callback.value)
        assertNull(PersonalCredentialCallback.query("nuphos://personal-credential/extra?state=s1"))
        assertNull(PersonalCredentialCallback.query("https://personal-credential?state=s1"))
    }

    @Test fun theReturnIsTakenOnceAfterTheBrowserCloses() = runTest {
        val uri = "nuphos://personal-credential?provider=gmail&state=s1&code=c1"
        assertEquals(uri, awaitPersonalReturn({ PersonalCredentialIntents.dispatch(uri) }))
        assertNull(PersonalCredentialIntents.callback.value)
        // Closed without a return: nothing arrives, so the sign-in is cancelled.
        assertNull(awaitPersonalReturn({}))
    }
}
