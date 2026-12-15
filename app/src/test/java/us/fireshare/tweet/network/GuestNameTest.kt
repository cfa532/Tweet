package us.fireshare.tweet.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import us.fireshare.tweet.datamodel.HproseService
import java.lang.reflect.Proxy

/** Which Leither name an account is registered under, and signs in with. */
class GuestNameTest {
    /** Leither's user table on one node: name to password. The session id is the name. */
    private val users = mutableMapOf<String, String>()

    private val node = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(HproseService::class.java)
    ) { _, method, args ->
        val name = args[0] as String
        when (method.name) {
            "Register" -> {
                check(name !in users) { "5022:name exist" }
                users[name] = args[1] as String
                "uid-of-$name"
            }
            "Login" -> {
                check(users[name] == args[1]) { "1102:login info error" }
                mapOf("Sid" to "sid-of-$name")
            }
            else -> error("unexpected ${method.name}")
        }
    } as HproseService

    @Test
    fun `an account takes its username when that is free`() {
        assertEquals("alice", UserSession.guestRegister(node, "alice-id", "alice", "pw")?.name)
        assertEquals("alice", UserSession.guestLogin(node, "alice-id", "alice", "pw")?.name)
        assertEquals(setOf("alice"), users.keys)
    }

    @Test
    fun `an account takes its id when the username is someone else's`() {
        users["alice"] = "other"
        assertNull(UserSession.guestLogin(node, "alice-id", "alice", "pw"))
        assertEquals("alice-id", UserSession.guestRegister(node, "alice-id", "alice", "pw")?.name)

        // Even once the other user has the same password.
        users["alice"] = "pw"
        assertEquals("sid-of-alice-id", UserSession.guestLogin(node, "alice-id", "alice", "pw")?.sid)
    }

    @Test
    fun `registering again after a lost reply finds the same name`() {
        users["alice"] = "pw"
        assertEquals("alice", UserSession.guestRegister(node, "alice-id", "alice", "pw")?.name)
        assertEquals(setOf("alice"), users.keys)
    }
}
