package com.pp.jiocall

import com.pp.jiocall.jio.requestAccountError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The message a user sees when the router refuses `request_account` — the
 *  exact text the "192.168.29.1 answered 400" report came with. */
class RequestAccountErrorTest {

    @Test
    fun a400CarriesTheRouterWordsAndWhatToDo() {
        val message = requestAccountError("192.168.29.1", 400, "Bad Request: origin-form rejected")
        assertTrue(
            "status and router body expected, was: $message",
            message.startsWith("192.168.29.1 answered 400: Bad Request: origin-form rejected"),
        )
        assertTrue("must explain the refusal: $message", message.contains("not like a Jio voice router"))
        assertTrue("must say what to check: $message", message.contains("JioFiber/AirFiber Wi-Fi"))
    }

    @Test
    fun otherStatusesKeepTheRouterWordsWithoutTheHint() {
        val message = requestAccountError("192.168.1.1", 403, "device not allowed")
        assertEquals("192.168.1.1 answered 403: device not allowed", message)
    }

    @Test
    fun whitespaceInTheBodyIsCollapsed() {
        val message = requestAccountError("10.0.0.1", 500, "server\n  exploded\n\there")
        assertEquals("10.0.0.1 answered 500: server exploded here", message)
    }

    @Test
    fun emptyAndHugeBodiesAreLeftOutOfTheMessage() {
        assertEquals("10.0.0.1 answered 500", requestAccountError("10.0.0.1", 500, "   "))
        val message = requestAccountError("10.0.0.1", 400, "x".repeat(500))
        assertFalse("a huge body must be dropped: $message", message.contains("xxxx"))
        assertTrue(message.startsWith("10.0.0.1 answered 400."))
    }
}
