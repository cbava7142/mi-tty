package org.cbava7142.mitty.core

data class ParsedCommand(val name: String, val argument: String)

object CommandParser {
    fun parse(input: String): ParsedCommand {
        val trimmed = input.trim()
        val separator = trimmed.indexOfFirst(Char::isWhitespace)
        return if (separator < 0) {
            ParsedCommand(trimmed.lowercase(), "")
        } else {
            ParsedCommand(
                name = trimmed.substring(0, separator).lowercase(),
                argument = trimmed.substring(separator).trim()
            )
        }
    }
}
