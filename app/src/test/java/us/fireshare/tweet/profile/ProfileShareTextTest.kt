package us.fireshare.tweet.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileShareTextTest {
    @Test
    fun nameAndBioPrecedeTheLink() {
        assertEquals(
            "Ann\nHello\n\nhttps://dtweet.com/#author/u1",
            profileShareText("u1", " Ann ", "ann", "Hello")
        )
    }

    @Test
    fun usernameStandsInForAMissingName() {
        assertEquals("@ann\n\nhttps://dtweet.com/#author/u1", profileShareText("u1", "", "ann", null))
    }

    @Test
    fun linkAloneWhenNothingElseIsKnown() {
        assertEquals("https://dtweet.com/#author/u1", profileShareText("u1", null, null, " "))
    }
}
