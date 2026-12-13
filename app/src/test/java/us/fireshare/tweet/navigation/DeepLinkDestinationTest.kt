package us.fireshare.tweet.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeepLinkDestinationTest {
    @Test
    fun profileShareLinkOpensTheProfile() {
        // https://dtweet.com/#author/{userId}, as iOS shares a profile.
        assertEquals(NavTweet.UserProfile("u1"), deepLinkDestination(emptyList(), "author/u1"))
    }

    @Test
    fun tweetWebProfileFormOpensTheProfile() {
        assertEquals(NavTweet.UserProfile("u1"), deepLinkDestination(emptyList(), "/author/u1?x=1"))
    }

    @Test
    fun profilePathOpensTheProfile() {
        assertEquals(NavTweet.UserProfile("u1"), deepLinkDestination(listOf("author", "u1"), null))
    }

    @Test
    fun profileLinkWithoutUserIdIsIgnored() {
        assertNull(deepLinkDestination(emptyList(), "author/"))
    }

    @Test
    fun tweetLinksStillOpenTheTweet() {
        val expected = NavTweet.DeepLink("t1", "a1")
        assertEquals(expected, deepLinkDestination(emptyList(), "tweet/t1/a1?fromComment=true"))
        assertEquals(expected, deepLinkDestination(listOf("tweet", "t1", "a1"), null))
    }

    @Test
    fun unknownRouteIsIgnored() {
        assertNull(deepLinkDestination(emptyList(), "settings"))
        assertNull(deepLinkDestination(emptyList(), null))
    }
}
