package com.zizo.zyxel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Learn Mode redaction/analysis tests. Fixtures only, never shipped data. */
class LearnModeTest {

    @Test
    fun urlSecretsRedactedOthersKept() {
        val out = LearnModeLogic.sanitizeUrl(
            "http://192.168.1.1/cgi-bin/DAL?oid=paren_ctl&sessionkey=abc123&mac=AA:BB"
        )
        assertTrue(out.contains("oid=paren_ctl"))
        assertTrue(out.contains("mac=AA:BB"))
        assertFalse(out.contains("abc123"))
        assertTrue(out.contains(LearnModeLogic.REDACTED))
    }

    @Test
    fun jsonBodySecretsRedactedRecursively() {
        val body = """{"PhysAddress":"AA:BB:CC:00:00:01","Internet_Blocking_Enable":true,""" +
            """"Input_Passwd":"c2VjcmV0","nested":{"token":"tok123","iv":"xyz","content":"cipher"}}"""
        val out = LearnModeLogic.sanitizeBody(body, "application/json")
        assertTrue(out.contains("AA:BB:CC:00:00:01"))
        assertTrue(out.contains("Internet_Blocking_Enable"))
        assertFalse(out.contains("c2VjcmV0"))
        assertFalse(out.contains("tok123"))
        assertFalse(out.contains("cipher"))
    }

    @Test
    fun formBodyPasswordRedacted() {
        val out = LearnModeLogic.sanitizeBody(
            "username=admin&password=hunter2&mac=AA%3ABB",
            "application/x-www-form-urlencoded"
        )
        assertTrue(out.contains("username=admin"))
        assertFalse(out.contains("hunter2"))
    }

    @Test
    fun recordRedactsBeforeStorage() {
        val r = LearnModeLogic.record(
            1000L, "post",
            "http://192.168.1.1/UserLogin?sessionkey=zzz",
            """{"Input_Account":"admin","Input_Passwd":"cHc=","content":"abc","key":"k","iv":"i"}""",
            "application/json", "js"
        )
        assertEquals("POST", r.method)
        assertFalse(r.url.contains("zzz"))
        assertFalse(r.body!!.contains("cHc="))
        assertFalse(r.body!!.contains("\"abc\""))
        assertTrue(r.body!!.contains("admin"))
    }

    @Test
    fun candidatesAreWritesAndBlockingGets() {
        val reqs = listOf(
            LearnModeLogic.record(1, "GET", "http://r/cgi-bin/DAL?oid=lanhosts", null, null, "intercept"),
            LearnModeLogic.record(2, "POST", "http://r/cgi-bin/DAL", """{"oid":"paren_ctl"}""", "application/json", "js"),
            LearnModeLogic.record(3, "GET", "http://r/block?mac=AA", null, null, "intercept"),
            LearnModeLogic.record(4, "GET", "http://r/style.css", null, null, "intercept")
        )
        val c = LearnModeLogic.candidates(reqs)
        assertEquals(2, c.size)
        assertEquals("POST", c[0].method)
        assertTrue(c[1].url.contains("block"))
    }

    @Test
    fun dedupePrefersBodyCopy() {
        val list = mutableListOf<RecordedRequest>()
        val noBody = LearnModeLogic.record(1000, "POST", "http://r/x", null, null, "intercept")
        val withBody = LearnModeLogic.record(
            1500, "POST", "http://r/x", """{"mac":"AA"}""", "application/json", "js"
        )
        assertTrue(LearnModeLogic.addDeduped(list, noBody))
        assertFalse(LearnModeLogic.addDeduped(list, withBody))
        assertEquals(1, list.size)
        assertTrue(list[0].body!!.contains("AA"))
        // Far apart in time: a real second request is kept.
        val later = LearnModeLogic.record(60000, "POST", "http://r/x", null, null, "js")
        assertTrue(LearnModeLogic.addDeduped(list, later))
        assertEquals(2, list.size)
    }

    @Test
    fun jsonRoundTripKeepsRedaction() {
        val reqs = listOf(
            LearnModeLogic.record(
                42, "POST", "http://r/y?token=secret1",
                """{"password":"p1","mac":"AA"}""", "application/json", "js"
            )
        )
        val text = LearnModeLogic.toJson(reqs)
        assertFalse(text.contains("secret1"))
        assertFalse(text.contains("p1\""))
        val back = LearnModeLogic.fromJson(text)
        assertEquals(1, back.size)
        assertEquals("POST", back[0].method)
        assertTrue(back[0].body!!.contains("AA"))
    }

    @Test
    fun concurrentAddsDuringCandidatesDoNotCrash() {
        // Regression: real-router ConcurrentModificationException when
        // WebView threads added entries while the UI iterated in
        // candidates/render.
        val list = mutableListOf<RecordedRequest>()
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val writers = (0 until 4).map { w ->
            Thread {
                try {
                    repeat(500) { i ->
                        LearnModeLogic.addDeduped(
                            list,
                            LearnModeLogic.record(
                                System.currentTimeMillis() + i, "POST",
                                "http://r/block-$w-$i", "{\"mac\":\"AA\"}",
                                "application/json", "js"
                            ), windowMillis = 0
                        )
                    }
                } catch (t: Throwable) { errors.add(t) }
            }
        }
        val reader = Thread {
            try {
                repeat(500) {
                    LearnModeLogic.candidates(list)
                    LearnModeLogic.summary(list)
                    LearnModeLogic.toJson(list)
                    LearnModeLogic.snapshot(list).takeLast(30)
                }
            } catch (t: Throwable) { errors.add(t) }
        }
        writers.forEach { it.start() }; reader.start()
        writers.forEach { it.join() }; reader.join()
        assertTrue("concurrent access errors: $errors", errors.isEmpty())
        assertEquals(2000, LearnModeLogic.snapshot(list).size)
        assertEquals(2000, LearnModeLogic.candidates(list).size)
    }

    @Test
    fun alreadyInUsePageTextDetected() {
        assertTrue(LearnSessionLogic.isAlreadyInUse(
            "Login admin This username is already in use."))
        assertTrue(LearnSessionLogic.isAlreadyInUse("Already logged in"))
        assertFalse(LearnSessionLogic.isAlreadyInUse("Login User Name Password"))
        assertFalse(LearnSessionLogic.isAlreadyInUse(null))
        assertFalse(LearnSessionLogic.isAlreadyInUse(""))
    }

    @Test
    fun releasedSessionBlocksAppReadsUntilReturn() {
        assertTrue(LearnSessionLogic.appMayRead(
            LearnSessionLogic.State.APP_SESSION))
        assertFalse(LearnSessionLogic.appMayRead(
            LearnSessionLogic.State.RELEASED_FOR_LEARN))
        assertFalse(LearnSessionLogic.appMayRead(
            LearnSessionLogic.State.ALREADY_IN_USE))
        assertTrue(LearnSessionLogic.appMayRead(
            LearnSessionLogic.State.RETURNED))
        assertEquals(
            LearnSessionLogic.State.ALREADY_IN_USE,
            LearnSessionLogic.nextOnPageText(
                LearnSessionLogic.State.RELEASED_FOR_LEARN,
                "This username is already in use."))
        assertEquals(
            LearnSessionLogic.State.RELEASED_FOR_LEARN,
            LearnSessionLogic.nextOnPageText(
                LearnSessionLogic.State.RELEASED_FOR_LEARN, "Login"))
    }
}
