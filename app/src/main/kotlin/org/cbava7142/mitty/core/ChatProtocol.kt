package org.cbava7142.mitty.core

enum class MessageType {
    REQUEST,
    ACCEPT,
    DECLINE,
    MSG,
    BYE
}

data class ChatProtocolMessage(
    val type: MessageType,
    val text: String = ""
)

object ChatProtocol {
    fun encode(message: ChatProtocolMessage): String =
        """{"type":${message.type.name.toJsonString()},"text":${message.text.toJsonString()}}"""

    fun decode(json: String): ChatProtocolMessage {
        val fields = JsonObjectReader(json).read()
        return ChatProtocolMessage(
            type = MessageType.valueOf(fields["type"] ?: throw IllegalArgumentException("Missing message type")),
            text = fields["text"].orEmpty()
        )
    }

    private fun String.toJsonString(): String = buildString {
        append('"')
        for (character in this@toJsonString) {
            when (character) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) {
                    append("\\u")
                    append(character.code.toString(16).padStart(4, '0'))
                } else {
                    append(character)
                }
            }
        }
        append('"')
    }

    private class JsonObjectReader(private val source: String) {
        private var position = 0

        fun read(): Map<String, String> {
            skipWhitespace()
            expect('{')
            skipWhitespace()
            val fields = mutableMapOf<String, String>()
            if (take('}')) return finish(fields)
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                val value = readString()
                require(key == "type" || key == "text") { "Unsupported message field: $key" }
                require(fields.put(key, value) == null) { "Duplicate message field: $key" }
                skipWhitespace()
                if (take('}')) return finish(fields)
                expect(',')
            }
        }

        private fun finish(fields: Map<String, String>): Map<String, String> {
            skipWhitespace()
            require(position == source.length) { "Unexpected content after message object" }
            return fields
        }

        private fun readString(): String {
            expect('"')
            return buildString {
                while (position < source.length) {
                    val character = source[position++]
                    when {
                        character == '"' -> return@buildString
                        character == '\\' -> append(readEscape())
                        character.code < 0x20 -> throw IllegalArgumentException("Unescaped control character")
                        else -> append(character)
                    }
                }
                throw IllegalArgumentException("Unterminated JSON string")
            }
        }

        private fun readEscape(): Char {
            require(position < source.length) { "Incomplete JSON escape" }
            return when (val escaped = source[position++]) {
                '"', '\\', '/' -> escaped
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    require(position + 4 <= source.length) { "Incomplete Unicode escape" }
                    val code = source.substring(position, position + 4).toIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid Unicode escape")
                    position += 4
                    code.toChar()
                }
                else -> throw IllegalArgumentException("Invalid JSON escape: \\$escaped")
            }
        }

        private fun skipWhitespace() {
            while (position < source.length && source[position] in charArrayOf(' ', '\t', '\n', '\r')) {
                position++
            }
        }

        private fun expect(character: Char) {
            require(position < source.length && source[position] == character) {
                "Expected '$character' at position $position"
            }
            position++
        }

        private fun take(character: Char): Boolean {
            if (position < source.length && source[position] == character) {
                position++
                return true
            }
            return false
        }
    }
}
