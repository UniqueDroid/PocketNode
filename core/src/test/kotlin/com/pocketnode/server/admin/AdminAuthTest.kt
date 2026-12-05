package com.pocketnode.server.admin

import com.pocketnode.server.api.ApiDeps
import com.pocketnode.server.api.ApiFixture
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The password hash sessions are bound to in these tests; its content does not matter. */
private const val HASH = "pbkdf2-sha256\$1000\$c2FsdA==\$aGFzaA=="

class AdminAuthTest {
    // Few iterations keep the tests fast; the format and the default are checked separately.
    private val fast = 1_000

    @Test
    fun `hash verifies the same password and rejects another`() {
        val encoded = PasswordHasher.hash("correct horse", fast)
        assertTrue(PasswordHasher.verify("correct horse", encoded))
        assertFalse(PasswordHasher.verify("correct horsf", encoded))
        assertFalse(PasswordHasher.verify("", encoded))
    }

    @Test
    fun `encoded form is pbkdf2-sha256 with at least 120000 iterations and a 16 byte salt`() {
        val parts = PasswordHasher.hash("correct horse").split("$")
        assertEquals(4, parts.size)
        assertEquals("pbkdf2-sha256", parts[0])
        assertTrue(parts[1].toInt() >= 120_000)
        assertEquals(16, Base64.getDecoder().decode(parts[2]).size)
        assertEquals(32, Base64.getDecoder().decode(parts[3]).size)
    }

    @Test
    fun `two hashes of one password differ`() {
        assertNotEquals(PasswordHasher.hash("correct horse", fast), PasswordHasher.hash("correct horse", fast))
    }

    @Test
    fun `short password is rejected`() {
        val e = assertFailsWith<IllegalArgumentException> { PasswordHasher.hash("1234567", fast) }
        assertEquals("Password must have at least 8 characters", e.message)
        PasswordHasher.hash("12345678", fast)
    }

    @Test
    fun `verify returns false for malformed encodings`() {
        val good = PasswordHasher.hash("correct horse", fast)
        val parts = good.split("$")
        val bad = listOf(
            "",
            "garbage",
            "pbkdf2-sha256\$1000\$AAAA",
            "pbkdf2-sha1\$1000\$${parts[2]}\$${parts[3]}",
            "pbkdf2-sha256\$abc\$${parts[2]}\$${parts[3]}",
            "pbkdf2-sha256\$0\$${parts[2]}\$${parts[3]}",
            "pbkdf2-sha256\$-5\$${parts[2]}\$${parts[3]}",
            "pbkdf2-sha256\$1000\$!!!\$${parts[3]}",
            "pbkdf2-sha256\$1000\$${parts[2]}\$!!!",
            "pbkdf2-sha256\$1000\$\$",
            "$good\$extra",
        )
        for (encoded in bad) assertFalse(PasswordHasher.verify("correct horse", encoded), encoded)
    }

    @Test
    fun `session token is 32 random bytes as url-safe base64 without padding`() {
        val store = SessionStore()
        val token = store.create(HASH)
        assertEquals(43, token.length)
        assertTrue(Regex("[A-Za-z0-9_-]{43}").matches(token), token)
        assertEquals(32, Base64.getUrlDecoder().decode(token).size)
        assertNotEquals(token, store.create(HASH))
    }

    @Test
    fun `session expires after 12 h idle and after 7 days absolute`() {
        var now = 0L
        val store = SessionStore(clock = { now })
        val hour = 3_600_000L

        val idle = store.create(HASH)
        now += 11 * hour
        assertTrue(store.valid(idle, HASH))
        now += 11 * hour // 22 h since creation, 11 h since the last use: idle refreshed
        assertTrue(store.valid(idle, HASH))
        now += 12 * hour + 1 // more than 12 h unused
        assertFalse(store.valid(idle, HASH))
    }

    @Test
    fun `absolute limit applies to a constantly used session`() {
        var now = 0L
        val store = SessionStore(clock = { now })
        val token = store.create(HASH)
        val step = 6 * 3_600_000L
        while (now < 7 * 86_400_000L - step) {
            now += step
            assertTrue(store.valid(token, HASH))
        }
        now = 7 * 86_400_000L
        assertFalse(store.valid(token, HASH))
    }

    @Test
    fun `unknown and null tokens are invalid`() {
        val store = SessionStore()
        assertFalse(store.valid(null, HASH))
        assertFalse(store.valid("", HASH))
        assertFalse(store.valid("nope", HASH))
    }

    @Test
    fun `removed and cleared sessions are invalid`() {
        val store = SessionStore()
        val a = store.create(HASH)
        val b = store.create(HASH)
        val c = store.create(HASH)
        store.remove(a)
        assertFalse(store.valid(a, HASH))
        assertTrue(store.valid(b, HASH))
        store.clear()
        assertFalse(store.valid(b, HASH))
        assertFalse(store.valid(c, HASH))
    }

    @Test
    fun `a session is valid only under the password hash it was created with`() {
        val store = SessionStore()
        val token = store.create(HASH)
        assertFalse(store.valid(token, null), "no password set")
        val other = store.create(HASH)
        assertFalse(store.valid(other, "pbkdf2-sha256\$1000\$b3RoZXI=\$b3RoZXI="), "password changed")
        // A session that failed against a changed password stays gone even if the old hash came back.
        assertFalse(store.valid(other, HASH))
    }

    @Test
    fun `5 failures lock an ip for 60 s, the 6th doubles it, capped at 30 min`() {
        var now = 1_000_000L
        val throttle = LoginThrottle(clock = { now })
        repeat(4) { throttle.failure("1.1.1.1"); assertEquals(0L, throttle.lockedForMs("1.1.1.1")) }
        throttle.failure("1.1.1.1")
        assertEquals(60_000L, throttle.lockedForMs("1.1.1.1"))
        assertEquals(0L, throttle.lockedForMs("2.2.2.2"))
        now += 20_000
        assertEquals(40_000L, throttle.lockedForMs("1.1.1.1"))
        now += 40_000
        assertEquals(0L, throttle.lockedForMs("1.1.1.1"))

        throttle.failure("1.1.1.1") // 6th
        assertEquals(120_000L, throttle.lockedForMs("1.1.1.1"))
        now += 120_000
        throttle.failure("1.1.1.1") // 7th
        assertEquals(240_000L, throttle.lockedForMs("1.1.1.1"))

        // 8th: 480 s, 9th: 960 s, 10th: 1920 s capped to 1800 s
        now += 240_000; throttle.failure("1.1.1.1")
        assertEquals(480_000L, throttle.lockedForMs("1.1.1.1"))
        now += 480_000; throttle.failure("1.1.1.1")
        assertEquals(960_000L, throttle.lockedForMs("1.1.1.1"))
        now += 960_000; throttle.failure("1.1.1.1")
        assertEquals(1_800_000L, throttle.lockedForMs("1.1.1.1"))
        now += 1_800_000; throttle.failure("1.1.1.1")
        assertEquals(1_800_000L, throttle.lockedForMs("1.1.1.1"))
    }

    @Test
    fun `a huge failure count does not overflow the lock`() {
        var now = 0L
        val throttle = LoginThrottle(clock = { now })
        repeat(200) { throttle.failure("9.9.9.9"); now += 1_800_000 }
        throttle.failure("9.9.9.9")
        assertEquals(1_800_000L, throttle.lockedForMs("9.9.9.9"))
    }

    @Test
    fun `success resets the ip`() {
        var now = 0L
        val throttle = LoginThrottle(clock = { now })
        repeat(5) { throttle.failure("1.1.1.1") }
        assertEquals(60_000L, throttle.lockedForMs("1.1.1.1"))
        throttle.success("1.1.1.1")
        assertEquals(0L, throttle.lockedForMs("1.1.1.1"))
        repeat(4) { throttle.failure("1.1.1.1") }
        assertEquals(0L, throttle.lockedForMs("1.1.1.1"), "the count started again from zero")
        throttle.failure("1.1.1.1")
        assertEquals(60_000L, throttle.lockedForMs("1.1.1.1"))
    }

    @Test
    fun `an ip whose lock ended more than 30 min ago is forgotten`() {
        var now = 0L
        val throttle = LoginThrottle(clock = { now })
        repeat(5) { throttle.failure("1.1.1.1") } // locked until 60 s
        repeat(4) { throttle.failure("2.2.2.2") } // never locked: kept
        now = 60_000L + 1_800_000L - 1
        throttle.failure("3.3.3.3")
        assertEquals(3, throttle.trackedIps())
        now += 1
        throttle.failure("3.3.3.3")
        assertEquals(2, throttle.trackedIps(), "1.1.1.1 is pruned")
        throttle.failure("1.1.1.1")
        assertEquals(0L, throttle.lockedForMs("1.1.1.1"), "its count started again from one")
    }

    @Test
    fun `an ip whose lock ended less than 30 min ago keeps its count`() {
        var now = 0L
        val throttle = LoginThrottle(clock = { now })
        repeat(5) { throttle.failure("1.1.1.1") }
        now = 60_000L + 1_800_000L - 1
        throttle.failure("1.1.1.1") // 6th
        assertEquals(120_000L, throttle.lockedForMs("1.1.1.1"))
    }

    @Test
    fun `more than 30 failures in 60 s from many ips lock everyone until the window passes`() {
        var now = 1_000_000L
        val throttle = LoginThrottle(clock = { now })
        repeat(30) { i -> throttle.failure("10.0.0.$i"); now += 1_000 }
        assertEquals(0L, throttle.lockedForMs("10.0.1.1"), "30 failures are still allowed")
        // the 31st failure, 30 s after the first one
        throttle.failure("10.0.0.99")
        // the oldest failure was at 1_000_000, now is 1_030_000: it leaves the window at 1_060_000
        assertEquals(30_000L, throttle.lockedForMs("10.0.1.1"))
        assertEquals(30_000L, throttle.lockedForMs("10.0.0.0"))
        now += 29_999
        assertEquals(1L, throttle.lockedForMs("10.0.1.1"))
        now += 1
        assertEquals(0L, throttle.lockedForMs("10.0.1.1"))
    }

    @Test
    fun `sessions survive a new ApiDeps`() {
        val fixture = ApiFixture()
        val state = AdminState(keys = fixture.keys, requests = fixture.requests)
        val token = state.sessions.create(HASH)

        fun deps() = ApiDeps(fixture.engine, fixture.catalog, keys = state.keys, requests = state.requests)
        val first = deps()
        val second = deps() // e.g. after a server restart for a settings change
        assertSame(first.keys, second.keys)
        assertSame(first.requests, second.requests)
        assertTrue(state.sessions.valid(token, HASH))
    }
}
