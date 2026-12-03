package com.shrivatsav.monomail.core.network.provider.imap

import org.junit.Assert.assertEquals
import org.junit.Test

class ImapPaginationTest {
    @Test
    fun firstIncrementalPageIncludesNewestArrivalsEvenWhenOlderMatchesFillTheLimit() {
        val messages = (1..45).toList()
        assertEquals((45 downTo 26).toList(), newestImapPage(messages, 0, 20) { it })
    }

    @Test
    fun subsequentPagesCoverRemainingMessagesWithoutOverlap() {
        val messages = (1..45).toList().reversed()
        val pages = listOf(0, 20, 40, 60).flatMap { newestImapPage(messages, it, 20) { n -> n } }
        assertEquals((45 downTo 1).toList(), pages)
    }
}
