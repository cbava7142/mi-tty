package org.cbava7142.mitty.core

import androidx.compose.runtime.mutableStateListOf

data class ChatLine(val sender: String, val text: String)

class VolatileMessageStore {
    val messages = mutableStateListOf<ChatLine>()

    fun add(sender: String, text: String) {
        messages.add(ChatLine(sender, text))
    }

    fun clear() {
        messages.clear()
    }
}
