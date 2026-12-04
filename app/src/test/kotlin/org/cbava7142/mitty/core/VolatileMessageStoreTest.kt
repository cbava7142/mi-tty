package org.cbava7142.mitty.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VolatileMessageStoreTest {
    @Test
    fun clearRemovesAllInMemoryMessages() {
        val store = VolatileMessageStore()
        store.add("local", "one")
        store.add("peer", "two")

        store.clear()

        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun storesMessagesInInsertionOrder() {
        val store = VolatileMessageStore()
        store.add("local", "one")
        store.add("peer", "two")

        assertEquals(listOf(ChatLine("local", "one"), ChatLine("peer", "two")), store.messages)
    }
}
