package io.github.alexeikramm.sovereign.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ServerProtocolEditModeTest {

    @Test
    fun `shared golden vector state_changed_edit_mode decodes and re-encodes identically`() {
        val vectorFile = listOf(
            File("fixtures/phone-server-desktop/protocol-vectors/state_changed_edit_mode.json"),
            File("../fixtures/phone-server-desktop/protocol-vectors/state_changed_edit_mode.json"),
            File("../../fixtures/phone-server-desktop/protocol-vectors/state_changed_edit_mode.json"),
        ).firstOrNull { it.isFile } ?: error("state_changed_edit_mode.json not found")

        val raw = vectorFile.readText(Charsets.UTF_8)
        val decoded = ServerProtocol.decode(raw)
        assertTrue("Expected Decoded, got $decoded", decoded is DecodeResult.Decoded)
        val msg = (decoded as DecodeResult.Decoded).message
        assertEquals(MessageType.STATE_CHANGED, msg.type)
        val payload = msg.payload as StateChangedPayload
        assertEquals(PipelineState.LISTENING, payload.state)
        assertEquals(true, payload.editMode)
        assertEquals(Json.parseToJsonElement(raw), Json.parseToJsonElement(ServerProtocol.encode(msg)))
    }

    @Test
    fun `STATE_CHANGED omits editMode when null and serializes true or false when set`() {
        val base = ServerMessage(
            type = MessageType.STATE_CHANGED,
            id = "id-1",
            ts = 1000L,
            payload = StateChangedPayload(sessionId = "s-1", state = PipelineState.LISTENING),
        )
        val baseJson = Json.parseToJsonElement(ServerProtocol.encode(base)).jsonObject
        val basePayload = baseJson["payload"]!!.jsonObject
        assertFalse("Default null editMode must be omitted for v1 vector parity", "editMode" in basePayload)
        val decodedBase = (ServerProtocol.decode(ServerProtocol.encode(base)) as DecodeResult.Decoded).message
        assertNull((decodedBase.payload as StateChangedPayload).editMode)

        val onMsg = ServerMessage(
            type = MessageType.STATE_CHANGED,
            id = "id-2",
            ts = 1001L,
            payload = StateChangedPayload(sessionId = "s-1", state = PipelineState.LISTENING, editMode = true),
        )
        val onEncoded = ServerProtocol.encode(onMsg)
        val onPayload = Json.parseToJsonElement(onEncoded).jsonObject["payload"]!!.jsonObject
        assertEquals(true, onPayload["editMode"]?.jsonPrimitive?.booleanOrNull)
        val decodedOn = (ServerProtocol.decode(onEncoded) as DecodeResult.Decoded).message
        assertEquals(true, (decodedOn.payload as StateChangedPayload).editMode)

        val offMsg = ServerMessage(
            type = MessageType.STATE_CHANGED,
            id = "id-3",
            ts = 1002L,
            payload = StateChangedPayload(sessionId = "s-1", state = PipelineState.LISTENING, editMode = false),
        )
        val offEncoded = ServerProtocol.encode(offMsg)
        val decodedOff = (ServerProtocol.decode(offEncoded) as DecodeResult.Decoded).message
        assertEquals(false, (decodedOff.payload as StateChangedPayload).editMode)
    }
}
