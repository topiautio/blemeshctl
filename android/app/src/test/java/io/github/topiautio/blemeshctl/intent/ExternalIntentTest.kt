package io.github.topiautio.blemeshctl.intent

import io.github.topiautio.blemeshctl.control.ControlTarget
import io.github.topiautio.blemeshctl.control.QuickAction
import io.github.topiautio.blemeshctl.library.InMemoryLibraryStorage
import io.github.topiautio.blemeshctl.library.LightLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalIntentTest {
    private val addrA = "AA:BB:CC:DD:EE:01"
    private val addrB = "AA:BB:CC:DD:EE:02"

    private fun fixture(): Triple<ExternalCommandStore, LightLibrary, String> {
        val store = ExternalCommandStore(InMemoryLibraryStorage())
        store.setEnabled(true)
        val token = store.token!!
        val library = LightLibrary(InMemoryLibraryStorage())
        library.setAlias(addrA, "Tyopoyta")
        library.setAlias(addrB, "Lattia")
        library.saveGroup("Olohuone", listOf("Tyopoyta", "Lattia"))
        library.saveScene("Iltavalo", "color ff8800 40")
        return Triple(store, library, token)
    }

    @Test
    fun externalCommandsAreDisabledByDefaultAndGenerateTokenWhenEnabled() {
        val store = ExternalCommandStore(InMemoryLibraryStorage())
        assertFalse(store.enabled)
        assertNull(store.token)

        val (_, library, _) = fixture()
        val rejected = ExternalIntentParser.parseRequest(
            commandName = "on",
            target = addrA,
            token = "anything",
            color = null,
            brightness = null,
            scene = null,
            store = store,
            library = library,
            lastLightAddress = addrA,
        )
        assertEquals(RejectReason.DISABLED, (rejected as ExternalParseResult.Rejected).reason)

        store.setEnabled(true)
        assertTrue(store.enabled)
        val firstToken = store.token!!
        assertEquals(32, firstToken.length)
        assertTrue(store.isTokenValid(firstToken))
        assertFalse(store.isTokenValid(firstToken.dropLast(1) + if (firstToken.last() == '0') '1' else '0'))

        val nextToken = store.regenerateToken()
        assertNotEquals(firstToken, nextToken)
        assertFalse(store.isTokenValid(firstToken))
        assertTrue(store.isTokenValid(nextToken))
    }

    @Test
    fun missingOrWrongTokenIsRejectedBeforeResolvingTargetOrScene() {
        val (store, library, _) = fixture()

        for (badToken in listOf<String?>(null, "", "wrong-token")) {
            val res = ExternalIntentParser.parseRequest(
                commandName = "on",
                target = "does-not-exist",
                token = badToken,
                color = null,
                brightness = null,
                scene = null,
                store = store,
                library = library,
                lastLightAddress = null,
            )
            assertEquals(RejectReason.INVALID_TOKEN, (res as ExternalParseResult.Rejected).reason)
        }
    }

    @Test
    fun validRequestsResolveTargetsAndAllSixCommands() {
        val (store, library, token) = fixture()

        val on = ExternalIntentParser.parseRequest("on", "Tyopoyta", token, null, null, null, store, library, null)
            as ExternalParseResult.Authorized
        assertEquals(QuickAction.Power(ControlTarget.Light(addrA), on = true), on.action)

        val off = ExternalIntentParser.parseRequest("off", "Olohuone", token, null, null, null, store, library, null)
            as ExternalParseResult.Authorized
        assertEquals(QuickAction.Power(ControlTarget.Group("Olohuone"), on = false), off.action)

        val toggleFallback = ExternalIntentParser.parseRequest("toggle", null, token, null, null, null, store, library, addrB)
            as ExternalParseResult.Authorized
        assertEquals(QuickAction.Toggle(ControlTarget.Light(addrB)), toggleFallback.action)

        val color = ExternalIntentParser.parseRequest("color", addrA, token, "orange", "55", null, store, library, null)
            as ExternalParseResult.Authorized
        assertEquals(QuickAction.Colour(ControlTarget.Light(addrA), 255, 136, 0, 55), color.action)

        val white = ExternalIntentParser.parseRequest("white", addrA, token, null, "40", null, store, library, null)
            as ExternalParseResult.Authorized
        assertEquals(QuickAction.White(ControlTarget.Light(addrA), 40), white.action)

        val scene = ExternalIntentParser.parseRequest("scene", "olohuone", token, null, null, "iltavalo", store, library, null)
            as ExternalParseResult.Authorized
        assertEquals(QuickAction.ApplyScene(ControlTarget.Group("Olohuone"), "Iltavalo"), scene.action)
    }

    @Test
    fun uriParsingHandlesEncodedHexAndQueryParameters() {
        val (store, library, token) = fixture()

        val colorUri = "blemeshctl://color?target=Tyopoyta&color=%23123456&brightness=80&token=$token"
        val res = ExternalIntentParser.parseUri(colorUri, store, library, null) as ExternalParseResult.Authorized
        assertEquals(QuickAction.Colour(ControlTarget.Light(addrA), 0x12, 0x34, 0x56, 80), res.action)

        val toggleGroup = "blemeshctl://toggle?target=Olohuone&token=$token"
        val rejected = ExternalIntentParser.parseUri(toggleGroup, store, library, null) as ExternalParseResult.Rejected
        assertEquals(RejectReason.GROUP_TOGGLE_UNSUPPORTED, rejected.reason)
    }

    @Test
    fun invalidParametersAndMissingTargetsAreRejected() {
        val (store, library, token) = fixture()

        val badColor = ExternalIntentParser.parseRequest("color", addrA, token, "not-a-color", "50", null, store, library, null)
        assertEquals(RejectReason.INVALID_PARAMETERS, (badColor as ExternalParseResult.Rejected).reason)

        val badBrightness = ExternalIntentParser.parseRequest("white", addrA, token, null, "101", null, store, library, null)
        assertEquals(RejectReason.INVALID_PARAMETERS, (badBrightness as ExternalParseResult.Rejected).reason)

        val blankBrightness = ExternalIntentParser.parseRequest("white", addrA, token, null, "", null, store, library, null)
        assertEquals(RejectReason.INVALID_PARAMETERS, (blankBrightness as ExternalParseResult.Rejected).reason)

        val unknownTarget = ExternalIntentParser.parseRequest("on", "Missing", token, null, null, null, store, library, null)
        assertEquals(RejectReason.UNKNOWN_TARGET, (unknownTarget as ExternalParseResult.Rejected).reason)

        val missingTarget = ExternalIntentParser.parseRequest("on", null, token, null, null, null, store, library, null)
        assertEquals(RejectReason.MISSING_TARGET, (missingTarget as ExternalParseResult.Rejected).reason)
    }
}
