package org.cbava7142.mitty.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatProtocolTest {
    @Test
    fun roundTripsHandshakeAndMessageTypes() {
        MessageType.values().forEach { type ->
            val original = ChatProtocolMessage(type, "hello\nworld")
            assertEquals(original, ChatProtocol.decode(ChatProtocol.encode(original)))
        }
    }

    @Test
    fun roundTripsJsonEscapesAndUnicode() {
        val original = ChatProtocolMessage(MessageType.MSG, "quote \" slash \\ tab\t nul\u0000 snowman ☃")

        assertEquals(original, ChatProtocol.decode(ChatProtocol.encode(original)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownMessageType() {
        ChatProtocol.decode("""{"type":"UNKNOWN"}""")
    }
}
