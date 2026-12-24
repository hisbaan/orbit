package com.hisbaan.orbit.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRepliesTest {
    private var now = 0L
    private val replies = NotificationReplies { now }

    private suspend fun draft(ref: String, message: String) = replies.invoke(buildJsonObject {
        put("reply_ref", ref)
        put("message", message)
    }).pending

    @Test
    fun `only the confirmed draft goes to its selected conversation once`() = runBlocking {
        val sent = mutableListOf<String>()
        val ref = replies.register("Family on Signal") { sent.add(it) }
        replies.register("Alex on Messages") { error("wrong recipient") }
        assertTrue(replies.needsUnlock)
        val first = draft(ref, "On my way")!!
        val edit = draft(ref, "Five minutes")!!
        assertTrue(edit.needsUnlock)
        assertEquals("Reply to Family on Signal with “Five minutes”. Send it?", edit.question)
        assertTrue(sent.isEmpty())
        assertTrue(edit.run().done)
        assertFalse(edit.run().done)
        assertFalse(first.run().done)
        assertEquals(listOf("Five minutes"), sent)
    }

    @Test
    fun `missing expired and withdrawn notifications never report success`() = runBlocking {
        assertNull(draft("unknown", "hello"))
        val ref = replies.register("Alex") { error("expired") }
        val pending = draft(ref, "hello")!!
        now = 120_001
        assertNull(draft(ref, "hello"))
        assertFalse(pending.run().done)
        val withdrawn = replies.register("Alex") { false }
        assertFalse(draft(withdrawn, "hello")!!.run().done)
    }
}
