package org.cbava7142.mitty.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CommandParserTest {
    @Test
    fun parsesCommandAndPreservesArgumentSpacing() {
        assertEquals(ParsedCommand("connect", "01"), CommandParser.parse("  CONNECT  01  "))
        assertEquals(ParsedCommand("msg", "hello there"), CommandParser.parse("msg hello there"))
    }

    @Test
    fun parsesEmptyInput() {
        assertEquals(ParsedCommand("", ""), CommandParser.parse(" \t "))
    }
}
