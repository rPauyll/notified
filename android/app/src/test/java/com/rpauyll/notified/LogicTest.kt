package com.rpauyll.notified

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    private fun msg(state: String = "open", seen: Boolean = false, expires: Long = 100) =
        Msg("a", 1, "p", "P", "t", "b", "normal", "", false, listOf(Btn("x", "X", false, "")), state, "", 0, expires, seen)

    @Test fun readsQrAndLink() {
        val want = Pairing("https://notified.example.com", "ABCD2345")
        assertEquals(want, pairingOf("https://notified.example.com/pair#ABCD2345"))
        assertEquals(want, pairingOf("notified://pair?server=https%3A%2F%2Fnotified.example.com&code=abcd-2345"))
        assertEquals(Pairing("http://192.0.2.4:8080", "ABCD2345"), pairingOf("http://192.0.2.4:8080/pair#ABCD2345"))
        for (bad in listOf("https://example.com", "https://notified.example.com/pair#", "ftp://x/pair#ABCD2345", "https://me:pw@x.com/pair#ABCD2345", "notified://pair?code=ABCD2345", "hello")) assertNull(bad, pairingOf(bad))
    }

    @Test fun addressGetsHttps() {
        assertEquals("https://notified.example.com", cleanServer(" notified.example.com/ "))
        assertNull(cleanServer("")); assertNull(cleanServer("javascript://x")); assertNull(cleanServer("https://"))
    }

    @Test fun refusesIdsThatCouldBePaths() {
        assertNull(msgOf(JSONObject("""{"id":"../../x","title":"t"}""")))
        assertNotNull(msgOf(JSONObject("""{"id":"ok_1-A","title":"t"}""")))
        assertEquals("", msgOf(JSONObject("""{"id":"a","url":"intent://x"}"""))!!.url)
    }

    @Test fun buttonsLiveOnlyWhileTheyWork() {
        assertEquals(1, msg().live(99).size); assertEquals(0, msg().live(100).size)
        assertEquals(1, msg("failed").live(1).size); assertEquals(0, msg("working").live(1).size); assertEquals(0, msg("done").live(1).size)
    }

    @Test fun ringsOnlyWhenItShould() {
        assertEquals(Ring.ALERT, ring(null, msg(), false, false))
        assertEquals(Ring.NOTHING, ring(null, msg("done"), false, false)) // answered elsewhere while this phone was off
        assertEquals(Ring.NOTHING, ring(null, msg(), true, false))
        assertEquals(Ring.QUIETLY, ring(msg(), msg("working"), false, false))
        assertEquals(Ring.NOTHING, ring(msg(seen = true), msg("done"), false, false))
        assertEquals(Ring.QUIETLY, ring(msg(seen = true), msg("done"), false, true))
        assertEquals(Ring.ALERT, ring(msg(seen = true), msg("failed"), true, true))
    }

    @Test fun waitsLongerEachTime() = assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L), (0..7).map(::backoff))

    @Test fun everyTextExistsInBothLanguages() {
        assertEquals(T.EN.keys, T.HE.keys)
        val hole = Regex("\\{\\w+\\}")
        T.EN.forEach { (k, v) ->
            val want = hole.findAll(v.toString()).map { it.value }.toSet()
            val he = T.HE[k]
            (if (he is G) listOf(he.m, he.f, he.n) else listOf(he.toString())).forEach { assertEquals(k, want, hole.findAll(it).map { h -> h.value }.toSet()) }
        }
    }
}
